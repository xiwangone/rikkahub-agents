package me.rerere.rikkahub.ui.pages.extensions.skills

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.files.SkillFrontmatter
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.skills.CatalogEntry
import me.rerere.rikkahub.skills.GitHubSkillPackageFetcher
import me.rerere.rikkahub.skills.SkillRateLimitException
import me.rerere.rikkahub.skills.MergedSkillCatalog
import me.rerere.rikkahub.skills.RemoteCatalogFetcher
import me.rerere.rikkahub.skills.SkillCatalog
import me.rerere.rikkahub.skills.SkillOriginMeta
import me.rerere.rikkahub.skills.SkillOriginType
import me.rerere.rikkahub.skills.SkillSourceStore
import me.rerere.rikkahub.skills.parseGitHubSkillSource
import me.rerere.rikkahub.skills.SkillStoreRepository
import me.rerere.rikkahub.skills.SkillStoreSource
import me.rerere.rikkahub.skills.SkillStoreSourceStore
import me.rerere.rikkahub.skills.SkillUrlImporter
import me.rerere.rikkahub.skills.isPrivateSkillCatalogEntryAllowed
import me.rerere.rikkahub.skills.SkillZipError
import me.rerere.rikkahub.skills.SkillZipImporter
import me.rerere.rikkahub.skills.loadCatalogFromAssets
import java.io.File
import java.nio.file.Files
import me.rerere.common.http.addCleartextGate
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.skills.skillPackageProblem
import me.rerere.workspace.deleteRecursivelyNoFollow
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import okhttp3.Request
import java.util.LinkedHashMap
import kotlin.collections.iterator
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog

class SkillsVM(
    private val context: Context,
    private val skillManager: SkillManager,
    private val urlImporter: SkillUrlImporter,
    private val sourceStore: SkillStoreSourceStore,
    private val fetcher: RemoteCatalogFetcher,
) : ViewModel() {
    companion object {
        private const val TAG = "SkillsVM"
        private const val MAX_MD_BYTES = 1L * 1024 * 1024 // 1 MB cap on local .md
        private const val MAX_IMPORT_FILE_BYTES = 20L * 1024 * 1024
        private const val MAX_IMPORT_TOTAL_BYTES = 20L * 1024 * 1024
        private const val MAX_IMPORT_FILES = 200
    }

    private val defaultSkillSeedLock = Any()
    @Volatile private var defaultSkillsSeeded = false

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    private val _origins = MutableStateFlow<Map<String, SkillOriginMeta>>(emptyMap())
    val origins = _origins.asStateFlow()

    private fun refreshOrigins() {
        _origins.value = _skills.value.associate { it.name to originStore.readMeta(it.name) }
    }

    /**
     * Phase 19D — flow-derived snapshot of currently-installed skill names. The catalog
     * sheet observes this so the "Install" / "Installed" button state stays in sync as
     * the user (or LLM) installs / deletes skills.
     */
    val installedSkillNames =
        _skills
            .map { list -> list.mapTo(mutableSetOf()) { it.name } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Phase 19D — bundled catalog. Loaded lazily on first access. */
    private val localCatalog: SkillCatalog by lazy { loadCatalogFromAssets(context) }

    // ---- Phase 19E: store sources + merged catalog ----

    private val repository = SkillStoreRepository(sourceStore, fetcher)

    private val originStore = SkillSourceStore(skillManager)

    /** Batch update check for the list page; see [SkillBatchCheckController]. */
    val batchChecker = SkillBatchCheckController(
        originStore = originStore,
        skillNames = { _skills.value.map { it.name } },
        onSkillChecked = { refreshOrigins() },
        scope = viewModelScope,
    )

    /** User-configured store sources (insertion order, enabled and disabled alike). */
    val storeSources: StateFlow<List<SkillStoreSource>> =
        sourceStore.sources.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _mergedCatalog = MutableStateFlow(MergedSkillCatalog())
    val mergedCatalog: StateFlow<MergedSkillCatalog> = _mergedCatalog.asStateFlow()

    private val _catalogLoading = MutableStateFlow(false)
    val catalogLoading: StateFlow<Boolean> = _catalogLoading.asStateFlow()

    init {
        refreshSkills()
        refreshCatalog()
    }

    /** Refresh the installed-skill snapshot when returning from a detail operation. */
    fun refreshSkills() {
        viewModelScope.launch(Dispatchers.IO) {
            // Startup seeding runs asynchronously in RikkaHubApp. Complete it before the
            // first UI snapshot so newly backfilled locale sidecars are reflected here.
            if (!defaultSkillsSeeded) synchronized(defaultSkillSeedLock) {
                if (!defaultSkillsSeeded) {
                    skillManager.seedDefaultSkillsIfNeeded()
                    defaultSkillsSeeded = true
                }
            }
            _skills.value = skillManager.listSkills()
            refreshOrigins()
        }
    }

    fun saveSkill(
        name: String,
        content: String,
        allowOverwrite: Boolean = false,
        onResult: (Boolean, String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val existed = skillManager.listSkills().any { it.name == name }
            // Hand-authoring over an existing name replaces the whole
            // directory (auxiliary files included); require the same explicit
            // overwrite confirmation the import paths use.
            if (existed && !allowOverwrite) {
                withContext(Dispatchers.Main) { onResult(false, "skill_exists:$name") }
                return@launch
            }
            val result = skillManager.saveSkill(name, content)
            if (result != null) {
                if (existed) {
                    originStore.touchEditor(name, "user")
                } else {
                    originStore.recordInstall(
                        name,
                        SkillOriginMeta(type = SkillOriginType.LOCAL_CREATED, lastEditor = "user"),
                    )
                }
            }
            _skills.value = skillManager.listSkills()
            refreshOrigins()
            withContext(Dispatchers.Main) {
                onResult(result != null, if (result != null) name else "")
            }
        }
    }

    fun deleteSkill(name: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = skillManager.deleteSkill(name)
            _skills.value = skillManager.listSkills()
            refreshOrigins()
            withContext(Dispatchers.Main) { onResult(deleted) }
        }
    }

    fun getSkillsDir() = skillManager.getSkillsDir()

    fun importSkillFromGitHub(
        repoUrl: String,
        allowOverwrite: Boolean = false,
        onResult: (Boolean, String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val info =
                    parseGitHubUrl(repoUrl) ?: run {
                        withContext(Dispatchers.Main) { onResult(false, "Invalid GitHub repository URL") }
                        return@launch
                    }

                // Collect all files with one recursive tree request (see fetcher)
                val files = mutableListOf<Pair<String, String>>() // relativePath -> downloadUrl
                val listed = listFilesRecursively(info.owner, info.repo, info.branch, info.path, files)
                if (!listed) {
                    withContext(Dispatchers.Main) { onResult(false, "Failed to list GitHub directory contents") }
                    return@launch
                }
                if (files.size > MAX_IMPORT_FILES) {
                    withContext(Dispatchers.Main) { onResult(false, "Skill contains too many files") }
                    return@launch
                }

                val skillMdEntry =
                    files.find { it.first == "SKILL.md" } ?: run {
                        withContext(Dispatchers.Main) { onResult(false, "No SKILL.md found in the directory") }
                        return@launch
                    }

                val skillMdBytes =
                    downloadBytes(skillMdEntry.second) ?: run {
                        withContext(
                            Dispatchers.Main,
                        ) { onResult(false, "Failed to download SKILL.md — check the URL and your network") }
                        return@launch
                    }

                val skillMdContent = skillMdBytes.toString(Charsets.UTF_8)
                val frontmatter = SkillFrontmatterParser.parse(skillMdContent)
                val name = frontmatter["name"]?.trim().orEmpty()
                githubSkillMdError(frontmatter)?.let { error ->
                    withContext(Dispatchers.Main) { onResult(false, error) }
                    return@launch
                }
                if (skillManager.skillInstalled(name) && !allowOverwrite) {
                    withContext(Dispatchers.Main) { onResult(false, overwritePrompt(name)) }
                    return@launch
                }

                val (fileContents, downloadError) = downloadSkillFiles(files, MAX_IMPORT_TOTAL_BYTES) { downloadBytes(it) }
                if (downloadError != null) {
                    withContext(Dispatchers.Main) { onResult(false, downloadError) }
                    return@launch
                }

                saveGitHubSkill(skillManager, originStore, name, fileContents, repoUrl, info.owner, info.repo, info.path, info.branch)?.let { error ->
                    withContext(Dispatchers.Main) { onResult(false, error) }
                    return@launch
                }

                _skills.value = skillManager.listSkills()
            refreshOrigins()
                withContext(Dispatchers.Main) { onResult(true, name) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onResult(false, e.message ?: context.resources.getString(R.string.error_unknown)) }
            }
        }
    }

    /**
     * Phase 19C — install a skill from a local file picked via SAF (`OpenDocument`).
     *
     * Accepts:
     *  - `.md` / `.markdown` (or `text/markdown` MIME): read up to [MAX_MD_BYTES] of UTF-8
     *    text, then run through [SkillUrlImporter.importFromText] (same format detection
     *    + HTML guard + transcoder pipeline as the GitHub URL path).
     *  - `.zip` (or `application/zip` MIME): extract via [SkillZipImporter] to a temp dir
     *    inside the app's cache, locate the SKILL.md, copy every file inside that root
     *    into the SkillManager via [SkillManager.saveSkillFilesAtomically].
     *
     * On failure, [onResult] receives `false` + a localised-string-key (`skill_import_*`)
     * the UI looks up via stringResource. On success, [onResult] receives `true` + the
     * installed skill's name.
     */
    fun importFromLocalFile(
        uri: Uri,
        allowOverwrite: Boolean = false,
        onResult: (success: Boolean, message: String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val type = detectFileType(uri)
            try {
                val outcome: Pair<Boolean, String> =
                    when (type) {
                        LocalFileType.Markdown -> importLocalMarkdown(uri, allowOverwrite)
                        LocalFileType.Zip -> importLocalZip(uri, allowOverwrite)
                        LocalFileType.Unsupported -> false to "skill_import_unsupported_file_type"
                    }
                _skills.value = skillManager.listSkills()
            refreshOrigins()
                withContext(Dispatchers.Main) { onResult(outcome.first, outcome.second) }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                AppLog.w(TAG, "importFromLocalFile failed for $uri", t)
                withContext(Dispatchers.Main) {
                    onResult(false, t.message ?: "skill_import_unsupported_file_type")
                }
            }
        }
    }

    /**
     * Phase 19D — install a skill from a [CatalogEntry].
     *
     * If the entry is `is_bundled = true`, this is a no-op (the skill is already on disk
     * via [SkillManager.seedDefaultSkillsIfNeeded]) and we return success immediately so
     * the UI flips its row to "Installed". Otherwise [CatalogEntry.sourceUrl] is fetched
     * via [SkillUrlImporter.importFromUrl] under a 30-second hard timeout — same surface
     * as the existing GitHub-URL import path, including HTML guard + format detector.
     */
    fun installFromCatalog(
        entry: CatalogEntry,
        allowOverwrite: Boolean = false,
        onResult: (success: Boolean, message: String) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            if (entry.isBundled && entry.archived) {
                // Phase 19E — archived bundled skill: install on demand from assets.
                val installed = skillManager.installArchivedSkill(entry.name)
                val ok = installed && originStore.recordInstall(
                    entry.name,
                    SkillOriginMeta(type = SkillOriginType.BUILTIN, lastEditor = "builtin"),
                )
                _skills.value = skillManager.listSkills()
            refreshOrigins()
                withContext(Dispatchers.Main) {
                    onResult(ok, if (ok) entry.name else "skill_catalog_install_failed")
                }
                return@launch
            }
            if (entry.isBundled) {
                // 无条件从 assets 重装：清除删除记录，删掉磁盘上的旧目录
                // （含用户覆盖安装留下的 .user-overridden 标记）后重新种入，
                // 即「恢复内置版」。用户此前的本地改动会被替换掉。
                val reinstalled = skillManager.reinstallBundledSkill(entry.name)
                val recorded = reinstalled && originStore.recordInstall(
                    entry.name,
                    SkillOriginMeta(type = SkillOriginType.BUILTIN, lastEditor = "builtin"),
                )
                _skills.value = skillManager.listSkills()
            refreshOrigins()
                withContext(Dispatchers.Main) {
                    onResult(
                        recorded,
                        if (recorded) entry.name else "skill_catalog_install_failed",
                    )
                }
                return@launch
            }
            val url = entry.sourceUrl
            if (url.isNullOrBlank()) {
                withContext(Dispatchers.Main) { onResult(false, "skill_catalog_install_failed") }
                return@launch
            }
            val configuredSources =
                if (entry.sourceId != null) sourceStore.currentSources() else emptyList()
            val result =
                withTimeoutOrNull(30_000) {
                    // The catalog entry the user tapped pins the expected name: a
                    // body declaring a different skill is refused, never installed
                    // over that other skill. A user-configured store source is the
                    // explicit confirmation for its host being a LAN address.
                    urlImporter.importFromUrl(
                        url,
                        expectedName = entry.name,
                        allowOverwrite = allowOverwrite,
                        allowPrivateHost = isPrivateSkillCatalogEntryAllowed(
                            sourceId = entry.sourceId,
                            entryUrl = url,
                            configuredSources = configuredSources,
                        ),
                    )
                }
            val (ok, msg) =
                when (result) {
                    null -> false to "skill_catalog_install_failed"
                    is SkillUrlImporter.Result.Ok ->
                        if (result.warning != null) {
                            false to result.warning
                        } else {
                            true to result.metadata.name
                        }
                    is SkillUrlImporter.Result.Err ->
                        if (result.code == "skill_exists") {
                            false to overwritePrompt(entry.name)
                        } else {
                            false to result.detail
                        }
                }
            _skills.value = skillManager.listSkills()
            refreshOrigins()
            withContext(Dispatchers.Main) { onResult(ok, msg) }
        }
    }

    // ---- Phase 19E: store source management ----

    /**
     * Re-fetch every enabled source and rebuild the merged catalog. Safe to call
     * repeatedly (the sheet calls it on open and on pull-to-refresh); failures never
     * throw — they surface as per-source statuses in [mergedCatalog].
     */
    fun refreshCatalog() {
        viewModelScope.launch {
            AppLog.i(TAG, "refreshCatalog: start")
            _catalogLoading.value = true
            try {
                val merged = repository.load(localCatalog)
                AppLog.i(TAG, "refreshCatalog: loaded entries=${merged.entries.size} statuses=${merged.sourceStatuses}")
                _mergedCatalog.value = merged
                AppLog.i(TAG, "refreshCatalog: assigned")
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.e(TAG, "refreshCatalog: FAILED", t)
            } finally {
                _catalogLoading.value = false
            }
        }
    }

    /**
     * Add (or re-enable) a store source. Returns false when the URL is unusable or the
     * source cap is reached — the UI shows the matching error string.
     */
    fun addStoreSource(
        name: String,
        url: String,
        onResult: (success: Boolean) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val created = sourceStore.add(name, url)
            AppLog.i(TAG, "addStoreSource: url=$url created=${created?.id}")
            withContext(Dispatchers.Main) { onResult(created != null) }
            if (created != null) refreshCatalog()
        }
    }

    /** Remove a source and drop its cached catalog body. */
    fun removeStoreSource(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            sourceStore.remove(id)
            fetcher.invalidateCache(id)
            refreshCatalog()
        }
    }

    /** Toggle a source; disabled sources contribute no entries. */
    fun setStoreSourceEnabled(
        id: String,
        enabled: Boolean,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            sourceStore.setEnabled(id, enabled)
            refreshCatalog()
        }
    }

    /**
     * Restore the pristine built-in copy of a bundled skill: wipes the on-disk directory
     * (including any `.user-overridden` marker from a previous override-install) and
     * re-copies from assets. The user's local edits to that skill are replaced.
     *
     * Archived skills (shipped but not seeded) restore from `assets/skill-archive/`.
     */
    fun restoreBundledSkill(
        name: String,
        onResult: (success: Boolean) -> Unit,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok =
                if (name in skillManager.archivedSkillNames()) {
                    skillManager.installArchivedSkill(name)
                } else {
                    skillManager.reinstallBundledSkill(name)
                }
            _skills.value = skillManager.listSkills()
            refreshOrigins()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    /** True when [name] is a bundled (restorable) skill in the local catalog. */
    fun isBundledSkillName(name: String): Boolean = localCatalog.skills.any { it.name == name && it.isBundled }

    fun isReadOnlyBuiltin(name: String): Boolean = skillManager.isBuiltinSkillName(name)

    private enum class LocalFileType { Markdown, Zip, Unsupported }
    private fun detectFileType(uri: Uri): LocalFileType {
        val mime = context.contentResolver.getType(uri)?.lowercase()
        if (mime != null) {
            if (mime == "text/markdown" || mime == "text/x-markdown" || mime == "text/plain") {
                return LocalFileType.Markdown
            }
            if (mime == "application/zip" || mime == "application/x-zip-compressed") {
                return LocalFileType.Zip
            }
        }
        // Fall back to the displayed filename. Some pickers (e.g. Files by Google) don't
        // attach a MIME type for `.md` and surface it as `application/octet-stream`.
        val name = queryDisplayName(uri)?.lowercase().orEmpty()
        return when {
            name.endsWith(".md") || name.endsWith(".markdown") -> LocalFileType.Markdown
            name.endsWith(".zip") -> LocalFileType.Zip
            else -> LocalFileType.Unsupported
        }
    }

    private fun queryDisplayName(uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf("_display_name"), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()

    private fun importLocalMarkdown(uri: Uri, allowOverwrite: Boolean): Pair<Boolean, String> {
        val bytes =
            context.contentResolver.openInputStream(uri)?.use { input ->
                // Read up to MAX_MD_BYTES + 1 to detect overflow without materialising the
                // whole stream blindly.
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_MD_BYTES) {
                        // Use the markdown-specific cap error, not the zip cap key.
                        return false to "skill_import_md_too_large"
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } ?: return false to "skill_import_unsupported_file_type"
        val text = bytes.toString(Charsets.UTF_8)
        if (text.isBlank()) {
            return false to "skill_import_empty_file"
        }
        val sourceLabel = queryDisplayName(uri) ?: "local_file"
        val result = urlImporter.importFromText(
            text,
            sourceLabel = sourceLabel,
            allowOverwrite = allowOverwrite,
        )
        if (result is SkillUrlImporter.Result.Ok) {
            val recorded = originStore.recordInstall(
                result.metadata.name,
                SkillOriginMeta(
                    type = SkillOriginType.LOCAL_FILE,
                    fileName = sourceLabel,
                    lastEditor = "import",
                ),
            )
            if (!recorded) {
                return false to "skill_import_origin_record_failed"
            }
        }
        return when (result) {
            is SkillUrlImporter.Result.Ok -> true to result.metadata.name
            is SkillUrlImporter.Result.Err ->
                if (result.code == "skill_exists") {
                    // The declared name is inside the detail; the UI prompt needs it.
                    val declared = SkillFrontmatterParser.parse(text)["name"]?.trim().orEmpty()
                    false to overwritePrompt(declared)
                } else {
                    false to result.detail
                }
        }
    }

    private fun importLocalZip(uri: Uri, allowOverwrite: Boolean): Pair<Boolean, String> {
        // Extract into a uniquely-named temp dir under cache so we never collide with
        // another import-in-flight. We delete it on success or failure.
        val tempRoot = File(context.cacheDir, "skill-zip-import")
        tempRoot.mkdirs()
        val workDir = Files.createTempDirectory(tempRoot.toPath(), "extract-").toFile()
        try {
            val skillRoot =
                context.contentResolver.openInputStream(uri)?.use { input ->
                    SkillZipImporter.extractZipToDir(input, workDir)
                } ?: return false to "skill_import_unsupported_file_type"
            if (skillRoot.isFailure) {
                return false to zipImportErrorKey(skillRoot.exceptionOrNull())
            }
            val rootDir = skillRoot.getOrThrow()
            val skillMd =
                rootDir.resolve("SKILL.md").takeIf { it.exists() }
                    ?: rootDir.listFiles()?.firstOrNull { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }
                    ?: return false to "skill_import_missing_skill_md"
            val frontmatter = SkillFrontmatterParser.parse(skillMd.readText())
            val skillName =
                frontmatter["name"]?.trim()?.takeIf { it.isNotBlank() }
                    ?: return false to "skill_import_missing_skill_md"
            if (!skillName.matches(Regex("^[a-z0-9_-]{1,40}$"))) {
                return false to "skill_import_invalid_name"
            }
            if (skillManager.skillInstalled(skillName) && !allowOverwrite) {
                return false to overwritePrompt(skillName)
            }
            val files = collectSkillFiles(rootDir)
            val problem = skillPackageProblem(files, skillName)
            if (problem != null) {
                AppLog.w(TAG, "importLocalZip: $problem")
                return false to "skill_import_invalid_package"
            }
            if (skillManager.skillInstalled(skillName) && !originStore.backupCurrentForOverwrite(skillName)) {
                return false to "skill_import_backup_failed"
            }
            val saved = skillManager.saveSkillFileBytesAtomically(skillName, files)
            if (!saved) return false to "skill_import_unsupported_file_type"
            val recorded = originStore.recordInstall(
                skillName,
                SkillOriginMeta(
                    type = SkillOriginType.LOCAL_FILE,
                    fileName = queryDisplayName(uri) ?: "local_file",
                    lastEditor = "import",
                ),
            )
            return if (recorded) {
                true to skillName
            } else {
                false to "skill_import_origin_record_failed"
            }
        } finally {
            runCatching { deleteRecursivelyNoFollow(workDir) }
        }
    }

    /**
     * List every file of the skill directory. One recursive tree request
     * covers all subdirectories, so importing a folder-shaped skill does not
     * spend one API request per directory. A rate-limit answer propagates so
     * the user sees when the quota resets instead of a generic failure.
     */
    // Shared across skill imports/checks so connection and thread pools are reused.
    // Plain http stays approval-gated via addCleartextGate (not silently bypassed).
    private val skillApiClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .addCleartextGate()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val skillDownloadClient: OkHttpClient by lazy {
        skillApiClient.withEgressGuard()
    }

    private fun listFilesRecursively(
        owner: String,
        repo: String,
        branch: String,
        basePath: String,
        result: MutableList<Pair<String, String>>,
    ): Boolean {
        val listed = try {
            GitHubSkillPackageFetcher(skillApiClient).listFiles("$owner/$repo", branch, basePath)
        } catch (e: SkillRateLimitException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "listFilesRecursively failed for $owner/$repo@$branch:$basePath", e)
            return false
        }
        for (file in listed) result.add(file.relativePath to file.downloadUrl)
        return true
    }

    private data class GitHubRepoInfo(
        val owner: String,
        val repo: String,
        val branch: String,
        val path: String,
    )

    private fun parseGitHubUrl(url: String): GitHubRepoInfo? {
        val trimmed = url.trim().trimEnd('/')
        // https://github.com/owner/repo
        // https://github.com/owner/repo/tree/branch
        // https://github.com/owner/repo/tree/branch/sub/path
        val regex = Regex("""https://github\.com/([^/]+)/([^/]+)(?:/tree/([^/]+)(/.*)?)?""")
        val match = regex.matchEntire(trimmed) ?: return null
        val owner = match.groupValues[1]
        val repo = match.groupValues[2]
        val branch = match.groupValues[3].ifBlank { "HEAD" }
        val subPath = match.groupValues[4].trimStart('/')
        return GitHubRepoInfo(owner, repo, branch, subPath)
    }

    private fun downloadText(url: String): String? = downloadBytes(url)?.toString(Charsets.UTF_8)

    private fun downloadBytes(url: String): ByteArray? {
        // Guarded client: download URLs come from the API response, so every hop
        // is checked against private targets and plain-http approval before connecting.
        val request = Request.Builder().url(url).header("User-Agent", "RikkaHub").build()
        return runCatching {
            skillDownloadClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body.byteStream().use { readLimited(it) }
            }
        }.getOrNull()
    }

    /** 读取全部字节；超过 [MAX_IMPORT_FILE_BYTES] 时返回 null，由调用方按失败处理。 */
    private fun readLimited(input: java.io.InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_IMPORT_FILE_BYTES) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}

