package me.rerere.rikkahub.skills

import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.files.SkillFrontmatterParser

/**
 * Where a skill came from. Local origins have no remote address and therefore no
 * update check; only [REMOTE_URL] and [REMOTE_GITHUB] can be checked for updates.
 */
enum class SkillOriginType {
    BUILTIN,
    ASSISTANT_CREATED,
    LOCAL_CREATED,
    LOCAL_FILE,
    WORKSPACE_COPY,
    BACKUP_RESTORE,
    DERIVED,
    REMOTE_URL,
    REMOTE_GITHUB,
    UNKNOWN,
    ;

    val isRemote: Boolean get() = this == REMOTE_URL || this == REMOTE_GITHUB
}

/**
 * App-side origin record for one skill, stored in a hidden sidecar file inside the
 * skill directory (never inside SKILL.md, so updates and hashing stay clean and the
 * record rides along with the existing recursive skills backup).
 *
 * [installedHash] is the content hash at install / last update time; an empty value
 * means the baseline is unknown (legacy skill, or a source bound after the fact), so
 * the local copy must be treated as possibly modified.
 *
 * [lastCheckedAtMs] / [updateAvailable] / [remoteHash] persist the outcome of the
 * most recent read-only update check so list and detail can show an update badge
 * without re-fetching. A check never overwrites skill files; applying an update,
 * rolling back, or re-checking as up to date clears [updateAvailable]. Sidecars
 * written before these fields existed decode with the defaults (never checked).
 *
 * [remoteDeclaredName] is the name the remote package declares in its SKILL.md
 * when it differs from the local skill name (the local copy was renamed after
 * install). Update checks validate the candidate against this name and then
 * retarget it to the local name before diffing or hashing. Null means the
 * remote name is assumed to match the local name; sidecars written before
 * this field existed decode as null and are healed by the first check whose
 * candidate differs only by the declared name.
 */
