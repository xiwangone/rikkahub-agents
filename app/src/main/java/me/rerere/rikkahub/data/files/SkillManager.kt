package me.rerere.rikkahub.data.files

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.workspace.deleteRecursivelyNoFollow

class SkillManager(
    internal val context: Context,
    internal val settingsStore: SettingsStore,
) {
    companion object {
        private const val TAG = "SkillManager"

        /**
         * Upper bound on the size of a skill file we will read whole into memory and
         * cache. Skill bodies are prose/markdown meant to be inlined into the prompt;
         * a multi-megabyte file is either a mistake or an attempt to blow up the
         * context window / cache. Reads above this cap are refused (see [readCached]
         * and the `use_skill` read paths in SkillsTools) rather than silently loaded.
         */
        const val MAX_SKILL_FILE_BYTES: Long = 512L * 1024L

        /** Whole-package caps for an atomic skill save (import / update / rollback). */
        const val MAX_SKILL_PACKAGE_FILES: Int = 200
        const val MAX_SKILL_PACKAGE_BYTES: Long = 20L * 1024L * 1024L

        /**
         * Sentinel marking a bundled skill whose on-disk copy was explicitly replaced
         * by the user (overwrite-install, import, or hand-authoring over a bundled
         * name — see [saveSkillFileBytesAtomically]). While this file exists,
         * [seedDefaultSkillsIfNeeded] never re-seeds the skill from assets, so the
         * user's version survives app upgrades instead of being clobbered by the
         * (possibly older) bundled copy. Cleared together with the directory by
         * [deleteSkill], and by [reinstallBundledSkill] ("恢复内置版").
         */
        private const val USER_OVERRIDE_SENTINEL = ".user-overridden"

        /** Rollback snapshots root under the skills dir; must match SkillSourceStore. */
        internal const val VERSIONS_DIR_NAME = ".skill-versions"
    }

    /** Thrown by [readCached] when a skill file exceeds [MAX_SKILL_FILE_BYTES]. */
    class SkillFileTooLargeException(val lengthBytes: Long) :
        java.io.IOException("Skill file is $lengthBytes bytes, over the ${MAX_SKILL_FILE_BYTES}-byte cap")

    fun getSkillsDir(): File {
        val dir = context.filesDir.resolve(FileFolders.SKILLS)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    // Metadata list cache: scanning every skill directory and parsing each
    // frontmatter on every call is O(installed skills) file reads per turn.
    // The fingerprint below only stats directory entries and SKILL.md files,
    // so external edits (install/delete/rename/content change) still miss
    // the cache, while an unchanged library is served from memory. Mutating
    // methods also invalidate explicitly.
    private val skillListCache = SkillListCache()

    internal fun invalidateSkillListCache() = skillListCache.invalidate()

    fun listSkills(localeTag: String? = null): List<SkillMetadata> {
        val tag = localeTag ?: this.currentSkillLocaleTag()
        val skills = skillListCache.get(skillListFingerprint(tag)) { loadSkills(tag) }
        return skills
    }

    /**
     * Cheap change fingerprint for [listSkills]: locale, user skill directory
     * names, and SKILL.md (plus localized variant) mtime/length, and the same
     * for the builtin cache mirror. Stats only, no file reads.
     */
    private fun skillListFingerprint(localeTag: String): String {
        val out = StringBuilder(localeTag)
        fun stat(file: File?) {
            if (file == null) {
                out.append("|-")
            } else {
                out.append('|').append(file.name).append(':')
                    .append(file.lastModified()).append(':').append(file.length())
            }
        }
        getSkillsDir().listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath()) }
            .sortedBy { it.name }
            .forEach { dir ->
                out.append('\n').append(dir.name)
                stat(dir.resolve("SKILL.md").takeIf { it.isFile })
                stat(SkillPaths.resolveLocalizedSkillFile(dir, "SKILL.md", localeTag))
            }
        out.append("\n#builtins")
        val builtinNames = runCatching {
            context.assets.list("builtin-skills").orEmpty()
        }.getOrDefault(emptyArray())
        builtinNames.sorted().forEach { name ->
            out.append('\n').append(name)
            val dir = builtinCacheDir().resolve(name)
            stat(dir.resolve("SKILL.md").takeIf { it.isFile })
            stat(SkillPaths.resolveLocalizedSkillFile(dir, "SKILL.md", localeTag))
        }
        return out.toString()
    }

    private fun loadSkills(tag: String): List<SkillMetadata> {
        val userSkills = getSkillsDir().listFiles()
            // Hidden entries are app-internal state (version backups, staging dirs),
            // never user skills; a symlinked directory is not followed either, so a
            // link planted in the skills root cannot surface outside content as a skill.
            ?.filter { it.isDirectory && !it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath()) }
            ?.mapNotNull { dir ->
                val defaultFile = SkillPaths.resolveSkillFile(dir, "SKILL.md") ?: return@mapNotNull null
                if (!defaultFile.isFile) return@mapNotNull null
                val localized = SkillPaths.resolveLocalizedSkillFile(dir, "SKILL.md", tag) ?: defaultFile
                parseSkillFile(localized, dir, SkillSource.USER) ?: parseSkillFile(defaultFile, dir, SkillSource.USER)
            }.orEmpty()
        // Builtins are loaded from their own APK asset root into a private cache mirror;
        // unlike default-skills they are never seeded into the editable /skills directory.
        val builtins = loadBuiltinSkills(tag)
        val builtinNames = builtins.mapTo(HashSet()) { it.name.normalizedSkillKey() }
        val markedUsers = userSkills.map { skill ->
            if (skill.name.normalizedSkillKey() in builtinNames) skill.copy(source = SkillSource.USER_OVERRIDE) else skill
        }
        val userNames = markedUsers.mapTo(HashSet()) { it.name.normalizedSkillKey() }
        // A user copy always wins, and its source marker makes the collision visible in the UI.
        return markedUsers + builtins.filterNot { it.name.normalizedSkillKey() in userNames }
    }

    fun readSkillBody(skillName: String, localeTag: String? = null): String? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        val skillFile = SkillPaths.resolveLocalizedSkillFile(
            skillDir, "SKILL.md", localeTag ?: this.currentSkillLocaleTag()
        ) ?: return null
        if (!skillFile.exists()) return null
        return try {
            SkillFrontmatterParser.extractBody(readCached(skillFile))
        } catch (e: SkillFileTooLargeException) {
            AppLog.w(TAG, "readSkillBody: $skillName exceeds the size cap", e)
            null
        }
    }

    fun readSkillContent(skillName: String, localeTag: String? = null): String? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        val skillFile = SkillPaths.resolveLocalizedSkillFile(
            skillDir, "SKILL.md", localeTag ?: this.currentSkillLocaleTag()
        ) ?: return null
        if (!skillFile.exists()) return null
        return try {
            readCached(skillFile)
        } catch (e: SkillFileTooLargeException) {
            AppLog.w(TAG, "readSkillContent: $skillName exceeds the size cap", e)
            null
        }
    }

    /**
     * Phase 16 audit fix — read-only accessor backing the `skill_get_content` LLM tool.
     *
     * Returns the parsed frontmatter (name / description / format / source label) plus the
     * markdown body and an optional args schema, or null when [skillName] does not resolve
     * to a skill directory with a readable SKILL.md. Reads from the same on-disk location
     * the install tools write to — no new persistence layer.
     *
     * `format` and `sourceLabel` are pulled from the optional `format:` / `source-url:`
     * frontmatter keys the install path writes; both are absent on hand-authored skills.
     * `argsSchema` is the optional `args_schema:` frontmatter key, parsed as a flat JSON
     * object string (the frontmatter parser is line-oriented, so a skill author declares it
     * on a single line); malformed or non-object values are dropped rather than surfaced.
     */
    fun getContent(skillName: String, localeTag: String? = null): SkillContent? =
        (getContentResult(skillName, localeTag) as? SkillContentResult.Ok)?.content

    /**
     * [getContent] with the failure reason kept distinct, so callers never have to
     * guess whether a null meant missing, oversized, malformed, or path-rejected —
     * and never fall back to an unbounded direct read to find out.
     */
    fun getContentResult(skillName: String, localeTag: String? = null): SkillContentResult {
        val skillDir = resolveSkillDir(skillName) ?: return SkillContentResult.NotFound
        val defaultFile = SkillPaths.resolveSkillFile(skillDir, "SKILL.md")
            ?: return SkillContentResult.PathRejected
        if (!defaultFile.isFile) return SkillContentResult.NotFound
        val localized = SkillPaths.resolveLocalizedSkillFile(
            skillDir, "SKILL.md", localeTag ?: this.currentSkillLocaleTag()
        ) ?: return SkillContentResult.PathRejected
        val primary = parseContentResult(localized)
        if (primary is SkillContentResult.Ok || localized == defaultFile) return primary
        // A localized variant that is oversized or malformed falls back to the
        // default file, but a path rejection never does.
        if (primary is SkillContentResult.PathRejected) return primary
        return parseContentResult(defaultFile)
    }

    private fun parseContentResult(skillFile: File): SkillContentResult {
        if (!skillFile.isFile) return SkillContentResult.NotFound
        val raw = try {
            readCached(skillFile)
        } catch (e: SkillFileTooLargeException) {
            return SkillContentResult.TooLarge(e.lengthBytes)
        } catch (e: IOException) {
            AppLog.w(TAG, "getContent: cannot read ${skillFile.absolutePath}", e)
            return SkillContentResult.NotFound
        }
        val frontmatter = SkillFrontmatterParser.parse(raw)
        val name = frontmatter["name"]?.takeIf { it.isNotBlank() }
            ?: return SkillContentResult.InvalidMetadata("missing name")
        val description = frontmatter["description"]?.takeIf { it.isNotBlank() }
            ?: return SkillContentResult.InvalidMetadata("missing description")
        val argsSchema = frontmatter["args_schema"]?.takeIf { it.isNotBlank() }?.let { rawSchema ->
            runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(rawSchema)
            }.getOrNull() as? kotlinx.serialization.json.JsonObject
        }
        return SkillContentResult.Ok(
            SkillContent(
                name = name,
                description = description,
                format = frontmatter["format"]?.takeIf { it.isNotBlank() },
                sourceLabel = frontmatter["source-url"]?.takeIf { it.isNotBlank() },
                contentMd = SkillFrontmatterParser.extractBody(raw),
                argsSchema = argsSchema,
            )
        )
    }

    /**
     * Read the body of an arbitrary file inside [skillName]'s directory (e.g. an
     * `auto_load_path` such as `SOUL.md`). Returns null if the skill or relative path
     * does not resolve, or the file does not exist. Backed by the same mtime-aware cache
     * used by [readSkillBody] / [readSkillContent], so the per-turn auto-load reads in
     * `SkillsTools.systemPrompt` are O(stat) on cache hit, not O(read).
     */
    fun readSkillFileCached(skillName: String, relativePath: String, localeTag: String? = null): String? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        // Same locale resolution as SKILL.md, so an auto_load_path like SOUL.md
        // resolves to SOUL.<lang>.md when the skill ships that translation.
        // Containment-checked by SkillPaths (an escaping relativePath fails here).
        val target = SkillPaths.resolveLocalizedSkillFile(
            skillDir, relativePath, localeTag ?: this.currentSkillLocaleTag()
        ) ?: return null
        if (!target.exists()) return null
        return readCached(target)
    }

    // ---- mtime-aware in-memory cache for SKILL.md and auto-loaded sidecars ----

    private data class CachedFile(val lastModifiedMs: Long, val length: Long, val text: String)

    private val bodyCache = java.util.concurrent.ConcurrentHashMap<String, CachedFile>()

    /**
     * Return [file]'s text, serving from [bodyCache] when both `lastModified` and
     * `length` match the cached values — invalidation falls out of the file system,
     * no explicit write hook needed (write paths necessarily change the mtime). Falls
     * back to a direct read on any cache miss / stat failure / anomalous length jump.
     */
    private fun readCached(file: File): String {
        val key = file.absolutePath
        val mtime = file.lastModified()
        val len = file.length()
        // Refuse oversized files before reading or caching them so a huge skill file
        // can never be loaded whole into memory or pinned in bodyCache. Checked on
        // every call (not just cache misses) so a file that grows past the cap after
        // a small initial read is caught on the next access.
        if (len > MAX_SKILL_FILE_BYTES) {
            bodyCache.remove(key)
            throw SkillFileTooLargeException(len)
        }
        val hit = bodyCache[key]
        if (hit != null && hit.lastModifiedMs == mtime && hit.length == len) {
            return hit.text
        }
        val text = readBoundedSkillText(file, MAX_SKILL_FILE_BYTES)
            ?: throw SkillFileTooLargeException(file.length())
        bodyCache[key] = CachedFile(mtime, len, text)
        return text
    }

    fun saveSkill(name: String, content: String): SkillMetadata? {
        // 通过原子写入(staging + rename)落盘，避免直接 mkdirs 失败时
        // writeText 抛出 FileNotFoundException 导致崩溃
        if (!saveSkillFileBytesAtomically(name, mapOf("SKILL.md" to content.toByteArray()))) {
            return null
        }
        val skillDir = resolveSkillDir(name) ?: return null
        return parseSkillFile(skillDir.resolve("SKILL.md"), skillDir)
    }

    /** 断链也算在盘上：exists() 跟随链接会把断链误判不存在，清理/备份就漏掉它。 */
    internal fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    suspend fun deleteSkill(name: String): Boolean = withContext(Dispatchers.IO) {
        invalidateSkillListCache()
        val skillDir = resolveUserSkillDir(name)?.takeIf { it.isDirectory && it.resolve("SKILL.md").isFile }
            ?: return@withContext false
        // 目录一删，里面的 .seeded 哨兵也没了，单看磁盘分不清「没装过」和「装过又删」。
        // 因此删除前先判断是否内置技能，并把这次删除记到技能目录之外。
        val isBundled = name in bundledSkillNames()
        val deleted = deleteRecursivelyNoFollow(skillDir)
        // 目录删掉但快照/密钥没清干净也算失败：残留会在同名技能重装时复活，
        // 只记日志报成功等于静默吞掉。设置更新照常做（技能本体已不在）。
        var cleanupOk = true
        if (deleted) {
            // Rollback snapshots and JS secrets live outside the skill
            // directory; leaving them would resurrect the old version (and
            // its secrets) if a same-named skill is installed later.
            val versionsDir = getSkillsDir().resolve(VERSIONS_DIR_NAME).resolve(name)
            if (existsNoFollow(versionsDir) && !deleteRecursivelyNoFollow(versionsDir)) {
                cleanupOk = false
                AppLog.w(TAG, "deleteSkill: could not remove rollback snapshots for $name")
            }
            runCatching {
                me.rerere.rikkahub.skills.js.SkillSecretsStore(context).removeAllForSkill(name)
            }.onFailure {
                cleanupOk = false
                AppLog.w(TAG, "deleteSkill: could not remove JS secrets for $name", it)
            }
            settingsStore.update { settings ->
                settings.copy(
                    deletedBundledSkills = deletedBundledSkillsAfterDelete(
                        current = settings.deletedBundledSkills,
                        deletedName = name,
                        isBundled = isBundled,
                    ),
                    assistants = settings.assistants.map { assistant ->
                        if (assistant.enabledSkills.contains(name)) {
                            assistant.copy(enabledSkills = assistant.enabledSkills - name)
                        } else {
                            assistant
                        }
                    }
                )
            }
        }
        deleted && cleanupOk
    }

    /**
     * 清除 [name] 的删除记录并**无条件**从 assets 重新种入，供用户从技能目录重新安装一个内置技能。
     *
     * 先删掉目标目录再走种入流程：目录一删，`.user-overridden`（用户覆盖安装标记）与
     * `.core-bundled-hash`（hash 哨兵）随之消失，core 与非 core 分支都会重新播种，
     * 磁盘上得到的必然是 assets 里的当前版本。对「用户覆盖安装/手改过又后悔」的场景，
     * 这就是恢复内置版的入口。
     */
    /**
     * @return 是否真的恢复成内置版。旧目录删不掉时不往上叠种（新旧文件混杂
     * 还报成功是最坏结果），保留旧版并返回 false；种入后核 SKILL.md 落地，
     * 没落地同样返回 false，调用方必须明示失败。
     */
    suspend fun reinstallBundledSkill(name: String): Boolean {
        invalidateSkillListCache()
        val targetDir = resolveUserSkillDir(name) ?: return false
        if (existsNoFollow(targetDir) && !deleteRecursivelyNoFollow(targetDir)) {
            AppLog.w(TAG, "reinstallBundledSkill: could not remove old copy of $name")
            return false
        }
        settingsStore.update { settings ->
            settings.copy(deletedBundledSkills = settings.deletedBundledSkills - name)
        }
        seedDefaultSkillsIfNeeded()
        val installed = targetDir.resolve("SKILL.md").isFile
        if (!installed) {
            AppLog.w(TAG, "reinstallBundledSkill: $name was not re-seeded")
        }
        return installed
    }

    /**
     * 清理所有助手 enabledSkills 中已不存在于磁盘的技能名。
     *
     * 当用户在 App 外直接删除 /skills/ 目录下的技能时，不会走 [deleteSkill] 的清理逻辑，
     * 导致 enabledSkills 残留"幽灵"技能名，使扩展入口角标计数偏大。
     */
    suspend fun pruneOrphanedEnabledSkills(): List<SkillMetadata> = withContext(Dispatchers.IO) {
        val skills = listSkills()
        val existing = skills.mapTo(HashSet()) { it.name }
        settingsStore.update { settings ->
            var changed = false
            val newAssistants = settings.assistants.map { assistant ->
                val pruned = assistant.enabledSkills.filterTo(LinkedHashSet()) { it in existing }
                if (pruned.size != assistant.enabledSkills.size) {
                    changed = true
                    assistant.copy(enabledSkills = pruned)
                } else {
                    assistant
                }
            }
            if (changed) settings.copy(assistants = newAssistants) else settings
        }
        skills
    }

    fun getSkillDir(skillName: String): File? = resolveSkillDir(skillName)

    /**
     * Doctor support, read-only: the skill names currently bundled in
     * `assets/default-skills/`, so the Doctor can tell a "bundled" skill directory
     * (seeded from assets) apart from a user-added one without duplicating the seeding
     * logic in [seedDefaultSkillsIfNeeded].
     */
    fun bundledSkillNames(): Set<String> = runCatching {
        context.assets.list("default-skills").orEmpty().toSet()
    }.getOrDefault(emptySet())

    /**
     * Doctor support, read-only: hash [skillName]'s currently-bundled assets the same
     * way [seedDefaultSkillsIfNeeded] does, so the Doctor can compare it against the
     * on-disk `.core-bundled-hash` sentinel without re-deriving the hashing algorithm.
     */
    fun bundledSkillAssetHash(skillName: String): String = computeBundledSkillHash("default-skills", skillName)

    /**
     * Phase 19E — skills shipped in `assets/skill-archive/<name>/`. These are NOT seeded
     * on first launch; the user installs them on demand from the store (or restores them
     * from the skill detail page). Keeping them out of `default-skills` keeps the seeded
     * set small while the files still ride along in the APK.
     */
    fun archivedSkillNames(): Set<String> =
        runCatching {
            context.assets.list("skill-archive").orEmpty().toSet()
        }.getOrDefault(emptySet())

    /**
     * Install (or restore) an archived bundled skill: wipe any on-disk copy and re-copy
     * `assets/skill-archive/<name>/` into place. Returns false when the archive has no
     * such skill or the copy fails. Unlike [reinstallBundledSkill] this never touches
     * the delete-recorded set — archived skills are not part of the seed loop.
     */
    fun installArchivedSkill(name: String): Boolean {
        invalidateSkillListCache()
        if (name !in archivedSkillNames()) return false
        val targetDir = SkillPaths.resolveSkillDir(getSkillsDir(), name) ?: return false
        return try {
            if (existsNoFollow(targetDir) && !deleteRecursivelyNoFollow(targetDir)) {
                // Copying over the stale copy would mix old files into the new
                // version; report the failure and leave the old version in place.
                AppLog.w(TAG, "installArchivedSkill: could not remove old copy of $name")
                return false
            }
            copyAssetSkill("skill-archive", name, targetDir)
            true
        } catch (e: IOException) {
            // deleteRecursivelyNoFollow/copyAssetSkill 仅声明 IOException
            AppLog.w(TAG, "installArchivedSkill: failed to install $name", e)
            false
        }
    }

    fun saveSkillFile(skillName: String, relativePath: String, content: String): Boolean {
        invalidateSkillListCache()
        if (SkillPaths.isReservedFilePath(relativePath)) return false
        // The read path refuses files over the cap, so accepting a larger save
        // would strand the skill in a state that can neither open nor edit back.
        if (content.toByteArray(Charsets.UTF_8).size > MAX_SKILL_FILE_BYTES) {
            AppLog.w(TAG, "saveSkillFile: $skillName/$relativePath exceeds the $MAX_SKILL_FILE_BYTES-byte cap; save refused")
            return false
        }
        val skillDir = resolveUserSkillDir(skillName)?.takeIf { it.isDirectory && it.resolve("SKILL.md").isFile } ?: return false
        val target = SkillPaths.resolveSkillFile(skillDir, relativePath) ?: return false
        return try {
            target.parentFile?.mkdirs()
            // Write beside the target and rename over it, so an interrupted
            // save never leaves a truncated file behind.
            val tmp = File(target.parentFile, ".${target.name}.save.tmp-${java.util.UUID.randomUUID()}")
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return false
            }
            true
        } catch (e: IOException) {
            AppLog.w(TAG, "saveSkillFile: failed to save $skillName/$relativePath", e)
            false
        }
    }

    fun saveSkillFilesAtomically(skillName: String, files: Map<String, String>): Boolean {
        return saveSkillFileBytesAtomically(
            skillName = skillName,
            files = files.mapValues { it.value.toByteArray() },
        )
    }

    fun saveSkillFileBytesAtomically(skillName: String, files: Map<String, ByteArray>): Boolean {
        invalidateSkillListCache()
        // Reject an oversized SKILL.md before writing: the body read path
        // refuses it later anyway, so storing it would only create a skill
        // that lists but cannot be used.
        // Validate the whole package before anything is staged: a reserved app
        // marker, an oversized package, or SKILL.md metadata that does not match
        // the target name must refuse the save with the old directory untouched,
        // never replace it and only then discover the skill cannot be listed.
        skillPackageSaveProblem(skillName, files)?.let { problem ->
            AppLog.w(TAG, problem)
            return false
        }
        val skillsDir = getSkillsDir()
        val targetDir = resolveUserSkillDir(skillName) ?: SkillPaths.resolveSkillDir(skillsDir, skillName) ?: return false
        val stagingDir = createTempSkillDir(skillsDir, skillName, "staging") ?: return false
        var backupDir: File? = null

        try {
            for ((relativePath, content) in files) {
                val target = SkillPaths.resolveSkillFile(stagingDir, relativePath) ?: return false
                target.parentFile?.mkdirs()
                target.writeBytes(content)
            }

            if (!stagingDir.resolve("SKILL.md").exists()) return false

            // Mark in staging so a marker failure aborts before the swap,
            // instead of landing the package and then reporting failure.
            if (!markUserOverrideIfBundled(skillName, stagingDir)) return false

            if (existsNoFollow(targetDir)) {
                backupDir = createTempSkillDir(skillsDir, skillName, "backup") ?: return false
                if (!targetDir.renameTo(backupDir)) return false
            }

            if (!stagingDir.renameTo(targetDir)) {
                restoreSkillBackup(backupDir, targetDir)
                return false
            }

            backupDir?.let { deleteRecursivelyNoFollow(it) }
            return true
        } catch (e: IOException) {
            // try 块内全部为 java.io 文件操作（writeBytes/renameTo），仅声明 IOException
            AppLog.w(TAG, "saveSkillFilesAtomically: Failed to save $skillName", e)
            restoreSkillBackup(backupDir, targetDir)
            return false
        } finally {
            cleanupSkillSaveDirs(stagingDir, backupDir, targetDir)
        }
    }

    /**
     * Whole-package validation before anything is staged; returns the refusal
     * reason to log, or null when the package may be saved. A reserved app
     * marker, an oversized package, or SKILL.md metadata that does not match
     * the target name refuses the save with the old directory untouched.
     */
    private fun skillPackageSaveProblem(
        skillName: String,
        files: Map<String, ByteArray>,
    ): String? {
        if (files.size > MAX_SKILL_PACKAGE_FILES) {
            return "saveSkillFileBytesAtomically: $skillName has ${files.size} files, over the cap"
        }
        if (files.values.sumOf { it.size.toLong() } > MAX_SKILL_PACKAGE_BYTES) {
            return "saveSkillFileBytesAtomically: $skillName package exceeds the size cap"
        }
        files.keys.firstOrNull { SkillPaths.isReservedFilePath(it) }?.let { reserved ->
            return "saveSkillFileBytesAtomically: $skillName package contains reserved file $reserved"
        }
        val skillMd = files["SKILL.md"]
            ?: return "saveSkillFileBytesAtomically: $skillName package has no SKILL.md"
        val frontmatter = SkillFrontmatterParser.parse(skillMd.toString(Charsets.UTF_8))
        val declaredName = frontmatter["name"]?.trim().orEmpty()
        if (!declaredName.equals(skillName, ignoreCase = true) ||
            frontmatter["description"].isNullOrBlank()
        ) {
            return "saveSkillFileBytesAtomically: $skillName SKILL.md metadata invalid " +
                "(declared name '$declaredName')"
        }
        val skillMdBytes = skillMd.size.toLong()
        if (skillMdBytes > MAX_SKILL_FILE_BYTES) {
            return "saveSkillFileBytesAtomically: SKILL.md for $skillName is $skillMdBytes bytes, " +
                "over the $MAX_SKILL_FILE_BYTES-byte cap; save refused"
        }
        return null
    }

    /** 原子保存失败时把备份目录改回原位；目标已存在（含断链）时不覆盖。 */
    private fun restoreSkillBackup(backupDir: File?, targetDir: File) {
        if (backupDir == null) return
        if (!restoreSkillBackupDir(backupDir, targetDir)) {
            // Rollback did not land: the backup stays on disk (cleanup keeps it
            // while the target is missing), but the failure must be visible.
            AppLog.e(
                TAG,
                "restoreSkillBackup: rollback failed, backup kept at ${backupDir.absolutePath}",
            )
        }
    }

    /** 原子保存收尾：清 staging 残留；目标已落位时清备份，目标缺失时保留备份待恢复。 */
    private fun cleanupSkillSaveDirs(stagingDir: File, backupDir: File?, targetDir: File) {
        if (existsNoFollow(stagingDir)) {
            deleteRecursivelyNoFollow(stagingDir)
        }
        if (backupDir != null && existsNoFollow(backupDir) && existsNoFollow(targetDir)) {
            deleteRecursivelyNoFollow(backupDir)
        }
    }

    fun deleteSkillFile(skillName: String, relativePath: String): Boolean {
        invalidateSkillListCache()
        if (SkillPaths.isReservedFilePath(relativePath)) return false
        val skillDir = resolveUserSkillDir(skillName)?.takeIf { it.isDirectory && it.resolve("SKILL.md").isFile } ?: return false
        // 删除按末级字面分量定位：末级是软链时只删链接本身，不删目标文件。
        val target = SkillPaths.resolveSkillFileForDelete(skillDir, relativePath) ?: return false
        return target.delete()
    }

    /**
     * After an explicit full-skill save (install / import / hand-authoring over an
     * existing name), mark the directory as user-owned when the name collides with
     * a bundled skill. Without this marker the next [seedDefaultSkillsIfNeeded]
     * would treat the directory as ours and re-seed it from assets — which is how
     * overwrite-installs of bundled skills (e.g. a localized `agent-core`) used to
     * silently revert to the bundled English version on the next app launch.
     */
    internal fun markUserOverrideIfBundled(skillName: String, targetDir: File): Boolean {
        if (skillName !in bundledSkillNames()) return true
        return runCatching {
            targetDir.resolve(USER_OVERRIDE_SENTINEL).writeText(System.currentTimeMillis().toString())
        }.onFailure {
            AppLog.w(TAG, "saveSkillFileBytesAtomically: cannot mark $skillName as user-overridden", it)
        }.isSuccess
    }

    /**
     * Copy any default skills bundled in `assets/default-skills/<name>/` into the user's
     * filesDir on first launch, but only if they have not already been installed before.
     * "Before" is tracked with a sentinel marker file inside each seeded skill so subsequent
     * launches skip the copy without checking individual file mtimes — and so the user can
     * delete a default skill and we will not silently re-install it.
     */
    @Synchronized
    fun seedDefaultSkillsIfNeeded() {
        invalidateSkillListCache()
        val assetRoot = "default-skills"
        val assetMgr = context.assets
        // 用户显式删除过的内置技能不再种回（删除记录存放在技能目录之外，不随目录被删）
        val deletedBundledSkills = runCatching {
            settingsStore.settingsFlow.value.deletedBundledSkills
        }.getOrDefault(emptySet())
        val skillNames = try {
            assetMgr.list(assetRoot).orEmpty()
        } catch (e: IOException) {
            // AssetManager.list 仅声明 IOException
            AppLog.w(TAG, "seedDefaultSkillsIfNeeded: cannot list assets", e)
            return
        }
        for (skillName in skillNames) {
            if (skillName in deletedBundledSkills) continue
            val targetDir = SkillPaths.resolveSkillDir(getSkillsDir(), skillName) ?: continue

            // Read the bundled SKILL.md once to decide what to do.
            val bundledSkillMd = runCatching {
                assetMgr.open("$assetRoot/$skillName/SKILL.md").bufferedReader().use { it.readText() }
            }.getOrNull()
            val isCoreSkill = bundledSkillMd?.let { content ->
                SkillFrontmatterParser.parse(content)["auto_load"]?.equals("true", ignoreCase = true) == true
            } == true

            val sentinel = targetDir.resolve(".seeded")
            val coreVersionFile = targetDir.resolve(".core-bundled-hash")
            val userOverridden = targetDir.resolve(USER_OVERRIDE_SENTINEL).exists()
            // Core skills (auto_load=true) are unconditionally ours to re-seed when the
            // bundled content changes — except when the user explicitly replaced the
            // skill (userOverridden). Non-core skills are ours only while our `.seeded`
            // sentinel survives: a directory without it was created by the user
            // (manual install, overwrite-install, or a leftover from an older build)
            // and must never be touched.
            val ownedByUs = if (isCoreSkill) true else sentinel.exists()
            val bundledHash = if (isCoreSkill) computeBundledSkillHash(assetRoot, skillName) else ""
            val storedHash = if (isCoreSkill && coreVersionFile.exists()) coreVersionFile.readText().trim() else ""

            val seedAction = decideSeedAction(
                ownedByUs = ownedByUs,
                targetDirExists = targetDir.exists(),
                targetDirNonEmpty = targetDir.listFiles()?.isNotEmpty() == true,
                bundledHash = bundledHash,
                storedHash = storedHash,
                userOverridden = userOverridden,
            )
            if (!applyDefaultSkillSeedAction(
                    seedAction, assetRoot, skillName, targetDir, sentinel, coreVersionFile,
                    bundledHash, isCoreSkill, userOverridden,
                )
            ) continue
        }
    }

    /**
     * Compute a stable hash over every file in the bundled skill (recursively, in sorted
     * order so the result is deterministic across runs). Used as the "version" of the
     * bundled core skill so we know when to re-seed the user's local copy.
     *
     * Asset-read failures are mixed into the digest as a stable marker rather than
     * silently skipped so a transient read failure can't change the hash on a later
     * successful read (which would trigger a spurious re-seed and clobber user edits).
     */
    private fun computeBundledSkillHash(assetRoot: String, skillName: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val readFailMarker = "<<read-failed>>".toByteArray()
        fun walk(path: String) {
            val children = context.assets.list(path).orEmpty().toList().sorted()
            for (child in children) {
                val childPath = "$path/$child"
                if (isAssetDirectory(childPath)) {
                    walk(childPath)
                } else {
                    md.update(child.toByteArray())  // include name so renames bump the hash
                    val ok = runCatching {
                        context.assets.open(childPath).use { input ->
                            val buf = ByteArray(8 * 1024)
                            while (true) {
                                val n = input.read(buf); if (n <= 0) break
                                md.update(buf, 0, n)
                            }
                        }
                    }.isSuccess
                    if (!ok) {
                        AppLog.w(TAG, "computeBundledSkillHash: read failed for $childPath; marker mixed into digest")
                        md.update(readFailMarker)
                    }
                }
            }
        }
        walk("$assetRoot/$skillName")
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun copyAssetSkill(assetRoot: String, skillName: String, targetDir: File) {
        val assetMgr = context.assets
        targetDir.mkdirs()
        val children = assetMgr.list("$assetRoot/$skillName").orEmpty()
        for (child in children) {
            val source = "$assetRoot/$skillName/$child"
            if (isAssetDirectory(source)) {
                // Recurse into directories — including the genuinely-empty case where
                // listing returns []. The recursive call mkdirs the empty target
                // and exits cleanly without copying anything.
                copyAssetSkill("$assetRoot/$skillName", child, targetDir.resolve(child))
                continue
            }
            val outFile = targetDir.resolve(child)
            assetMgr.open(source).use { input ->
                outFile.outputStream().use { out -> input.copyTo(out) }
            }
        }
    }

    /**
     * Reliably distinguish an asset directory from an asset file. `AssetManager.list`
     * returns an empty array for both files and empty directories, which the previous
     * heuristic confused — any bundled skill shipping an empty placeholder subdir would
     * crash the seed when we later tried to `assetMgr.open` it as a file.
     *
     * The trick: try to open it as a file. Files succeed; directories throw. This is
     * the same approach AOSP's sample code recommends.
     */
    private fun isAssetDirectory(path: String): Boolean {
        return runCatching { context.assets.open(path).close() }.isFailure
    }

    fun resolveSkillFile(skillName: String, relativePath: String): File? {
        val skillDir = resolveSkillDir(skillName) ?: return null
        return SkillPaths.resolveSkillFile(skillDir, relativePath)
    }

    internal fun resolveUserSkillDir(skillName: String): File? = SkillPaths.resolveSkillDir(getSkillsDir(), skillName)

    internal fun resolveSkillDir(skillName: String): File? {
        val userDir = resolveUserSkillDir(skillName)
        if (userDir != null && userDir.resolve("SKILL.md").isFile) return userDir
        return findBuiltinSkillDir(skillName)
    }

    private fun builtinCacheDir(): File = context.cacheDir.resolve("builtin-skills")

    private fun loadBuiltinSkills(localeTag: String): List<SkillMetadata> {
        val root = "builtin-skills"
        val targetRoot = builtinCacheDir()
        val names = runCatching { context.assets.list(root).orEmpty() }.getOrDefault(emptyArray())
        for (name in names) {
            val target = SkillPaths.resolveSkillDir(targetRoot, name) ?: continue
            val bundledHash = computeBundledSkillHash(root, name)
            val marker = target.resolve(".asset-hash")
            if (marker.isFile && runCatching { marker.readText() }.getOrNull() == bundledHash && target.resolve("SKILL.md").isFile) continue
            runCatching {
                if (existsNoFollow(target)) deleteRecursivelyNoFollow(target)
                copyAssetSkill(root, name, target)
                target.resolve(".asset-hash").writeText(bundledHash)
            }.onFailure { AppLog.w(TAG, "loadBuiltinSkills: failed to cache $name", it) }
        }
        return targetRoot.listFiles().orEmpty().filter { it.isDirectory && it.name in names }.mapNotNull { dir ->
            val file = dir.resolve("SKILL.md")
            if (!file.isFile) return@mapNotNull null
            val localized = SkillPaths.resolveLocalizedSkillFile(dir, "SKILL.md", localeTag) ?: file
            parseSkillFile(localized, dir, SkillSource.BUILTIN) ?: parseSkillFile(file, dir, SkillSource.BUILTIN)
        }
    }

    private fun findBuiltinSkillDir(skillName: String): File? = loadBuiltinSkills(this.currentSkillLocaleTag())
        .firstOrNull { it.name.normalizedSkillKey() == skillName.normalizedSkillKey() }?.skillDir

    fun isBuiltinSkillName(skillName: String): Boolean =
        listSkills().any { it.name.normalizedSkillKey() == skillName.normalizedSkillKey() && it.source == SkillSource.BUILTIN }

    private fun createTempSkillDir(skillsRoot: File, skillName: String, suffix: String): File? {
        // 随机名而不是递增序号：可预测的固定名会被并发保存撞上，
        // 也能被预置同名软链占位。existsNoFollow 让断链也算占位。
        repeat(100) {
            val candidate = skillsRoot.resolve(
                ".$skillName.$suffix.${java.util.UUID.randomUUID()}.tmp",
            )
            if (!existsNoFollow(candidate) && candidate.mkdirs()) {
                return candidate
            }
        }
        return null
    }

    private fun parseSkillFile(skillFile: File, skillDir: File, source: SkillSource = SkillSource.USER): SkillMetadata? {
        return runCatching {
            // Metadata only needs the frontmatter at the head of the file.
            // Read a bounded prefix so listing skills never loads a whole
            // oversized SKILL.md; the body path enforces the same cap and
            // reports the refusal when the skill is actually used.
            val content = readSkillFilePrefix(skillFile, MAX_SKILL_FILE_BYTES)
            val frontmatter = SkillFrontmatterParser.parse(content)
            val name = frontmatter["name"]?.takeIf { it.isNotBlank() } ?: return null
            val description = frontmatter["description"]?.takeIf { it.isNotBlank() } ?: return null
            SkillMetadata(
                name = name,
                description = description,
                compatibility = frontmatter["compatibility"],
                autoLoad = frontmatter["auto_load"]?.equals("true", ignoreCase = true) == true,
                autoLoadPath = frontmatter["auto_load_path"]?.takeIf { it.isNotBlank() },
                skillDir = skillDir,
                source = source,
            )
        }.getOrElse {
            AppLog.w(TAG, "parseSkillFile: Failed to parse ${skillFile.absolutePath}", it)
            null
        }
    }
}