/** Callback message asking the UI to confirm overwriting [name] and retry. */
private fun overwritePrompt(name: String): String = "skill_exists:$name"

private fun SkillManager.skillInstalled(name: String): Boolean =
    listSkills().any { it.name.equals(name, ignoreCase = true) }

/** Validation error for a GitHub-imported SKILL.md frontmatter, or null when usable. */
private fun githubSkillMdError(frontmatter: SkillFrontmatter): String? {
    val name = frontmatter["name"]?.trim()
    if (name.isNullOrBlank()) return "SKILL.md is missing the required 'name' field"
    if (!name.matches(Regex("^[a-z0-9_-]{1,40}$"))) {
        return "SKILL.md declares an invalid skill name: $name"
    }
    if (frontmatter["description"].isNullOrBlank()) {
        return "SKILL.md is missing the required 'description' field"
    }
    return null
}

/** Download every listed file; returns contents to error message (exactly one is usable). */
private fun downloadSkillFiles(
    files: List<Pair<String, String>>,
    maxTotalBytes: Long,
    download: (String) -> ByteArray?,
): Pair<LinkedHashMap<String, ByteArray>, String?> {
    val contents = LinkedHashMap<String, ByteArray>()
    var totalBytes = 0L
    for ((relativePath, downloadUrl) in files) {
        val content = download(downloadUrl)
            ?: return contents to "Failed to download file: $relativePath"
        totalBytes += content.size
        if (totalBytes > maxTotalBytes) {
            return contents to "Skill exceeds the 20 MB import limit"
        }
        contents[relativePath] = content
    }
    return contents to null
}