data class SkillOriginMeta(
    val type: SkillOriginType = SkillOriginType.UNKNOWN,
    val sourceUrl: String? = null,
    val githubRepo: String? = null,
    val githubPath: String? = null,
    val githubRef: String? = null,
    val fileName: String? = null,
    val assistantId: String? = null,
    val assistantName: String? = null,
    val derivedFromName: String? = null,
    val derivedFromId: String? = null,
    val installedAtMs: Long = 0L,
    val installedHash: String = "",
    val lastEditor: String = "",
    val autoUpdate: Boolean = false,
    val lastCheckedAtMs: Long = 0L,
    val updateAvailable: Boolean = false,
    val remoteHash: String = "",
    val remoteDeclaredName: String? = null,
) {
    val isRemote: Boolean get() = type.isRemote

    /**
     * Whether the update badge shows: a remote origin whose last check found a
     * remote package different from the recorded baseline. A blank [remoteHash]
     * (never checked, or cleared by rollback) never badges, and a remote hash
     * equal to the baseline means the badge is stale and must not show.
     */
    val hasUpdateBadge: Boolean
        get() = isRemote && updateAvailable && remoteHash.isNotBlank() &&
            remoteHash != installedHash

    /** Human-readable origin address for the detail page; null for plain local origins. */
    val displayAddress: String?
        get() = when (type) {
            SkillOriginType.REMOTE_GITHUB ->
                listOfNotNull(githubRepo, githubPath?.takeIf { it.isNotBlank() })
                    .joinToString("/")
                    .ifBlank { sourceUrl }
            SkillOriginType.REMOTE_URL -> sourceUrl
            SkillOriginType.LOCAL_FILE, SkillOriginType.WORKSPACE_COPY -> fileName
            SkillOriginType.DERIVED -> derivedFromName ?: derivedFromId
            else -> null
        }

    fun encode(): String = buildJsonObject {
        put("type", type.name)
        sourceUrl?.let { put("source_url", it) }
        githubRepo?.let { put("github_repo", it) }
        githubPath?.let { put("github_path", it) }
        githubRef?.let { put("github_ref", it) }
        fileName?.let { put("file_name", it) }
        assistantId?.let { put("assistant_id", it) }
        assistantName?.let { put("assistant_name", it) }
        derivedFromName?.let { put("derived_from_name", it) }
        derivedFromId?.let { put("derived_from_id", it) }
        put("installed_at_ms", installedAtMs)
        put("installed_hash", installedHash)
        put("last_editor", lastEditor)
        put("auto_update", autoUpdate)
        put("last_checked_at_ms", lastCheckedAtMs)
        put("update_available", updateAvailable)
        put("remote_hash", remoteHash)
        remoteDeclaredName?.takeIf { it.isNotBlank() }?.let { put("remote_declared_name", it) }
    }.toString()

    companion object {
        fun decode(raw: String): SkillOriginMeta? {
            val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
            fun str(key: String): String? =
                (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val type = str("type")?.let { name ->
                SkillOriginType.entries.firstOrNull { it.name == name }
            } ?: SkillOriginType.UNKNOWN
            return SkillOriginMeta(
                type = type,
                sourceUrl = str("source_url"),
                githubRepo = str("github_repo"),
                githubPath = str("github_path"),
                githubRef = str("github_ref"),
                fileName = str("file_name"),
                assistantId = str("assistant_id"),
                assistantName = str("assistant_name"),
                derivedFromName = str("derived_from_name"),
                derivedFromId = str("derived_from_id"),
                installedAtMs = (obj["installed_at_ms"] as? JsonPrimitive)?.longOrNull ?: 0L,
                installedHash = str("installed_hash").orEmpty(),
                lastEditor = str("last_editor").orEmpty(),
                autoUpdate = (obj["auto_update"] as? JsonPrimitive)?.booleanOrNull ?: false,
                lastCheckedAtMs = (obj["last_checked_at_ms"] as? JsonPrimitive)?.longOrNull ?: 0L,
                updateAvailable = (obj["update_available"] as? JsonPrimitive)?.booleanOrNull ?: false,
                remoteHash = str("remote_hash").orEmpty(),
                remoteDeclaredName = str("remote_declared_name"),
            )
        }
    }
}

/** Parsed GitHub skill location: owner/repo plus the branch or tag and sub-path. */
data class GitHubSkillSource(
    val owner: String,
    val repo: String,
    val ref: String,
    val path: String,
) {
    val repoSlug: String get() = "$owner/$repo"
}

private val GitHubTreeRegex =
    Regex("""https://github\.com/([^/]+)/([^/]+?)(?:\.git)?(?:/tree/([^/]+)(/.*)?)?/?""")
private val GitHubRawRegex =
    Regex("""https://raw\.githubusercontent\.com/([^/]+)/([^/]+)/([^/]+)/(.+)""")

/** Parse a github.com tree URL or a raw.githubusercontent.com file URL; null otherwise. */
fun parseGitHubSkillSource(url: String): GitHubSkillSource? {
    val trimmed = url.trim().trimEnd('/')
    GitHubRawRegex.matchEntire(trimmed)?.let { match ->
        val filePath = match.groupValues[4]
        val dir = filePath.substringBeforeLast('/', "")
        return GitHubSkillSource(match.groupValues[1], match.groupValues[2], match.groupValues[3], dir)
    }
    val match = GitHubTreeRegex.matchEntire(trimmed) ?: return null
    return GitHubSkillSource(
        owner = match.groupValues[1],
        repo = match.groupValues[2],
        ref = match.groupValues[3].ifBlank { "HEAD" },
        path = match.groupValues[4].trimStart('/'),
    )
}

/**
 * Whether [url] can be bound as a skill update source: a well-formed http(s)
 * URL with a host. Shared by the bind/edit dialog (inline validation) and the
 * store (write-time guard) so both enforce the same rule.
 */
fun isBindableSkillSourceUrl(url: String): Boolean {
    val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return false
    return uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
}

/** Build the origin record for a remote address the user or assistant supplied. */
fun remoteOriginFor(url: String, lastEditor: String): SkillOriginMeta {
    val github = parseGitHubSkillSource(url)
    return if (github != null) {
        SkillOriginMeta(
            type = SkillOriginType.REMOTE_GITHUB,
            sourceUrl = url.trim(),
            githubRepo = github.repoSlug,
            githubPath = github.path,
            githubRef = github.ref,
            lastEditor = lastEditor,
        )
    } else {
        SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = url.trim(),
            lastEditor = lastEditor,
        )
    }
}

