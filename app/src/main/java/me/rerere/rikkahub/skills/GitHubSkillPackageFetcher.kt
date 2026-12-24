package me.rerere.rikkahub.skills

import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.data.files.SkillManager
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * The GitHub API quota for unauthenticated requests is exhausted. Carries the
 * reset moment so callers can tell the user when a retry can succeed instead
 * of showing a generic failure.
 */
class SkillRateLimitException(
    val resetEpochSeconds: Long?,
) : IOException(rateLimitMessage(resetEpochSeconds))

fun rateLimitMessage(resetEpochSeconds: Long?): String {
    val whenText = resetEpochSeconds?.takeIf { it > 0 }?.let { seconds ->
        val formatted = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochSecond(seconds))
        "quota resets at $formatted"
    } ?: "try again later"
    return "GitHub API rate limit reached; $whenText"
}

/** One file of a remote skill package, relative to the skill directory. */
data class GitHubSkillFile(
    val relativePath: String,
    val sizeBytes: Long,
    val downloadUrl: String,
)

/**
 * Fetches a skill package from a GitHub repository directory.
 *
 * Listing uses a single recursive git-trees request for the whole directory
 * instead of one contents request per directory, so a folder-shaped skill
 * costs one API request no matter how many subdirectories it has. The tree
 * response is cached by ETag process-wide: a re-check of an unchanged source
 * answers 304, which does not consume the unauthenticated quota. File bytes
 * come from the raw host, which is not API-quota bound either. Batch checks
 * over several skills from the same repository and directory therefore share
 * the cached listing.
 */
class GitHubSkillPackageFetcher(
    private val httpClient: OkHttpClient,
) {

    /** List every file under [basePath] in [repo] at [ref]; one API request. */
    fun listFiles(repo: String, ref: String, basePath: String): List<GitHubSkillFile> {
        val cleanBase = basePath.trim('/')
        val treeRef = if (cleanBase.isEmpty()) ref else "$ref:$cleanBase"
        val apiUrl = "https://api.github.com/repos/$repo/git/trees/" +
            encodePathPreservingColon(treeRef) + "?recursive=1"
        val json = fetchTreeJson(apiUrl)
        return parseGitHubTree(json, repo, ref, cleanBase)
    }

    /** Download the whole package under [basePath], enforcing the package caps. */
    fun fetchPackage(repo: String, ref: String, basePath: String): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        for (file in listFiles(repo, ref, basePath)) {
            val remaining = SkillManager.MAX_SKILL_PACKAGE_BYTES - totalBytes
            if (remaining <= 0) {
                throw IOException("remote skill package exceeds the size cap")
            }
            val bytes = fetchBytes(file.downloadUrl, remaining)
            totalBytes += bytes.size
            files[file.relativePath] = bytes
        }
        return files
    }

    private fun fetchTreeJson(apiUrl: String): String {
        val cached = treeCache[apiUrl]
        val builder = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", "rikkahub-agent/skill-update")
            .header("Accept", "application/vnd.github+json")
        if (cached != null) builder.header("If-None-Match", cached.etag)
        val client = httpClient.withEgressGuard()
        client.newCall(builder.build()).execute().use { response ->
            if (response.code == 304 && cached != null) return cached.json
            if (response.code == 404 || response.code == 410) {
                throw SkillSourceGoneException("HTTP ${response.code} for $apiUrl")
            }
            throwIfRateLimited(response.code, response.header("X-RateLimit-Remaining"),
                response.header("X-RateLimit-Reset"), response.header("Retry-After"))
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $apiUrl")
            val json = response.body.byteStream().use { input ->
                readStreamLimited(input, MAX_TREE_BYTES, apiUrl)
            }.toString(Charsets.UTF_8)
            val etag = response.header("ETag")
            if (etag != null) {
                if (treeCache.size >= MAX_CACHED_TREES) treeCache.clear()
                treeCache[apiUrl] = CachedTree(etag, json)
            }
            return json
        }
    }

    private fun fetchBytes(url: String, limitBytes: Long): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "rikkahub-agent/skill-update")
            .build()
        val client = httpClient.withEgressGuard()
        client.newCall(request).execute().use { response ->
            if (response.code == 404 || response.code == 410) {
                throw SkillSourceGoneException("HTTP ${response.code} for $url")
            }
            throwIfRateLimited(response.code, response.header("X-RateLimit-Remaining"),
                response.header("X-RateLimit-Reset"), response.header("Retry-After"))
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            return response.body.byteStream().use { input ->
                readStreamLimited(input, limitBytes, url)
            }
        }
    }

    private data class CachedTree(val etag: String, val json: String)

    companion object {
        private const val MAX_TREE_BYTES = 8L * 1024 * 1024
        private const val MAX_CACHED_TREES = 32

        /** ETag cache shared by every fetcher instance in the process. */
        private val treeCache = ConcurrentHashMap<String, CachedTree>()

        /** Test hook: drop cached listings so request counts stay observable. */
        internal fun clearTreeCacheForTest() = treeCache.clear()
    }
}

