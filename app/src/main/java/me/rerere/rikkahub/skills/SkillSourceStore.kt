package me.rerere.rikkahub.skills

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.LoggedOkHttpClients
import me.rerere.rikkahub.data.ai.tools.registry.ToolIndex
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillSource
import me.rerere.rikkahub.data.log.AppLog
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

private const val TAG = "SkillSourceStore"

/** Hidden sidecar inside the skill directory holding the [SkillOriginMeta] JSON. */
const val SKILL_ORIGIN_SIDECAR = ".skill-origin.json"

/** Hidden sibling directory under the skills root holding pre-update backups. */
private const val VERSIONS_DIR = ".skill-versions"

/** Outcome of a manual update check. Failures are explicit, never silent. */
sealed class SkillUpdateCheck {
    data object NotRemote : SkillUpdateCheck()
    data object UpToDate : SkillUpdateCheck()
    data class Available(
        val files: Map<String, ByteArray>,
        val diff: SkillPackageDiff,
        val skillMdAddedLines: Int,
        val skillMdRemovedLines: Int,
        val newTools: List<String>,
        val localModified: Boolean,
    ) : SkillUpdateCheck()

    data class Failed(val code: String, val detail: String) : SkillUpdateCheck()
}

/** Map one skill's check outcome to its batch-check entry; failures keep their reason. */
fun skillBatchCheckEntry(skillName: String, check: SkillUpdateCheck): SkillBatchCheckEntry =
    when (check) {
        is SkillUpdateCheck.Available -> SkillBatchCheckEntry(
            skillName,
            SkillBatchCheckOutcome.UPDATE_AVAILABLE,
        )
        SkillUpdateCheck.UpToDate -> SkillBatchCheckEntry(
            skillName,
            SkillBatchCheckOutcome.UP_TO_DATE,
        )
        is SkillUpdateCheck.Failed -> SkillBatchCheckEntry(
            skillName,
            SkillBatchCheckOutcome.FAILED,
            failureDetail = check.detail,
        )
        SkillUpdateCheck.NotRemote -> SkillBatchCheckEntry(
            skillName,
            SkillBatchCheckOutcome.FAILED,
            failureDetail = "no remote source",
        )
    }

/**
 * Origin records plus the manual update flow for installed skills.
 *
 * The record lives in a hidden sidecar inside the skill directory, so it is covered
 * by the existing recursive skills backup and travels with export / restore; a skill
 * restored without the sidecar simply reads back as [SkillOriginType.UNKNOWN].
 * Pre-update backups live under a hidden versions directory next to the skills, so
 * they never list as skills themselves.
 */
