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
import org.json.JSONException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.workspace.deleteRecursivelyNoFollow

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
        /** Identity of the source this candidate was fetched from (see sourceKey). */
        val sourceKey: String = "",
        /** Hash of the installed package at check time. */
        val localHash: String = "",
        /** Hash of [files] at check time. */
        val candidateHash: String = "",
        /**
         * Name the remote package declares when it differs from the local
         * name (renamed local copy); the preview shows it explicitly and
         * [files] is already retargeted to the local name.
         */
        val remoteDeclaredName: String? = null,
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
 * Remove the remote update source from a skill: the record becomes local
 * with the current package as its baseline, so no update check runs and
 * the local copy is not flagged as modified. Only remote origins can be
 * unbound; anything else returns false instead of silently relabelling.
 * Kept as an extension so the store class stays under its function budget.
 */
fun SkillSourceStore.unbindRemoteSource(skillName: String, editor: String): Boolean {
    if (!readMeta(skillName).isRemote) return false
    return markLocalCreated(skillName, editor)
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
        val sidecar = dir?.let { skillManager.resolveSkillFile(skillName, SKILL_ORIGIN_SIDECAR) }
        if (sidecar != null && sidecar.isFile) {
            val decoded = runCatching {
                me.rerere.rikkahub.data.files.readBoundedSkillText(sidecar, MAX_SIDECAR_BYTES)
                    ?.let { SkillOriginMeta.decode(it) }
            }.getOrNull()
            if (decoded != null) return healStockFrontmatterName(skillManager, skillName, decoded) { writeMeta(skillName, it) }
            AppLog.w(TAG, "readMeta: unreadable origin sidecar for $skillName")
        }
        val legacyUrl = dir?.let { skillManager.resolveSkillFile(skillName, "SKILL.md") }
            ?.takeIf { it.isFile }
            ?.let {
                runCatching {
                    me.rerere.rikkahub.data.files.readBoundedSkillText(
                        it,
                        SkillManager.MAX_SKILL_FILE_BYTES,
                    )
                }.getOrNull()
            }
            ?.let { SkillFrontmatterParser.parse(it)["source-url"] }
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        if (legacyUrl != null) {
            return healStockFrontmatterName(skillManager, skillName, remoteOriginFor(legacyUrl, lastEditor = "")) { writeMeta(skillName, it) }
        }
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
            // Write-then-rename so a crash mid-write cannot leave a torn sidecar
            // that later reads back as UNKNOWN origin.
            val target = dir.resolve(SKILL_ORIGIN_SIDECAR)
            val temp = dir.resolve("$SKILL_ORIGIN_SIDECAR.tmp-${java.util.UUID.randomUUID()}")
            temp.writeText(meta.encode())
            if (!temp.renameTo(target)) {
                temp.delete()
                AppLog.w(TAG, "writeMeta: rename failed for $skillName")
                return false
            }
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
        val hash = try {
            hashSkillFiles(currentFiles(skillName))
        } catch (e: IOException) {
            AppLog.w(TAG, "recordInstall: cannot hash installed package for $skillName", e)
            return false
        }
        // The auto-update preference carries over only when the new record points
        // at the same source as the old one; a different source must not inherit a
        // preference the user granted to another origin.
        val sameSource = previous.sourceKey() != null && previous.sourceKey() == meta.sourceKey()
        return writeMeta(
            skillName,
            meta.copy(
                installedAtMs = System.currentTimeMillis(),
                installedHash = hash,
                autoUpdate = meta.autoUpdate || (sameSource && previous.autoUpdate),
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
        // Binding is the explicit confirmation for this exact address (including a
        // self-hosted LAN source), but the address itself must be a well-formed
        // http(s) URL with a host; update fetches exempt only this host.
        if (!isBindableSkillSourceUrl(url)) return false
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
        val hash = try {
            hashSkillFiles(currentFiles(skillName))
        } catch (e: IOException) {
            AppLog.w(TAG, "markLocalCreated: cannot hash installed package for $skillName", e)
            return false
        }
        return writeMeta(
            skillName,
            SkillOriginMeta(
                type = SkillOriginType.LOCAL_CREATED,
                installedAtMs = System.currentTimeMillis(),
                installedHash = hash,
                lastEditor = editor,
            ),
        )
    }

    /**
     * All non-internal files of the installed skill, relative path to bytes.
     * Throws [IOException] when the directory contains a symbolic link or exceeds
     * the package caps, so link targets outside the skill never enter a backup,
     * hash, or preview silently.
     */
    fun currentFiles(skillName: String): Map<String, ByteArray> {
        val dir = skillManager.getSkillDir(skillName) ?: return emptyMap()
        if (!dir.isDirectory) return emptyMap()
        return readPackageDir(dir)
    }

    /** True when the installed package differs from the recorded baseline hash. */
    fun isLocallyModified(skillName: String, meta: SkillOriginMeta = readMeta(skillName)): Boolean {
        if (meta.installedHash.isBlank()) return meta.type != SkillOriginType.UNKNOWN
        val current = try {
            hashSkillFiles(currentFiles(skillName))
        } catch (e: IOException) {
            AppLog.w(TAG, "isLocallyModified: cannot read package for $skillName", e)
            return true
        }
        return current != meta.installedHash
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
        val fetched = try {
            fetchRemotePackage(meta)
        } catch (e: SkillSourceGoneException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed("source_gone", e.message ?: "source not found")
        } catch (e: JSONException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed(
                "invalid_source",
                "remote source returned malformed data: ${e.message}",
            )
        } catch (e: IllegalArgumentException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed(
                "invalid_source",
                "remote source address or data is invalid: ${e.message}",
            )
        } catch (e: SkillRateLimitException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed(
                "rate_limited",
                e.message ?: "GitHub API rate limit reached",
            )
        } catch (e: IOException) {
            recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
            return@withContext SkillUpdateCheck.Failed("fetch_failed", e.message ?: "network error")
        }
        // The candidate is validated as a whole before preview: same file set is
        // diffed, hashed, and later installed, and SKILL.md must declare the
        // recorded remote name (the local name when none is recorded) with a
        // description, so an error page can never become an update. An accepted
        // candidate from a renamed local copy is retargeted to the local name
        // first, so diff and hash compare like with like.
        val accepted = when (val resolution = resolveSkillUpdateCandidate(fetched, skillName, meta)) {
            is SkillUpdateCandidateResolution.Rejected -> {
                recordCheckOutcome(skillName, updateAvailable = null, remoteHash = null)
                return@withContext SkillUpdateCheck.Failed("invalid_package", resolution.problem)
            }
            is SkillUpdateCandidateResolution.Accepted -> resolution
        }
        val candidate = accepted.files
        accepted.healedRemoteDeclaredName?.let { healedName ->
            // Legacy record without a remote name: persist the declared name
            // this check validated against, and surface it in the preview, so
            // the rename is explicit instead of failing every future check.
            AppLog.i(
                TAG,
                "checkUpdate: recording remote declared name '$healedName' for renamed skill $skillName",
            )
            if (!writeMeta(skillName, meta.copy(remoteDeclaredName = healedName))) {
                AppLog.w(TAG, "checkUpdate: could not persist remote declared name for $skillName")
            }
        }
        val current = try {
            currentFiles(skillName)
        } catch (e: IOException) {
            return@withContext SkillUpdateCheck.Failed(
                "local_unreadable",
                e.message ?: "installed package cannot be read",
            )
        }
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
            sourceKey = meta.sourceKey().orEmpty(),
            localHash = hashSkillFiles(current),
            candidateHash = hashSkillFiles(candidate),
            remoteDeclaredName = accepted.remoteDeclaredName,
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
     * Apply a previously checked update. The preview is bound to the source it was
     * fetched from and to the installed package as it was at check time: if the
     * source was re-bound or the local copy changed since the preview, the apply
     * is refused and the user must check again, so a stale preview can never
     * overwrite edits it never showed. The current package and its origin record
     * are backed up first so [rollback] can restore both.
     */
    fun applyUpdate(skillName: String, available: SkillUpdateCheck.Available): Boolean =
        synchronized(WRITE_LOCK) {
            val meta = readMeta(skillName)
            if (!meta.isRemote) return@synchronized false
            if (available.sourceKey.isBlank() || available.sourceKey != meta.sourceKey()) {
                AppLog.w(TAG, "applyUpdate: source changed since check for $skillName; re-check required")
                return@synchronized false
            }
            if (hashSkillFiles(available.files) != available.candidateHash) {
                AppLog.w(TAG, "applyUpdate: candidate changed since check for $skillName")
                return@synchronized false
            }
            val currentHash = try {
                hashSkillFiles(currentFiles(skillName))
            } catch (e: IOException) {
                AppLog.w(TAG, "applyUpdate: cannot read installed package for $skillName", e)
                return@synchronized false
            }
            if (currentHash != available.localHash) {
                AppLog.w(TAG, "applyUpdate: local package changed since check for $skillName; re-check required")
                return@synchronized false
            }
            val problem = skillPackageProblem(available.files, skillName)
            if (problem != null) {
                AppLog.w(TAG, "applyUpdate: invalid candidate for $skillName: $problem")
                return@synchronized false
            }
            if (!backupCurrent(skillName)) return@synchronized false
            if (!skillManager.saveSkillFileBytesAtomically(skillName, available.files)) {
                return@synchronized false
            }
            val recorded = writeMeta(
                skillName,
                meta.copy(
                    installedAtMs = System.currentTimeMillis(),
                    installedHash = available.candidateHash,
                    lastEditor = "update",
                    lastCheckedAtMs = System.currentTimeMillis(),
                    updateAvailable = false,
                    remoteHash = available.candidateHash,
                ),
            )
            if (!recorded) {
                // Files landed but the origin record did not: restore the previous
                // package and record instead of reporting a half-applied update.
                AppLog.e(TAG, "applyUpdate: origin write failed for $skillName; restoring previous package")
                restoreFromBackup(skillName)
                return@synchronized false
            }
            true
        }

    fun hasBackup(skillName: String): Boolean =
        backupDir(skillManager.getSkillsDir(), skillName).resolve("SKILL.md").isFile

    /**
     * Snapshot the installed package and origin record before an overwrite install
     * replaces them, so the previous version stays recoverable via [rollback].
     * True when there is nothing installed to snapshot.
     */
    fun backupCurrentForOverwrite(skillName: String): Boolean = synchronized(WRITE_LOCK) {
        val dir = skillManager.getSkillDir(skillName)
        if (dir == null || !dir.resolve("SKILL.md").isFile) return@synchronized true
        backupCurrent(skillName)
    }

    /**
     * Restore the pre-update backup, including its origin record. The package being
     * replaced becomes the new backup, so rollback toggles between the two versions
     * instead of destroying one. Every step's result is checked; a partial failure
     * attempts to put the original state back and reports false.
     */
    fun rollback(skillName: String): Boolean = synchronized(WRITE_LOCK) {
        if (!hasBackup(skillName)) return@synchronized false
        val backupFiles = try {
            readPackageDir(backupDir(skillManager.getSkillsDir(), skillName))
        } catch (e: IOException) {
            AppLog.w(TAG, "rollback: cannot read backup for $skillName", e)
            return@synchronized false
        }
        val backupMeta = readBackupMeta(skillName)
        val current = try {
            currentFiles(skillName)
        } catch (e: IOException) {
            AppLog.w(TAG, "rollback: cannot read installed package for $skillName", e)
            return@synchronized false
        }
        val currentMeta = readMeta(skillName)
        if (skillPackageProblem(backupFiles, skillName) != null) {
            AppLog.w(TAG, "rollback: backup package invalid for $skillName")
            return@synchronized false
        }
        if (!skillManager.saveSkillFileBytesAtomically(skillName, backupFiles)) {
            return@synchronized false
        }
        // The replaced package becomes the new backup only after the restore landed.
        val swapped = writePackageDir(backupDir(skillManager.getSkillsDir(), skillName), current) &&
            writeBackupMeta(skillName, currentMeta)
        val restoredMeta = (backupMeta ?: currentMeta).copy(
            installedHash = hashSkillFiles(backupFiles),
            lastEditor = "rollback",
            updateAvailable = false,
            remoteHash = "",
        )
        val metaWritten = writeMeta(skillName, restoredMeta)
        if (!swapped || !metaWritten) {
            AppLog.e(
                TAG,
                "rollback: partial failure for $skillName (backupSwap=$swapped meta=$metaWritten); " +
                    "attempting to restore the pre-rollback state",
            )
            val recovered = skillManager.saveSkillFileBytesAtomically(skillName, current) &&
                writePackageDir(backupDir(skillManager.getSkillsDir(), skillName), backupFiles) &&
                writeBackupMeta(skillName, backupMeta) &&
                writeMeta(skillName, currentMeta)
            if (!recovered) {
                AppLog.e(TAG, "rollback: recovery also failed for $skillName; state needs manual review")
            }
            return@synchronized false
        }
        true
    }

    /** Put the backup package and its origin record back after a failed apply. */
    private fun restoreFromBackup(skillName: String): Boolean {
        val backupFiles = try {
            readPackageDir(backupDir(skillManager.getSkillsDir(), skillName))
        } catch (e: IOException) {
            AppLog.e(TAG, "restoreFromBackup: cannot read backup for $skillName", e)
            return false
        }
        val restored = skillManager.saveSkillFileBytesAtomically(skillName, backupFiles)
        val meta = readBackupMeta(skillName)
        val metaWritten = meta == null || writeMeta(skillName, meta)
        if (!restored || !metaWritten) {
            AppLog.e(TAG, "restoreFromBackup: incomplete for $skillName (files=$restored meta=$metaWritten)")
        }
        return restored && metaWritten
    }

    private fun readBackupMeta(skillName: String): SkillOriginMeta? {
        val file = backupMetaFile(skillManager.getSkillsDir(), skillName)
        if (!file.isFile) return null
        return runCatching {
            me.rerere.rikkahub.data.files.readBoundedSkillText(file, MAX_SIDECAR_BYTES)
                ?.let { SkillOriginMeta.decode(it) }
        }.getOrNull()
    }

    private fun writeBackupMeta(skillName: String, meta: SkillOriginMeta?): Boolean = try {
        val file = backupMetaFile(skillManager.getSkillsDir(), skillName)
        if (meta == null) {
            !file.exists() || file.delete()
        } else {
            file.parentFile?.mkdirs()
            file.writeText(meta.encode())
            true
        }
    } catch (e: IOException) {
        AppLog.w(TAG, "writeBackupMeta: failed for $skillName", e)
        false
    }

    private fun backupCurrent(skillName: String): Boolean {
        val current = try {
            currentFiles(skillName)
        } catch (e: IOException) {
            AppLog.w(TAG, "backupCurrent: cannot read package for $skillName", e)
            return false
        }
        if (current.isEmpty()) return false
        return writePackageDir(backupDir(skillManager.getSkillsDir(), skillName), current) &&
            writeBackupMeta(skillName, readMeta(skillName))
    }

    private fun fetchRemotePackage(meta: SkillOriginMeta): Map<String, ByteArray> =
        when (meta.type) {
            SkillOriginType.REMOTE_GITHUB -> fetchGitHubPackage(meta)
            else -> {
                val url = meta.sourceUrl ?: throw SkillSourceGoneException("missing source url")
                // Only an explicitly private/LAN source host is exempted; a public
                // hostname remains guarded against DNS rebinding to private space.
                mapOf(
                    "SKILL.md" to fetchBytes(
                        url,
                        SkillManager.MAX_SKILL_FILE_BYTES,
                        explicitPrivateSkillSourceHost(url),
                    ),
                )
            }
        }

    private fun fetchGitHubPackage(meta: SkillOriginMeta): Map<String, ByteArray> {
        val repo = meta.githubRepo ?: throw SkillSourceGoneException("missing github repo")
        val ref = meta.githubRef?.takeIf { it.isNotBlank() } ?: "HEAD"
        // One recursive tree request plus raw downloads; see the fetcher for
        // why this stays far below the unauthenticated API quota.
        return GitHubSkillPackageFetcher(httpClient)
            .fetchPackage(repo, ref, meta.githubPath.orEmpty())
    }

    /**
     * GET [url] with the egress guard on every hop and a streaming byte cap, so an
     * oversized response is refused while reading instead of after allocation.
     * [allowedPrivateHost] exempts exactly that host (the bound source address).
     */
    private fun fetchBytes(url: String, limitBytes: Long, allowedPrivateHost: String?): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "rikkahub-agent/skill-update")
            .build()
        val client = httpClient.withEgressGuard(
            allowedPrivateHosts = allowedPrivateHost?.let { setOf(it) }.orEmpty(),
        )
        client.newCall(request).execute().use { response ->
            if (response.code == 404 || response.code == 410) {
                throw SkillSourceGoneException("HTTP ${response.code} for $url")
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            return response.body.byteStream().use { input ->
                readStreamLimited(input, limitBytes, url)
            }
        }
    }

    companion object {
        private const val MAX_SIDECAR_BYTES = 64L * 1024

        /** Serializes package writes (apply / rollback / overwrite backup). */
        private val WRITE_LOCK = Any()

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

/**
 * Read a package directory without following symbolic links. A link anywhere in
 * the tree, an unreadable file, or a package over the caps is an [IOException]
 * naming the relative path, never a silent skip or an outside file's bytes.
 */
private fun readPackageDir(dir: File): Map<String, ByteArray> {
    val files = LinkedHashMap<String, ByteArray>()
    var totalBytes = 0L
    Files.walk(dir.toPath()).use { stream ->
        val iterator = stream.iterator()
        while (iterator.hasNext()) {
            val path = iterator.next()
            if (path == dir.toPath()) continue
            val relative = dir.toPath().relativize(path).toString()
                .replace(File.separatorChar, '/')
            if (Files.isSymbolicLink(path)) {
                throw IOException("skill package contains a symbolic link: $relative")
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue
            if (isInternalSkillPath(relative)) continue
            if (files.size >= SkillManager.MAX_SKILL_PACKAGE_FILES) {
                throw IOException("skill package contains too many files")
            }
            val bytes = readBoundedBytes(path.toFile(), SkillManager.MAX_SKILL_PACKAGE_BYTES)
                ?: throw IOException("skill file exceeds the package size cap: $relative")
            totalBytes += bytes.size
            if (totalBytes > SkillManager.MAX_SKILL_PACKAGE_BYTES) {
                throw IOException("skill package exceeds the size cap")
            }
            files[relative] = bytes
        }
    }
    return files
}

private fun readBoundedBytes(file: File, limitBytes: Long): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    file.inputStream().use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limitBytes) return null
            out.write(buffer, 0, read)
        }
    }
    return out.toByteArray()
}