/** The bound source no longer exists (HTTP 404/410). */
class SkillSourceGoneException(message: String) : IOException(message)

/**
 * Raise [SkillRateLimitException] when a response is the API quota answer:
 * HTTP 403/429 with no quota remaining, or a Retry-After hint. Other 403s
 * (forbidden for a different reason) stay generic failures.
 */
fun throwIfRateLimited(
    code: Int,
    remainingHeader: String?,
    resetHeader: String?,
    retryAfterHeader: String?,
) {
    if (code != 403 && code != 429) return
    val remaining = remainingHeader?.toLongOrNull()
    val retryAfterSeconds = retryAfterHeader?.toLongOrNull()
    if (remaining != 0L && retryAfterSeconds == null && code != 429) return
    val reset = resetHeader?.toLongOrNull()
        ?: retryAfterSeconds?.let { System.currentTimeMillis() / 1000 + it }
    throw SkillRateLimitException(reset)
}

/**
 * Parse a recursive git-trees response for the skill directory at [basePath].
 * Entry paths are relative to that directory. Symlinks and submodules are
 * refused explicitly instead of silently installing a partial package, and a
 * truncated listing is an error rather than a partial file set.
 */
fun parseGitHubTree(
    json: String,
    repo: String,
    ref: String,
    basePath: String,
): List<GitHubSkillFile> {
    val root = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull()
        ?: throw IOException("remote skill directory listing is malformed")
    fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
    if ((root["truncated"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull == true) {
        throw IOException("remote skill directory listing is too large")
    }
    val tree = root["tree"] as? JsonArray
        ?: throw IOException("remote skill directory listing is malformed")
    val files = mutableListOf<GitHubSkillFile>()
    var totalBytes = 0L
    for (element in tree) {
        val item = element as? JsonObject
            ?: throw IOException("remote skill directory listing is malformed")
        val path = item.str("path")
            ?: throw IOException("remote skill directory listing is malformed")
        if (path.count { it == '/' } > MAX_REMOTE_DEPTH) {
            throw IOException("remote skill directory nesting is too deep")
        }
        when (val type = item.str("type")) {
            "tree" -> Unit
            "blob" -> {
                if (item.str("mode") == "120000") {
                    throw IOException("remote skill contains a symbolic link: $path")
                }
                if (files.size >= SkillManager.MAX_SKILL_PACKAGE_FILES) {
                    throw IOException("remote skill contains too many files")
                }
                val size = (item["size"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.longOrNull ?: 0L
                totalBytes += size
                if (totalBytes > SkillManager.MAX_SKILL_PACKAGE_BYTES) {
                    throw IOException("remote skill package exceeds the size cap")
                }
                val fullPath = listOf(basePath, path).filter { it.isNotEmpty() }
                    .joinToString("/")
                files += GitHubSkillFile(
                    relativePath = path,
                    sizeBytes = size,
                    downloadUrl = "https://raw.githubusercontent.com/$repo/" +
                        encodePath(ref) + "/" + encodePath(fullPath),
                )
            }
            else -> throw IOException(
                "remote skill contains an unsupported entry type '$type': $path",
            )
        }
    }
    return files
}

private const val MAX_REMOTE_DEPTH = 10

private fun encodePath(path: String): String =
    path.split('/').joinToString("/") { encodeSegment(it) }

/** Encode a `ref:path` tree selector, keeping the colon separator intact. */
private fun encodePathPreservingColon(selector: String): String =
    selector.split(':').joinToString(":") { encodePath(it) }

private fun encodeSegment(segment: String): String {
    val out = StringBuilder()
    for (byte in segment.toByteArray(Charsets.UTF_8)) {
        val char = byte.toInt().toChar()
        if (char.isLetterOrDigit() || char in "-._~") {
            out.append(char)
        } else {
            out.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
    }
    return out.toString()
}

/** Read [input] fully, refusing as soon as it exceeds [limitBytes]. */
internal fun readStreamLimited(
    input: java.io.InputStream,
    limitBytes: Long,
    url: String,
): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > limitBytes) {
            throw IOException("remote file exceeds size limit: $url")
        }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}