class SkillSourceStore(
    private val skillManager: SkillManager,
    private val httpClient: OkHttpClient = defaultClient(),
) {

    /**
     * Origin of [skillName]. Read-only builtins report [SkillOriginType.BUILTIN]
     * without a sidecar. A legacy skill whose frontmatter carries an http(s)
     * `source-url:` reports that remote origin with an unknown baseline hash.
     * Anything else without a sidecar is [SkillOriginType.UNKNOWN].
     */
    fun readMeta(skillName: String): SkillOriginMeta {
        val metadata = skillManager.listSkills()
            .firstOrNull { it.name.equals(skillName, ignoreCase = true) }
        if (metadata?.source == SkillSource.BUILTIN) {
            return SkillOriginMeta(type = SkillOriginType.BUILTIN)
        }
        val dir = skillManager.getSkillDir(skillName)
        val sidecar = dir?.resolve(SKILL_ORIGIN_SIDECAR)
        if (sidecar != null && sidecar.isFile) {
            val decoded = runCatching { SkillOriginMeta.decode(sidecar.readText()) }.getOrNull()
            if (decoded != null) return decoded
            AppLog.w(TAG, "readMeta: unreadable origin sidecar for $skillName")
        }
        val legacyUrl = dir?.resolve("SKILL.md")
            ?.takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }
            ?.let { SkillFrontmatterParser.parse(it)["source-url"] }
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (legacyUrl != null) return remoteOriginFor(legacyUrl, lastEditor = "")
        if (metadata != null && skillName in skillManager.bundledSkillNames() &&
            metadata.source != SkillSource.USER_OVERRIDE
        ) {
            return SkillOriginMeta(type = SkillOriginType.BUILTIN)
        }
        return SkillOriginMeta(type = SkillOriginType.UNKNOWN)
    }

    fun writeMeta(skillName: String, meta: SkillOriginMeta): Boolean {
        val dir = skillManager.getSkillDir(skillName) ?: return false
        if (!dir.isDirectory) return false
        return try {
            dir.resolve(SKILL_ORIGIN_SIDECAR).writeText(meta.encode())
            true
        } catch (e: IOException) {
            AppLog.w(TAG, "writeMeta: failed for $skillName", e)
            false
        }
    }

    /**
     * Record an install: stamps install time and the current package hash as the
     * baseline, preserving a previously chosen auto-update preference.
     */
    fun recordInstall(skillName: String, meta: SkillOriginMeta): Boolean {
        val previous = readMeta(skillName)
        return writeMeta(
            skillName,
            meta.copy(
                installedAtMs = System.currentTimeMillis(),
                installedHash = hashSkillFiles(currentFiles(skillName)),
                autoUpdate = meta.autoUpdate || previous.autoUpdate,
                lastCheckedAtMs = 0L,
                updateAvailable = false,
                remoteHash = "",
            ),
        )
    }

    /** Update only the last-editor marker, keeping the rest of the record intact. */
    fun touchEditor(skillName: String, editor: String) {
        val meta = readMeta(skillName)
        if (meta.type == SkillOriginType.BUILTIN) return
        writeMeta(skillName, meta.copy(lastEditor = editor))
    }

    fun setAutoUpdate(skillName: String, enabled: Boolean): Boolean {
        val meta = readMeta(skillName)
        if (!meta.isRemote) return false
        return writeMeta(skillName, meta.copy(autoUpdate = enabled))
    }

    /**
     * Bind a remote source to an existing skill. The baseline hash stays empty on
     * purpose: the local copy may differ from that source, so the first update must
     * go through the local-modification warning.
     */
    fun bindRemoteSource(skillName: String, url: String, editor: String): Boolean {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val previous = readMeta(skillName)
        if (previous.type == SkillOriginType.BUILTIN) return false
        return writeMeta(
            skillName,
            remoteOriginFor(url, editor).copy(autoUpdate = previous.autoUpdate),
        )
    }

    /** Mark a skill of unknown origin as created locally by the user. */
    fun markLocalCreated(skillName: String, editor: String): Boolean {
        val previous = readMeta(skillName)
        if (previous.type == SkillOriginType.BUILTIN) return false
        return writeMeta(
            skillName,
            SkillOriginMeta(
                type = SkillOriginType.LOCAL_CREATED,
                installedAtMs = System.currentTimeMillis(),
                installedHash = hashSkillFiles(currentFiles(skillName)),
                lastEditor = editor,
            ),
        )
    }

    /** All non-internal files of the installed skill, relative path to bytes. */
    fun currentFiles(skillName: String): Map<String, ByteArray> {
        val dir = skillManager.getSkillDir(skillName) ?: return emptyMap()
        if (!dir.isDirectory) return emptyMap()
        return readPackageDir(dir)
    }

    /** True when the installed package differs from the recorded baseline hash. */
    fun isLocallyModified(skillName: String, meta: SkillOriginMeta = readMeta(skillName)): Boolean {
        if (meta.installedHash.isBlank()) return meta.type != SkillOriginType.UNKNOWN
        return hashSkillFiles(currentFiles(skillName)) != meta.installedHash
    }

    /** Tools the installed SKILL.md declares or references in code spans. */
    fun declaredTools(skillName: String): List<String> {
        val content = skillManager.readSkillContent(skillName) ?: return emptyList()
        return extractDeclaredTools(content, knownToolNames())
    }

    /**
     * Read-only update check: fetches the remote package and compares it with the
     * installed one, never overwriting skill files. The outcome is persisted into
     * the sidecar badge fields (last check time, update availability, remote hash)
     * so manual, auto, and batch checks all refresh the badge the same way. A
     * failed check only stamps the check time and keeps the last known badge
     * state, since the remote state is unknown.
     */
    suspend fun checkUpdate(skillName: String): SkillUpdateCheck = withContext(Dispatchers.IO) {
        val meta = readMeta(skillName)
        if (!meta.isRemote) return@withContext SkillUpdateCheck.NotRemote
        val candidate = try {
            fetchRemotePackage(meta)
        } catch (e: SkillSourceGoneException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed("source_gone", e.message ?: "source not found")
        } catch (e: IOException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed("fetch_failed", e.message ?: "network error")
        }
        if (candidate.isEmpty() || "SKILL.md" !in candidate) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed(
                "source_gone",
                "remote source no longer contains SKILL.md",
            )
        }
        val current = currentFiles(skillName)
        val diff = diffSkillFiles(current, candidate)
        if (diff.isEmpty) {
            recordCheckOutcome(
                skillName,
                updateAvailable = false,
                remoteHash = hashSkillFiles(candidate),
            )
            return@withContext SkillUpdateCheck.UpToDate
        }
        recordCheckOutcome(
            skillName,
            updateAvailable = true,
            remoteHash = hashSkillFiles(candidate),
        )
        val oldMd = current["SKILL.md"]?.toString(Charsets.UTF_8).orEmpty()
        val newMd = candidate.getValue("SKILL.md").toString(Charsets.UTF_8)
        val (addedLines, removedLines) = lineDiffCounts(oldMd, newMd)
        val known = knownToolNames()
        val newTools = extractDeclaredTools(newMd, known) - extractDeclaredTools(oldMd, known).toSet()
        SkillUpdateCheck.Available(
            files = candidate,
            diff = diff,
            skillMdAddedLines = addedLines,
            skillMdRemovedLines = removedLines,
            newTools = newTools,
            localModified = isLocallyModified(skillName, meta),
        )
    }

    /**
     * Persist a check outcome into the badge fields, re-reading the record first so
     * a preference changed while the fetch was in flight is not clobbered. Null
     * [updateAvailable] / [remoteHash] (failed check) keeps the last known values.
     * A legacy frontmatter-only origin gains a sidecar here, which is what lets its
     * badge survive leaving the page.
     */
    private fun recordCheckOutcome(
        skillName: String,
        updateAvailable: Boolean?,
        remoteHash: String?,
    ) {
        val current = readMeta(skillName)
        if (!current.isRemote) return
        writeMeta(
            skillName,
            current.copy(
                lastCheckedAtMs = System.currentTimeMillis(),
                updateAvailable = updateAvailable ?: current.updateAvailable,
                remoteHash = remoteHash ?: current.remoteHash,
            ),
        )
    }

    /**
     * Origin record of the skill a DERIVED skill was derived from, matched by name
     * first and then by id. Null when this skill is not derived, carries no source
     * identifier, or the source skill is no longer installed.
     */
    fun derivedSourceMeta(meta: SkillOriginMeta): SkillOriginMeta? {
        if (meta.type != SkillOriginType.DERIVED) return null
        val installedNames = skillManager.listSkills().map { it.name }
        val sourceName = listOfNotNull(meta.derivedFromName, meta.derivedFromId)
            .firstOrNull { candidate ->
                installedNames.any { it.equals(candidate, ignoreCase = true) }
            }
            ?.let { candidate ->
                installedNames.first { it.equals(candidate, ignoreCase = true) }
            }
            ?: return null
        return readMeta(sourceName)
    }

    /**
     * Apply a previously checked update: the current package is backed up first so
     * [rollback] can restore it, then the candidate replaces the whole directory
     * (multi-file packages update as a unit) and the baseline hash moves.
     */
    fun applyUpdate(skillName: String, files: Map<String, ByteArray>): Boolean {
        val meta = readMeta(skillName)
        if (!meta.isRemote) return false
        if (!backupCurrent(skillName)) return false
        if (!skillManager.saveSkillFileBytesAtomically(skillName, files)) return false
        return writeMeta(
            skillName,
            meta.copy(
                installedAtMs = System.currentTimeMillis(),
                installedHash = hashSkillFiles(files),
                lastEditor = "update",
                lastCheckedAtMs = System.currentTimeMillis(),
                updateAvailable = false,
                remoteHash = hashSkillFiles(files),
            ),
        )
    }

    fun hasBackup(skillName: String): Boolean =
        backupDir(skillName).resolve("SKILL.md").isFile

    /**
     * Restore the pre-update backup. The package being replaced becomes the new
     * backup, so rollback toggles between the two versions instead of destroying one.
     */
    fun rollback(skillName: String): Boolean {
        val backup = backupDir(skillName)
        if (!backup.resolve("SKILL.md").isFile) return false
        val backupFiles = readPackageDir(backup)
        val current = currentFiles(skillName)
        if (!skillManager.saveSkillFileBytesAtomically(skillName, backupFiles)) return false
        writePackageDir(backup, current)
        val meta = readMeta(skillName)
        writeMeta(
            skillName,
            meta.copy(
                installedHash = hashSkillFiles(backupFiles),
                lastEditor = "rollback",
                updateAvailable = false,
                remoteHash = "",
            ),
        )
        return true
    }

    private fun backupDir(skillName: String): File =
        skillManager.getSkillsDir().resolve(VERSIONS_DIR).resolve(skillName).resolve("previous")

    private fun backupCurrent(skillName: String): Boolean {
        val current = currentFiles(skillName)
        if (current.isEmpty()) return false
        return writePackageDir(backupDir(skillName), current)
    }

    private fun readPackageDir(dir: File): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        dir.walkTopDown()
            .filter { it.isFile }
            .forEach { file ->
                val relative = file.relativeTo(dir).path.replace(File.separatorChar, '/')
                if (!isInternalSkillPath(relative)) {
                    files[relative] = file.readBytes()
                }
            }
        return files
    }

    private fun writePackageDir(dir: File, files: Map<String, ByteArray>): Boolean = try {
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        for ((relative, bytes) in files) {
            if (isInternalSkillPath(relative)) continue
            val target = dir.resolve(relative)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        true
    } catch (e: IOException) {
        AppLog.w(TAG, "writePackageDir: failed for ${dir.absolutePath}", e)
        false
    }

    private class SkillSourceGoneException(message: String) : IOException(message)

    private fun fetchRemotePackage(meta: SkillOriginMeta): Map<String, ByteArray> =
        when (meta.type) {
            SkillOriginType.REMOTE_GITHUB -> fetchGitHubPackage(meta)
            else -> {
                val url = meta.sourceUrl ?: throw SkillSourceGoneException("missing source url")
                mapOf("SKILL.md" to fetchBytes(url))
            }
        }

    private fun fetchGitHubPackage(meta: SkillOriginMeta): Map<String, ByteArray> {
        val repo = meta.githubRepo ?: throw SkillSourceGoneException("missing github repo")
        val ref = meta.githubRef?.takeIf { it.isNotBlank() } ?: "HEAD"
        val basePath = meta.githubPath.orEmpty().trim('/')
        val files = LinkedHashMap<String, ByteArray>()
        fun walk(dirPath: String) {
            val apiUrl = "https://api.github.com/repos/$repo/contents/$dirPath?ref=$ref"
            val json = fetchBytes(apiUrl).toString(Charsets.UTF_8)
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val itemPath = item.getString("path")
                val relative = itemPath.removePrefix("$basePath/").removePrefix(basePath).trimStart('/')
                when (item.getString("type")) {
                    "file" -> {
                        val downloadUrl = item.optString("download_url")
                            .takeIf { it.isNotBlank() }
                            ?: throw IOException("missing download url for $itemPath")
                        if (files.size >= MAX_REMOTE_FILES) {
                            throw IOException("remote skill contains too many files")
                        }
                        files[relative] = fetchBytes(downloadUrl)
                    }
                    "dir" -> walk(itemPath)
                }
            }
        }
        walk(basePath)
        return files
    }

    private fun fetchBytes(url: String): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "rikkahub-agent/skill-update")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (response.code == 404 || response.code == 410) {
                throw SkillSourceGoneException("HTTP ${response.code} for $url")
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            val bytes = response.body.bytes()
            if (bytes.size > MAX_REMOTE_FILE_BYTES) {
                throw IOException("remote file exceeds size limit: $url")
            }
            return bytes
        }
    }

    companion object {
        private const val MAX_REMOTE_FILES = 200
        private const val MAX_REMOTE_FILE_BYTES = 20 * 1024 * 1024

        fun knownToolNames(): Set<String> =
            ToolIndex.entries.mapTo(HashSet()) { it.toolName }

        private fun defaultClient(): OkHttpClient = LoggedOkHttpClients.builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
            .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }
    }
}