private fun writePackageDir(dir: File, files: Map<String, ByteArray>): Boolean {
    if (files.keys.any { isInternalSkillPath(it) }) {
        AppLog.w(TAG, "writePackageDir: refusing reserved app file in package for ${dir.absolutePath}")
        return false
    }
    return try {
        if (Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !deleteRecursivelyNoFollow(dir)
        ) {
            throw IOException("cannot clear previous backup directory")
        }
        dir.mkdirs()
        for ((relative, bytes) in files) {
            val target = dir.resolve(relative)
            // Containment on the canonical path, so a crafted relative path
            // cannot write outside the backup directory.
            if (!target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) {
                throw IOException("package path escapes its directory: $relative")
            }
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        true
    } catch (e: IOException) {
        AppLog.w(TAG, "writePackageDir: failed for ${dir.absolutePath}", e)
        false
    }
}

private fun backupDir(skillsDir: File, skillName: String): File =
    skillsDir.resolve(VERSIONS_DIR).resolve(skillName).resolve("previous")

private fun backupMetaFile(skillsDir: File, skillName: String): File =
    skillsDir.resolve(VERSIONS_DIR).resolve(skillName).resolve("previous-meta.json")

/**
 * Stock self-heal for skills renamed before the remote name was
 * recorded: a remote record without [SkillOriginMeta.remoteDeclaredName]
 * whose installed SKILL.md still declares a different name gets that
 * declared name persisted as the remote name, so update checks
 * validate against it instead of failing on every check. The
 * package itself is untouched, so the baseline hash stays valid.
 * A recorded remote name is never healed over.
 */
private fun healStockFrontmatterName(
    skillManager: SkillManager,
    skillName: String,
    meta: SkillOriginMeta,
    writeMeta: (SkillOriginMeta) -> Boolean,
): SkillOriginMeta {
    val declared = skillManager.getSkillDir(skillName)
        ?.let { skillManager.resolveSkillFile(skillName, "SKILL.md") }
        ?.takeIf { it.isFile }
        ?.let {
            runCatching {
                me.rerere.rikkahub.data.files.readBoundedSkillText(
                    it,
                    SkillManager.MAX_SKILL_FILE_BYTES,
                )
            }.getOrNull()
        }
        ?.let { SkillFrontmatterParser.parse(it)["name"] }
    val healedName = healedRemoteDeclaredName(meta, skillName, declared) ?: return meta
    val healed = meta.copy(remoteDeclaredName = healedName)
    if (writeMeta(healed)) {
        AppLog.i(TAG, "readMeta: healed remote declared name '$healedName' for $skillName")
        return healed
    }
    AppLog.w(TAG, "readMeta: could not persist healed remote name for $skillName")
    return meta
}