/**
 * App-reserved file names inside a skill directory (origin sidecar and seeding /
 * override sentinels). Only these are internal: any other hidden file a package ships
 * (for example `.gitignore`) is ordinary content and must show up in update previews,
 * package hashes, and backups exactly like a visible file, so the previewed file set
 * and the installed file set cannot diverge.
 */
val RESERVED_SKILL_FILE_NAMES: Set<String> =
    me.rerere.rikkahub.data.files.SkillPaths.RESERVED_FILE_NAMES

/** True when [relativePath] names an app-reserved marker, not installable skill content. */
fun isInternalSkillPath(relativePath: String): Boolean =
    relativePath.split('/').any { it in RESERVED_SKILL_FILE_NAMES }

/** First app-reserved path in [files], or null when the package carries none. */
fun reservedPathIn(files: Map<String, ByteArray>): String? =
    files.keys.firstOrNull { isInternalSkillPath(it) }

/**
 * Stable identity of the remote source a record points at, used to bind an update
 * preview to the source it was checked against. Null for non-remote records.
 */
fun SkillOriginMeta.sourceKey(): String? = when (type) {
    SkillOriginType.REMOTE_GITHUB ->
        "github:${githubRepo.orEmpty()}|${githubPath.orEmpty()}|${githubRef.orEmpty()}"
    SkillOriginType.REMOTE_URL -> "url:${sourceUrl.orEmpty()}"
    else -> null
}

/**
 * Validate a candidate package before it is previewed or installed: SKILL.md must be
 * present, carry a non-blank description, and declare [expectedName] as its name.
 * Returns a human-readable problem, or null when the package is installable.
 */
fun skillPackageProblem(files: Map<String, ByteArray>, expectedName: String): String? {
    reservedPathIn(files)?.let { return "package contains reserved app file: $it" }
    val skillMd = files["SKILL.md"] ?: return "package does not contain SKILL.md"
    val frontmatter = SkillFrontmatterParser.parse(skillMd.toString(Charsets.UTF_8))
    val declared = frontmatter["name"]?.trim().orEmpty()
    if (declared.isBlank()) return "SKILL.md is missing the required 'name' field"
    if (!declared.equals(expectedName, ignoreCase = true)) {
        return "SKILL.md declares name '$declared', expected '$expectedName'"
    }
    if (frontmatter["description"].isNullOrBlank()) {
        return "SKILL.md is missing the required 'description' field"
    }
    return null
}

/**
 * Origin record after the local copy is renamed away from [oldLocalName]: a
 * remote origin remembers the name the remote package declares, keeping an
 * already recorded remote name across further renames. Local origins carry
 * no remote name and are returned unchanged.
 */
fun SkillOriginMeta.withRenamedLocalName(oldLocalName: String): SkillOriginMeta =
    if (!isRemote) {
        this
    } else {
        copy(
            remoteDeclaredName = remoteDeclaredName?.takeIf { it.isNotBlank() }
                ?: oldLocalName.takeIf { it.isNotBlank() },
        )
    }

/**
 * Stock self-heal decision: the remote name to record for a remote
 * origin that has none recorded yet, taken from the installed
 * SKILL.md declared name when it differs from the local name.
 * Null when nothing should change (not remote, already recorded,
 * or declared name blank / matching the local name).
 */