private fun zipImportErrorKey(err: Throwable?): String =
    when (err) {
        is SkillZipError.MissingSkillMd -> "skill_import_missing_skill_md"
        is SkillZipError.PathTraversal -> "skill_import_path_traversal"
        is SkillZipError.TooLarge -> "skill_import_zip_too_large"
        else -> "skill_import_unsupported_file_type"
    }

/**
 * Collect every file under [rootDir] as raw bytes: attachments (images, fonts)
 * survive import byte-for-byte, not round-tripped through text decoding. A
 * case-variant SKILL.md name is normalized to the canonical file name.
 */
private fun collectSkillFiles(rootDir: File): LinkedHashMap<String, ByteArray> {
    val files = LinkedHashMap<String, ByteArray>()
    rootDir.walkTopDown().filter { it.isFile }.forEach { f ->
        val rel = f.relativeTo(rootDir).path.replace(File.separatorChar, '/')
        files[rel] = f.readBytes()
    }
    if ("SKILL.md" !in files) {
        val variant = files.keys.firstOrNull { it.equals("SKILL.md", ignoreCase = true) }
        if (variant != null) files["SKILL.md"] = files.remove(variant) ?: ByteArray(0)
    }
    return files
}

/** Validate, snapshot, save and record a GitHub-imported package; error message or null. */
private fun saveGitHubSkill(
    skillManager: SkillManager,
    originStore: SkillSourceStore,
    name: String,
    fileContents: Map<String, ByteArray>,
    repoUrl: String,
    owner: String,
    repo: String,
    path: String,
    branch: String,
): String? {
    skillPackageProblem(fileContents, name)?.let { return it }
    if (skillManager.skillInstalled(name) && !originStore.backupCurrentForOverwrite(name)) {
        return "Could not snapshot the installed '$name' before overwriting"
    }
    if (!skillManager.saveSkillFileBytesAtomically(name, fileContents)) {
        return "Failed to save skill files"
    }
    val github = parseGitHubSkillSource(repoUrl)
    val recorded = originStore.recordInstall(
        name,
        SkillOriginMeta(
            type = SkillOriginType.REMOTE_GITHUB,
            sourceUrl = repoUrl,
            githubRepo = github?.repoSlug ?: "$owner/$repo",
            githubPath = path,
            githubRef = branch,
            lastEditor = "import",
        ),
    )
    return if (recorded) {
        null
    } else {
        "Skill installed but its origin record could not be saved"
    }
}