private fun SkillManager.applyDefaultSkillSeedAction(
    action: SeedDecision,
    assetRoot: String,
    skillName: String,
    targetDir: File,
    sentinel: File,
    coreVersionFile: File,
    bundledHash: String,
    isCoreSkill: Boolean,
    userOverridden: Boolean,
): Boolean {
    if (action == SeedDecision.SKIP) {
        backfillOrRepairEnglishSidecar(
            assetRoot, skillName, targetDir, sentinel, isCoreSkill, userOverridden,
        )
        return false
    }
    return seedDefaultSkillFromAssets(
        assetRoot, skillName, targetDir, sentinel, coreVersionFile, bundledHash, isCoreSkill,
    )
}

private fun SkillManager.seedDefaultSkillFromAssets(
    assetRoot: String,
    skillName: String,
    targetDir: File,
    sentinel: File,
    coreVersionFile: File,
    bundledHash: String,
    isCoreSkill: Boolean,
): Boolean {
    if (existsNoFollow(targetDir) && !deleteRecursivelyNoFollow(targetDir)) {
        // Copying over the stale copy would mix old files into the new version;
        // keep the installed version and retry next launch.
        AppLog.w("SkillManager", "seedDefaultSkillsIfNeeded: could not remove old copy of $skillName")
        return false
    }
    return try {
        copyAssetSkill(assetRoot, skillName, targetDir)
        sentinel.writeText(System.currentTimeMillis().toString())
        if (isCoreSkill) coreVersionFile.writeText(bundledHash)
        AppLog.i(
            "SkillManager",
            "seedDefaultSkillsIfNeeded: ${if (isCoreSkill) "re-seeded core skill" else "seeded"} $skillName",
        )
        true
    } catch (e: IOException) {
        // deleteRecursivelyNoFollow/copyAssetSkill(assets 拷贝)/writeText 仅声明 IOException
        AppLog.w("SkillManager", "seedDefaultSkillsIfNeeded: failed to seed $skillName", e)
        true
    }
}