fun healedRemoteDeclaredName(
    meta: SkillOriginMeta,
    localName: String,
    declaredName: String?,
): String? {
    if (!meta.isRemote || !meta.remoteDeclaredName.isNullOrBlank()) return null
    return declaredName?.trim()?.takeIf {
        it.isNotBlank() && !it.equals(localName, ignoreCase = true)
    }
}

/** Outcome of validating a fetched update candidate against its origin record. */
sealed class SkillUpdateCandidateResolution {
    /**
     * Candidate accepted. [files] is retargeted to the local name, so diff,
     * hash, preview, and install all see the package as it will land.
     * [remoteDeclaredName] is the name the remote package declared when it
     * differs from the local name, for explicit display in the preview.
     * [healedRemoteDeclaredName] is set when the record carried no remote
     * name and this candidate supplied it, so the caller can persist it.
     */
    data class Accepted(
        val files: Map<String, ByteArray>,
        val remoteDeclaredName: String? = null,
        val healedRemoteDeclaredName: String? = null,
    ) : SkillUpdateCandidateResolution()

    data class Rejected(val problem: String) : SkillUpdateCandidateResolution()
}

/**
 * Validate [candidate] for the skill installed as [localName] under [meta].
 * The candidate must declare the recorded remote name (or [localName] when
 * none is recorded); an accepted candidate is retargeted to [localName]
 * before any diff or hash is computed over it.
 *
 * A record without a remote name whose candidate is valid in every respect
 * except that it declares a different name is accepted as a renamed local
 * copy: the declared name is reported for persistence and preview display
 * instead of failing every future check. A recorded remote name is never
 * healed over: a candidate declaring yet another name is rejected.
 */
fun resolveSkillUpdateCandidate(
    candidate: Map<String, ByteArray>,
    localName: String,
    meta: SkillOriginMeta,
): SkillUpdateCandidateResolution {
    val recordedRemoteName = meta.remoteDeclaredName?.takeIf { it.isNotBlank() }
    val expectedName = recordedRemoteName ?: localName
    val problem = skillPackageProblem(candidate, expectedName)
    val declaredName = candidate["SKILL.md"]
        ?.let { SkillFrontmatterParser.parse(it.toString(Charsets.UTF_8))["name"] }
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    if (problem != null) {
        val healable = recordedRemoteName == null &&
            declaredName != null &&
            !declaredName.equals(localName, ignoreCase = true) &&
            skillPackageProblem(candidate, declaredName) == null
        if (!healable) return SkillUpdateCandidateResolution.Rejected(problem)
    }
    val retargeted = if (declaredName == localName) {
        candidate
    } else {
        retargetSkillPackage(candidate, localName)
            ?: return SkillUpdateCandidateResolution.Rejected(
                "SKILL.md name could not be retargeted to '$localName'",
            )
    }
    val differingRemoteName = declaredName?.takeIf {
        !it.equals(localName, ignoreCase = true)
    }
    return SkillUpdateCandidateResolution.Accepted(
        files = retargeted,
        remoteDeclaredName = differingRemoteName,
        healedRemoteDeclaredName = differingRemoteName?.takeIf { recordedRemoteName == null },
    )
}

/**
 * Stable content hash over a whole skill package: every non-internal file, sorted by
 * relative path, path and bytes both mixed in so renames change the hash.
 */
fun hashSkillFiles(files: Map<String, ByteArray>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for ((path, bytes) in files.entries.filterNot { isInternalSkillPath(it.key) }.sortedBy { it.key }) {
        digest.update(path.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(bytes)
        digest.update(0)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** File-level difference between the installed package and a candidate package. */
data class SkillPackageDiff(
    val added: List<String>,
    val removed: List<String>,
    val changed: List<String>,
) {
    val isEmpty: Boolean get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty()
}

fun diffSkillFiles(
    current: Map<String, ByteArray>,
    candidate: Map<String, ByteArray>,
): SkillPackageDiff {
    val cur = current.filterKeys { !isInternalSkillPath(it) }
    val cand = candidate.filterKeys { !isInternalSkillPath(it) }
    return SkillPackageDiff(
        added = (cand.keys - cur.keys).sorted(),
        removed = (cur.keys - cand.keys).sorted(),
        changed = cur.keys.intersect(cand.keys)
            .filter { !cur.getValue(it).contentEquals(cand.getValue(it)) }
            .sorted(),
    )
}

/**
 * Added / removed line counts between two texts (LCS based). Very large inputs fall
 * back to a plain size delta so the preview never becomes quadratic on huge files.
 */
fun lineDiffCounts(oldText: String, newText: String): Pair<Int, Int> {
    val oldLines = oldText.lines()
    val newLines = newText.lines()
    if (oldLines.size.toLong() * newLines.size.toLong() > 4_000_000L) {
        val delta = newLines.size - oldLines.size
        return maxOf(delta, 0) to maxOf(-delta, 0)
    }
    var previous = IntArray(newLines.size + 1)
    for (i in oldLines.indices) {
        val current = IntArray(newLines.size + 1)
        for (j in newLines.indices) {
            current[j + 1] = if (oldLines[i] == newLines[j]) {
                previous[j] + 1
            } else {
                maxOf(previous[j + 1], current[j])
            }
        }
        previous = current
    }
    val common = previous[newLines.size]
    return (newLines.size - common) to (oldLines.size - common)
}

private val CodeSpanRegex = Regex("""```[\s\S]*?```|`[^`\n]+`""")
private val ToolTokenRegex = Regex("""[a-z][a-z0-9]*(?:_[a-z0-9]+)+""")

/**
 * Tools a skill declares or references: the `allowed-tools:` / `tools:` frontmatter
 * tokens first, then snake_case tokens inside code spans that match a known tool name.
 * Prose mentions are ignored, so a skill merely talking about a tool in a sentence is
 * not reported as requiring it. The result is a reminder surface, not an enforcement
 * boundary: a token in a code example can still be a false positive.
 */
fun extractDeclaredTools(content: String, knownTools: Set<String>): List<String> {
    val frontmatter = SkillFrontmatterParser.parse(content)
    val declared = frontmatter.getStringList("allowed-tools") + frontmatter.getStringList("tools")
    val body = SkillFrontmatterParser.extractBody(content)
    val fromCode = CodeSpanRegex.findAll(body)
        .flatMap { span -> ToolTokenRegex.findAll(span.value).map { it.value } }
        .filter { it in knownTools }
        .toList()
    return (declared + fromCode).distinct()
}

/** Per-skill outcome of a batch update check over every remote-origin skill. */
enum class SkillBatchCheckOutcome {
    UPDATE_AVAILABLE,
    UP_TO_DATE,
    FAILED,
}

/**
 * One skill's batch-check result. [failureDetail] carries the failure reason for
 * [SkillBatchCheckOutcome.FAILED] so the summary can list it instead of silently
 * dropping the skill; a single failure never stops the rest of the batch.
 */
data class SkillBatchCheckEntry(
    val skillName: String,
    val outcome: SkillBatchCheckOutcome,
    val failureDetail: String = "",
)

/** Aggregated batch-check counts plus the failed entries with their reasons. */
data class SkillBatchCheckSummary(
    val total: Int,
    val updateAvailable: Int,
    val upToDate: Int,
    val failed: Int,
    val failures: List<SkillBatchCheckEntry>,
)

fun summarizeSkillBatchCheck(entries: List<SkillBatchCheckEntry>): SkillBatchCheckSummary =
    SkillBatchCheckSummary(
        total = entries.size,
        updateAvailable = entries.count { it.outcome == SkillBatchCheckOutcome.UPDATE_AVAILABLE },
        upToDate = entries.count { it.outcome == SkillBatchCheckOutcome.UP_TO_DATE },
        failed = entries.count { it.outcome == SkillBatchCheckOutcome.FAILED },
        failures = entries.filter { it.outcome == SkillBatchCheckOutcome.FAILED },
    )