/** App language may differ from the device default when per-app language is selected. */
internal fun SkillManager.currentSkillLocaleTag(): String =
    context.resources.configuration.locales[0]?.toLanguageTag()
        ?.takeIf { it.isNotBlank() }
        ?: SkillLocale.currentLocaleTag()

/** Exact hashes of the two shipped English sidecars before their YAML descriptions were quoted. */
private val LEGACY_BROKEN_ENGLISH_SIDECAR_HASHES = mapOf(
    "autonomous-agent" to "91a3efbc9dd1a3731463e640661bed6e10b432804a486ae794825d2fce7091a4",
    "morning-briefing" to "10827c490a17b85730403f0ca4ebfff68c3dbedb7d0179fe1838db726b5b1c90",
)

/** Backfill a missing translation or repair only a byte-identical legacy bundled sidecar. */
private fun SkillManager.backfillOrRepairEnglishSidecar(
    assetRoot: String,
    skillName: String,
    targetDir: File,
    sentinel: File,
    isCoreSkill: Boolean,
    userOverridden: Boolean,
) {
    val target = targetDir.resolve("SKILL.en.md")
    val isSeeded = Files.isRegularFile(sentinel.toPath(), LinkOption.NOFOLLOW_LINKS)
    val targetExists = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
    val legacyHash = LEGACY_BROKEN_ENGLISH_SIDECAR_HASHES[skillName]
    val repairLegacy = legacyHash != null && shouldRepairEnglishSkillSidecar(
        isSeeded = isSeeded,
        userOverridden = userOverridden,
        targetExists = targetExists,
        currentHash = sha256SmallRegularFile(target),
        legacyHash = legacyHash,
    )
    val backfillMissing = shouldBackfillEnglishSkillSidecar(
        isSeeded = isSeeded,
        userOverridden = userOverridden,
        targetExists = targetExists,
    )
    if (isCoreSkill) return
    if (!backfillMissing && !repairLegacy) return
    if (!Files.isDirectory(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    val assetPath = "$assetRoot/$skillName/SKILL.en.md"
    val temporary = targetDir.resolve(".SKILL.en.md.migrate-${java.util.UUID.randomUUID()}")
    try {
        context.assets.open(assetPath).use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        if (repairLegacy && sha256SmallRegularFile(target) == legacyHash) {
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            AppLog.i("SkillManager", "repaired legacy English skill metadata for $skillName")
        } else if (backfillMissing && !Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            temporary.renameTo(target)
        ) {
            AppLog.i("SkillManager", "backfilled missing English skill metadata for $skillName")
        }
    } catch (e: IOException) {
        AppLog.w("SkillManager", "backfillOrRepairEnglishSidecar: failed for $skillName", e)
    } finally {
        if (Files.exists(temporary.toPath(), LinkOption.NOFOLLOW_LINKS)) temporary.delete()
    }
}

private fun sha256SmallRegularFile(file: File): String? = runCatching {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 16 * 1024) {
            return@runCatching null
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(4096)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

internal enum class SeedDecision { SKIP, SEED }

/** Backfill missing sidecars; legacy repairs are separately restricted to known exact hashes. */
internal fun shouldBackfillEnglishSkillSidecar(
    isSeeded: Boolean,
    userOverridden: Boolean,
    targetExists: Boolean,
): Boolean = isSeeded && !userOverridden && !targetExists

internal fun shouldRepairEnglishSkillSidecar(
    isSeeded: Boolean,
    userOverridden: Boolean,
    targetExists: Boolean,
    currentHash: String?,
    legacyHash: String,
): Boolean = isSeeded && !userOverridden && targetExists && currentHash == legacyHash

/**
 * Pure decision for whether a bundled skill directory should be (re)written from assets.
 * Shared by both the core (`auto_load: true`) and non-core seeding branches of
 * [SkillManager.seedDefaultSkillsIfNeeded] so they cannot drift apart, and extracted out of
 * [SkillManager] itself so it is testable without a [android.content.Context] /
 * `AssetManager`.
 *
 * @param ownedByUs whether this directory is ours to overwrite: always `true` for core
 * skills (they are unconditionally ours to manage), or `sentinel.exists()` for non-core
 * skills (a directory that exists with no `.seeded` sentinel was never created by us and is
 * user-owned).
 * @param targetDirNonEmpty ignored when [ownedByUs] is `true`.
 * @param userOverridden the user explicitly replaced this skill (overwrite-install over a
 * bundled name — [SkillManager] marks `.user-overridden`). Always wins: never re-seed a
 * directory the user took ownership of. Only meaningful for core skills; non-core skills
 * never re-seed an existing user directory anyway.
 */
internal fun decideSeedAction(
    ownedByUs: Boolean,
    targetDirExists: Boolean,
    targetDirNonEmpty: Boolean,
    bundledHash: String,
    storedHash: String,
    userOverridden: Boolean = false,
): SeedDecision {
    if (userOverridden) {
        // Explicit user install beats the bundled version, even across APK upgrades.
        return SeedDecision.SKIP
    }
    if (!ownedByUs) {
        // Never touch a directory we did not create ourselves.
        return if (targetDirExists && targetDirNonEmpty) SeedDecision.SKIP else SeedDecision.SEED
    }
    return if (bundledHash == storedHash) SeedDecision.SKIP else SeedDecision.SEED
}

/**
 * 删除内置技能后应记录的名称集合。只有内置技能名会被记录：
 * 用户自建技能不参与种入流程，记录下来没有意义。
 */
internal fun deletedBundledSkillsAfterDelete(
    current: Set<String>,
    deletedName: String,
    isBundled: Boolean,
): Set<String> = if (isBundled) current + deletedName else current

/**
 * @property autoLoad If true, the skill's body (or [autoLoadPath] file if set) is injected
 * directly into the system prompt every turn instead of being lazy-loaded via the `use_skill`
 * tool. Use this for "core persona" skills like agent-core where the model needs the content
 * unconditionally — see SkillsTools.kt for where the injection happens. Frontmatter:
 * `auto_load: true`.
 * @property autoLoadPath Relative path inside the skill directory of the file to auto-load
 * (e.g. "SOUL.md"). Defaults to SKILL.md if not set. Frontmatter: `auto_load_path: SOUL.md`.
 */
enum class SkillSource { USER, USER_OVERRIDE, BUILTIN }

internal fun String.normalizedSkillKey(): String = trim().lowercase(java.util.Locale.ROOT)

data class SkillMetadata(
    val name: String,
    val description: String,
    val compatibility: String? = null,
    // NOTE: the `allowed-tools:` frontmatter key is intentionally NOT parsed. It was
    // never enforced anywhere (the tool set offered to the model is built from the
    // assistant's enabled tools/skills in ChatService, with no per-skill filtering),
    // so surfacing it as a field implied a sandbox boundary that did not exist. There
    // is no clean seam to enforce it: skills are loaded lazily mid-turn via use_skill,
    // while the tool list is fixed for the whole turn. Dropped rather than faked.
    val autoLoad: Boolean = false,
    val autoLoadPath: String? = null,
    val skillDir: File,
    val source: SkillSource = SkillSource.USER,
) {
    val skillFile: File get() = skillDir.resolve("SKILL.md")
}

/**
 * Phase 16 audit fix — read-only view of a skill's SKILL.md, returned by
 * [SkillManager.getContent] and surfaced to the LLM via the `skill_get_content` tool.
 *
 * @property contentMd the markdown body with the YAML frontmatter stripped.
 * @property argsSchema optional structured arg description from the `args_schema:`
 * frontmatter key; null when the skill doesn't declare one.
 */
/** Outcome of reading one skill's SKILL.md, with failure reasons kept distinct. */
sealed class SkillContentResult {
    data class Ok(val content: SkillContent) : SkillContentResult()
    data object NotFound : SkillContentResult()
    data class TooLarge(val lengthBytes: Long) : SkillContentResult()
    data class InvalidMetadata(val detail: String) : SkillContentResult()
    data object PathRejected : SkillContentResult()
}

data class SkillContent(
    val name: String,
    val description: String,
    val format: String? = null,
    val sourceLabel: String? = null,
    val contentMd: String,
    val argsSchema: kotlinx.serialization.json.JsonObject? = null,
)


/**
 * Read [file] as UTF-8 text, refusing to load more than [limitBytes] into
 * memory. Returns null when the file is larger than the limit; the check is
 * on bytes actually read, so a file growing during the read is still capped.
 */
internal fun readBoundedSkillText(file: File, limitBytes: Long): String? {
    val bytes = file.inputStream().use { stream ->
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > limitBytes) return null
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }
    return String(bytes, Charsets.UTF_8)
}

/**
 * Move a skill backup directory back to its target after a failed atomic
 * save. Returns false without touching anything when the backup is missing
 * or the target already exists (including a dangling link), and false when
 * the rename itself fails so the caller can surface it.
 */
internal fun restoreSkillBackupDir(backupDir: File, targetDir: File): Boolean {
    if (!Files.exists(backupDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
    if (Files.exists(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
    return backupDir.renameTo(targetDir)
}

/**
 * Read at most the first [limitBytes] of [file] as UTF-8 text. Used for
 * frontmatter parsing, which only looks at the head of the file; a multi-byte
 * character cut at the boundary decodes as a replacement character after the
 * frontmatter, which the parser never reaches.
 */
internal fun readSkillFilePrefix(file: File, limitBytes: Long): String {
    val bytes = file.inputStream().use { stream ->
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var remaining = limitBytes
        while (remaining > 0) {
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        out.toByteArray()
    }
    return String(bytes, Charsets.UTF_8)
}

/**
 * Single-entry cache for the skill metadata list, keyed by a caller-computed
 * change fingerprint. The loader runs under the lock so concurrent callers
 * share one scan instead of stampeding the disk.
 */
internal class SkillListCache {
    private var fingerprint: String? = null
    private var skills: List<SkillMetadata>? = null

    @Synchronized
    fun get(fingerprint: String, loader: () -> List<SkillMetadata>): List<SkillMetadata> {
        val hit = skills
        if (hit != null && this.fingerprint == fingerprint) return hit
        val loaded = loader()
        this.fingerprint = fingerprint
        skills = loaded
        return loaded
    }

    @Synchronized
    fun invalidate() {
        fingerprint = null
        skills = null
    }
}
