package me.rerere.workspace

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import me.rerere.common.log.AppLogger
import java.nio.file.PathMatcher
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.name

/** [WorkspaceFileSystem.listDetailed] 的返回: 条目 + 是否因上限截断 + 截断前总数。 */
data class WorkspaceListResult(
    val entries: List<WorkspaceFileEntry>,
    val truncated: Boolean,
    val totalCount: Int,
)

/** [WorkspaceFileSystem.grepDetailed] 的返回: 匹配 + 是否因上限截断 + 跳过的大文件数。 */
data class WorkspaceSearchResult(
    val matches: List<WorkspaceSearchMatch>,
    val truncated: Boolean,
    val skippedLargeFiles: Int,
)

/** [WorkspaceFileSystem.globDetailed] 的返回: 条目 + 空结果时给调用方的提示, 有匹配时为空。 */
data class WorkspaceGlobResult(
    val entries: List<WorkspaceFileEntry>,
    val hint: String?,
)

class WorkspaceFileSystem(
    private val config: WorkspaceConfig = WorkspaceConfig(),
) {
    private companion object {
        const val TAG = "WorkspaceFileSystem"
        /** Imports from all WorkspaceFileSystem instances share one conflict-selection lock. */
        val IMPORT_LOCK = Any()
    }

    fun list(
        root: File,
        path: String = "",
        limit: Int = config.maxListEntries,
    ): List<WorkspaceFileEntry> = listDetailed(root, path, limit).entries

    /**
     * 与 [list] 相同, 但额外返回是否因 [limit] 截断以及截断前的总数,
     * 调用方据此判断目录是否还有未列出的条目。
     */
    fun listDetailed(
        root: File,
        path: String = "",
        limit: Int = config.maxListEntries,
    ): WorkspaceListResult {
        val dir = resolvePath(root, path)
        val attributes = attributesIfExists(dir)
        require(attributes != null) { "Path does not exist: $path" }
        require(attributes.isDirectory) { "Path is not a directory: $path" }
        val all =
            listDirectoryOrThrow(dir)
                .filter { !it.name.startsWith(".l2s.") }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
        return WorkspaceListResult(
            entries = all.take(limit).map { it.toEntry(root) },
            truncated = all.size > limit,
            totalCount = all.size,
        )
    }

    fun readText(
        root: File,
        path: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): String {
        val file = resolvePath(root, path)
        val attributes = attributesIfExists(file)
        require(attributes != null) { "File does not exist: $path" }
        require(attributes.isRegularFile) { "Path is not a file: $path" }
        // 有界读取：不先信 length()，读到上限+1 字节即报错，避免 TOCTOU 下文件变大撑满内存
        val out = java.io.ByteArrayOutputStream()
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            var read = input.read(buffer)
            while (read >= 0) {
                total += read
                require(total <= config.maxReadBytes) {
                    "File is too large to read: more than ${config.maxReadBytes} bytes. " +
                        "Read it in parts (start_line/end_line), or narrow it down with grep, " +
                        "or use shell head/tail to inspect a slice."
                }
                out.write(buffer, 0, read)
                read = input.read(buffer)
            }
        }
        return out.toString(charset.name())
    }

    fun writeText(
        root: File,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry {
        val bytes = text.toByteArray(charset)
        require(bytes.size <= config.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes (limit ${config.maxWriteBytes} bytes). " +
                "Split it into smaller writes, or write it via shell in chunks."
        }
        val file = resolvePath(root, path)
        val existing = attributesIfExists(file)
        require(existing == null || overwrite) { "File already exists: $path" }
        require(existing == null || existing.isRegularFile) { "Path is not a file: $path" }
        val parent = file.parentFile ?: root
        parent.mkdirs()
        check(parent.isDirectory) { "Cannot create parent directory for: $path" }
        val temp = File.createTempFile(".${file.name}.tmp-", "", parent)
        try {
            temp.outputStream().use { out ->
                out.write(bytes)
                out.flush()
            }
            replaceFilePreservingTarget(temp, file)
        } finally {
            runCatching { temp.delete() }
        }
        return file.toEntry(root)
    }

    fun importBytes(
        root: File,
        path: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry = synchronized(IMPORT_LOCK) {
        val file = resolvePath(root, path)
        val parent = file.parentFile ?: root
        parent.mkdirs()
        check(parent.isDirectory) { "Cannot create parent directory for: $path" }
        val target = if (attributesIfExists(file) == null) file else resolveConflict(file)
        val temp = File.createTempFile(".${target.name}.import-tmp-", "", parent)
        try {
            copyToTargetWithLimit(inputStream, temp, config.maxImportBytes)
            replaceFilePreservingTarget(temp, target)
        } finally {
            runCatching { temp.delete() }
        }
        target.toEntry(root)
    }

    private fun copyToTargetWithLimit(input: InputStream, target: File, maxBytes: Long) {
        input.use { src ->
            target.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                var read = src.read(buffer)
                while (read >= 0) {
                    total += read
                    require(total <= maxBytes) {
                        "File is too large to import: more than $maxBytes bytes"
                    }
                    out.write(buffer, 0, read)
                    read = src.read(buffer)
                }
            }
        }
    }

    private fun resolveConflict(file: File): File {
        // 点文件（如 .gitignore）的 stem 为空时不能用 "$stem ($n)$ext"，
        // 否则会产出首字符是空格的名字；此时把整个文件名当 stem 用。
        val stem = file.nameWithoutExtension.ifBlank { file.name }
        val ext = if (stem == file.name) "" else file.extension.let { if (it.isNotEmpty()) ".$it" else "" }
        var n = 1
        var candidate: File
        do {
            candidate = File(file.parentFile, "$stem ($n)$ext")
            n++
        } while (attributesIfExists(candidate) != null)
        return candidate
    }

    fun delete(
        root: File,
        path: String,
        recursive: Boolean = false,
    ): Boolean {
        require(path.isNotBlank() && path != ".") { "Refusing to delete workspace root" }
        // 删除目标按末级字面分量定位（见 resolveDeleteTarget）：末级是软链时
        // 只删链接本身，不跟随到目标；存在性与目录判定同样不跟随链接，
        // 断链可删，指向目录的链接不要求 recursive。
        val file = resolveDeleteTarget(root, path)
        if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        return if (Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            require(recursive) { "Directory delete requires recursive = true" }
            deleteRecursivelyNoFollow(file)
        } else {
            file.delete()
        }
    }

    fun move(
        root: File,
        source: String,
        target: String,
        overwrite: Boolean = false,
    ): WorkspaceFileEntry {
        require(source.isNotBlank() && source != ".") { "Refusing to move workspace root" }
        // 源与目标都按末级字面分量定位（见 resolveLeafTarget）：末级是软链时
        // 移动/替换的是链接本身，不跟随到目标内容；断链也可移动。
        val sourceFile = resolveLeafTarget(root, source, action = "move")
        val targetFile = resolveLeafTarget(root, target, action = "move")
        require(Files.exists(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Source does not exist: $source"
        }
        requireSameOperation(sourceFile, targetFile, source, target, "move")
        if (Files.exists(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            require(overwrite) { "Target already exists: $target" }
            // 先把原目标改名到同目录备份，改名成功后再删备份：改名失败时原目标仍可恢复，不丢数据
            val backupFile = File(targetFile.parentFile, ".${targetFile.name}.bak-${java.util.UUID.randomUUID()}")
            require(targetFile.renameTo(backupFile)) { "Failed to replace target: $target" }
            try {
                targetFile.parentFile?.mkdirs()
                require(sourceFile.renameTo(targetFile)) {
                    "Failed to move $source to $target"
                }
            } catch (e: IllegalArgumentException) {
                // 备份恢复失败会丢数据：单独记一条 e（renameTo 返回 false 不抛异常，
                // 必须看返回值，不能只靠 runCatching）。
                val restored = runCatching { backupFile.renameTo(targetFile) }.getOrDefault(false)
                if (!restored) {
                    AppLogger.e(TAG, "move rollback failed: could not restore $target from backup")
                }
                AppLogger.e(TAG, "move failed: $source -> $target", e)
                throw e
            }
            runCatching { deleteRecursivelyNoFollow(backupFile) }
            return targetFile.toEntry(root)
        }
        targetFile.parentFile?.mkdirs()
        if (!sourceFile.renameTo(targetFile)) {
            // renameTo 在跨设备（不同挂载点）时失败，原因不写进返回值；
            // 回落到复制+删除，并把失败原因带进报错里。
            val reason =
                when {
                    !Files.exists(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS) ->
                        "source no longer exists"
                    Files.exists(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS) ->
                        "target already exists"
                    targetFile.parentFile?.canWrite() == false -> "target directory is not writable"
                    else -> "rename failed (for example, source and target are on different filesystems)"
                }
            val budget = longArrayOf(0L)
            try {
                if (Files.isSymbolicLink(sourceFile.toPath())) {
                    // 跨文件系统移动软链：按原链接目标重建链接，不复制目标内容
                    targetFile.parentFile?.mkdirs()
                    Files.createSymbolicLink(
                        targetFile.toPath(),
                        Files.readSymbolicLink(sourceFile.toPath()),
                    )
                } else {
                    copyInto(sourceFile, targetFile, budget, mutableSetOf())
                }
            } catch (error: Exception) {
                runCatching { deleteRecursivelyNoFollow(targetFile) }
                AppLogger.e(TAG, "move failed: $source -> $target ($reason); copy fallback also failed", error)
                throw IllegalStateException(
                    "Failed to move $source to $target: $reason; copy fallback also failed: ${error.message}",
                    error,
                )
            }
            if (!deleteRecursivelyNoFollow(sourceFile)) {
                // 已复制到位但源删不掉：目标与源同时存在（重复文件），记一条 e。
                AppLogger.e(TAG, "move partial: $source copied to $target but source could not be deleted ($reason)")
                throw IllegalStateException(
                    "Moved $source to $target by copying, but failed to delete the source: $reason",
                )
            }
        }
        return targetFile.toEntry(root)
    }

    /**
     * 复制一个条目到 [target]（文件或整棵目录树）。
     *
     * 与 [move] 的区别：源保留；目录递归；累计字节受 [WorkspaceConfig.maxCopyBytes] 约束
     * （口径同 [importBytes] 的限流写法，但上限按「整单」而非「单文件」计，
     * 故用一个跨文件累计的计数器）。
     */
    fun copy(
        root: File,
        source: String,
        target: String,
        overwrite: Boolean = false,
    ): WorkspaceFileEntry {
        require(source.isNotBlank() && source != ".") { "Refusing to copy workspace root" }
        // 源与目标都按末级字面分量定位：源是软链时由 copyInto 明确拒绝
        // （与嵌套软链同一口径），不静默复制链接目标内容；目标是软链时
        // 替换的是链接本身。
        val sourceFile = resolveLeafTarget(root, source, action = "copy")
        val targetFile = resolveLeafTarget(root, target, action = "copy")
        require(Files.exists(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "Source does not exist: $source"
        }
        requireSameOperation(sourceFile, targetFile, source, target, "copy")
        var backupFile: File? = null
        if (Files.exists(targetFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            require(overwrite) { "Target already exists: $target" }
            // 先把原目标改名到同目录备份，复制成功后再删备份：复制失败时原目标仍可恢复，不丢数据
            backupFile = File(targetFile.parentFile, ".${targetFile.name}.bak-${java.util.UUID.randomUUID()}")
            require(targetFile.renameTo(backupFile)) { "Failed to replace target: $target" }
        }
        targetFile.parentFile?.mkdirs()
        val budget = longArrayOf(0L)
        val visitedDirs = mutableSetOf<java.nio.file.Path>()
        runCatching { copyInto(sourceFile, targetFile, budget, visitedDirs) }
            .onFailure { error ->
                runCatching { deleteRecursivelyNoFollow(targetFile) }
                val backup = backupFile
                if (backup != null) {
                    val restored = runCatching { backup.renameTo(targetFile) }.getOrDefault(false)
                    if (!restored) {
                        AppLogger.e(
                            TAG,
                            "copy rollback failed: original kept at ${backup.absolutePath}",
                        )
                        throw IllegalStateException(
                            "Copy failed and the original could not be restored; " +
                                "it is kept at ${backup.absolutePath}",
                            error,
                        )
                    }
                }
                throw error
            }
            .onSuccess {
                backupFile?.let { backup ->
                    runCatching { deleteRecursivelyNoFollow(backup) }
                }
            }
        return targetFile.toEntry(root)
    }

    private fun copyInto(
        source: File,
        target: File,
        copiedBytes: LongArray,
        visitedDirs: MutableSet<java.nio.file.Path>,
    ) {
        // 软链不跟随：链接本身不复制，树外目标与循环链接都进不来
        require(!Files.isSymbolicLink(source.toPath())) {
            "Refusing to copy symbolic link: ${source.name}"
        }
        if (source.isDirectory) {
            val canonicalDir = source.canonicalFile.toPath()
            require(visitedDirs.add(canonicalDir)) {
                "Refusing to copy directory cycle: ${source.name}"
            }
            require(target.mkdirs() || target.isDirectory) { "Failed to create directory: ${target.name}" }
            source.listFiles()
                .orEmpty()
                .sortedBy { it.name.lowercase() }
                .forEach { copyInto(it, File(target, it.name), copiedBytes, visitedDirs) }
            // 子项写完后再同步目录自身的权限与 mtime（建子项会改目录 mtime）
            syncModeAndTime(source, target)
            return
        }
        require(source.isFile) { "Unsupported entry type: ${source.name}" }
        source.inputStream().use { src ->
            target.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var read = src.read(buffer)
                while (read >= 0) {
                    copiedBytes[0] = copiedBytes[0] + read
                    require(copiedBytes[0] <= config.maxCopyBytes) {
                        "Copy is too large: more than ${config.maxCopyBytes} bytes in total " +
                            "(limit ${config.maxCopyBytes} bytes). Copy in smaller batches or exclude large files."
                    }
                    out.write(buffer, 0, read)
                    read = src.read(buffer)
                }
            }
        }
        syncModeAndTime(source, target)
    }

    /** 复制后同步权限与 mtime，否则拷过去的脚本会丢可执行位、时间戳也会变。 */
    private fun syncModeAndTime(source: File, target: File) {
        target.setReadable(source.canRead(), false)
        target.setWritable(source.canWrite(), true)
        target.setExecutable(source.canExecute(), false)
        runCatching { target.setLastModified(source.lastModified()) }
    }

    /**
     * move/copy 共同的自嵌套守卫：原地操作会「先删目标再改名」从而丢数据，
     * 把目录移/复制进自己的子树则在 POSIX 下必然失败（这里换成明确报错）。
     */
    private fun requireSameOperation(
        sourceFile: File,
        targetFile: File,
        source: String,
        target: String,
        action: String,
    ) {
        require(sourceFile != targetFile) { "Refusing to $action onto itself: $source -> $target" }
        require(!targetFile.path.startsWith(sourceFile.path + File.separator)) {
            "Refusing to $action '$source' into its own subtree: $target"
        }
    }

    /**
     * 递归列目录为一棵树（目录优先、同级按名排序）。条目数或深度超限时置 truncated。
     */
    fun tree(root: File, path: String = "", maxDepth: Int = 10): WorkspaceTreeResult {
        val start = resolvePath(root, path)
        val attributes = attributesIfExists(start)
        require(attributes != null) { "Path does not exist: $path" }
        require(attributes.isDirectory) { "Path is not a directory: $path" }

        val entries = mutableListOf<WorkspaceTreeEntry>()
        var truncated = false

        fun walkDir(dir: File, depth: Int) {
            if (depth > maxDepth) {
                truncated = true
                return
            }
            val children = listDirectoryOrThrow(dir)
                .filter { !it.name.startsWith(".l2s.") }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            for (child in children) {
                if (entries.size >= config.maxListEntries) {
                    truncated = true
                    return
                }
                // 软链不跟随：只列出链接本身（带目标与目标大小），不展开链接目录、不把链接文件当普通文件列出
                if (Files.isSymbolicLink(child.toPath())) {
                    val linkTarget = runCatching { Files.readSymbolicLink(child.toPath()).toString() }.getOrNull()
                    // 跟随链接看目标：目标是目录按目录展示、文件按目标大小展示；
                    // 目标不存在（断链）时大小为 0
                    val targetFile = runCatching { child.canonicalFile }.getOrNull()
                    val targetIsDir = targetFile?.isDirectory == true
                    val targetSize = if (!targetIsDir && targetFile?.isFile == true) targetFile.length() else 0L
                    entries += WorkspaceTreeEntry(
                        path = child.relativePath(start),
                        name = child.name,
                        isDirectory = targetIsDir,
                        sizeBytes = targetSize,
                        depth = depth,
                        isSymlink = true,
                        linkTarget = linkTarget,
                    )
                    continue
                }
                entries += WorkspaceTreeEntry(
                    path = child.relativePath(start),
                    name = child.name,
                    isDirectory = child.isDirectory,
                    sizeBytes = if (child.isFile) child.length() else 0L,
                    depth = depth,
                )
                if (child.isDirectory) walkDir(child, depth + 1)
                if (truncated) return
            }
        }
        walkDir(start, 1)

        return WorkspaceTreeResult(entries = entries, truncated = truncated)
    }

    fun glob(
        root: File,
        pattern: String,
        path: String = "",
        limit: Int = config.maxListEntries,
    ): List<WorkspaceFileEntry> = globDetailed(root, pattern, path, limit).entries

    /**
     * 与 [glob] 相同, 但非法 pattern 给出友好报错, 空结果时提示用递归 pattern。
     * `*.kt` 只匹配顶层，子目录里的文件要用递归 pattern。
     */
    fun globDetailed(
        root: File,
        pattern: String,
        path: String = "",
        limit: Int = config.maxListEntries,
    ): WorkspaceGlobResult {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val start = resolvePath(root, path)
        require(attributesIfExists(start) != null) { "Path does not exist: $path" }
        val matcher = globMatcher(pattern)
        val entries =
            walk(start) { paths ->
                paths
                    .filter { !Files.isSymbolicLink(it) }
                    .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) || Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
                    .filter { !it.toFile().name.startsWith(".l2s.") }
                    .filter { matcher.matches(root.toPath().relativize(it).normalizeForMatch()) }
                    .take(limit)
                    .map { it.toFile().toEntry(root) }
                    .toList()
            }
        val hint =
            if (entries.isEmpty() && "**/" !in pattern) {
                "No files matched \"$pattern\". Patterns like \"*.kt\" only match the top level; " +
                    "use a recursive pattern such as \"**/*.kt\" to match files in subdirectories."
            } else {
                null
            }
        return WorkspaceGlobResult(entries = entries, hint = hint)
    }

    /** 非法 glob 语法直接抛 JDK 原文，看不懂；包一层说明 pattern 本身哪里有问题。 */
    private fun globMatcher(pattern: String): PathMatcher =
        try {
            FileSystems.getDefault().getPathMatcher("glob:$pattern")
        } catch (error: IllegalArgumentException) {
            // getPathMatcher 对非法语法抛 PatternSyntaxException（IllegalArgumentException 的子类）
            throw IllegalArgumentException(
                "Invalid glob pattern \"$pattern\": ${error.message}. " +
                    "Use \"*\" for names in one directory and \"**/*.kt\" to match recursively.",
                error,
            )
        }

    fun grep(
        root: File,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> = grepDetailed(root, query, path, regex, ignoreCase, includeGlob).matches

    /**
     * 与 [grep] 相同, 但额外返回是否因 [WorkspaceConfig.maxSearchResults] 截断，
     * 以及因超 [WorkspaceConfig.maxReadBytes] 而跳过的大文件数。
     */
    fun grepDetailed(
        root: File,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): WorkspaceSearchResult {
        require(query.isNotBlank()) { "Search query is required" }
        val start = resolvePath(root, path)
        require(attributesIfExists(start) != null) { "Path does not exist: $path" }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        // Caller-supplied pattern: an invalid one (including braces the
        // Android ICU engine rejects) is a clear argument error, not a crash.
        val matcher = try {
            if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException(
                "Invalid search regex \"$query\": ${error.message}. " +
                    "Escape literal braces as \\{ and \\}.",
                error,
            )
        }
        val includeMatcher =
            includeGlob
                ?.takeIf { it.isNotBlank() }
                ?.let { globMatcher(it) }

        val results = mutableListOf<WorkspaceSearchMatch>()
        var truncated = false
        var skippedLargeFiles = 0
        walk(start) { paths ->
            paths
                .filter { !Files.isSymbolicLink(it) }
                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .forEach { path ->
                    if (truncated) return@forEach
                    if (includeMatcher != null &&
                        !includeMatcher.matches(root.toPath().relativize(path).normalizeForMatch())
                    ) {
                        return@forEach
                    }
                    val file = path.toFile()
                    if (file.length() > config.maxReadBytes) {
                        skippedLargeFiles++
                        return@forEach
                    }
                    file.useLines(StandardCharsets.UTF_8) { lines ->
                        lines.forEachIndexed { index, line ->
                            if (matcher.containsMatchIn(line)) {
                                if (results.size >= config.maxSearchResults) {
                                    // 已满后又发现匹配，才算真的截断
                                    truncated = true
                                    return@useLines
                                }
                                results +=
                                    WorkspaceSearchMatch(
                                        path = file.relativePath(root),
                                        line = index + 1,
                                        text = line,
                                    )
                            }
                        }
                    }
                }
        }
        return WorkspaceSearchResult(
            matches = results,
            truncated = truncated,
            skippedLargeFiles = skippedLargeFiles,
        )
    }

    private fun <T> walk(
        start: File,
        block: (Sequence<Path>) -> T,
    ): T =
        Files.walk(start.toPath()).use { stream ->
            block(stream.iterator().asSequence())
        }

    private fun attributesIfExists(file: File): BasicFileAttributes? = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    } catch (_: NoSuchFileException) {
        null
    } catch (failure: IOException) {
        throw IllegalStateException("Cannot inspect path: ${file.path}", failure)
    }

    private fun resolvePath(
        root: File,
        path: String,
    ): File {
        // 读操作也不应静默吞掉建目录失败：建不出目录时明确报错
        if (!root.mkdirs() && !root.isDirectory) {
            error("Failed to create workspace root directory: ${root.path}")
        }
        // 不 trim 路径本身：首尾带空格的文件名（如 " notes.md"）是合法名字，
        // trim 会让它永远访问不到。空串/纯空白仍表示工作区根目录。
        val normalized =
            path
                .replace('\\', '/')
                .trimStart('/')
                .ifBlank { "." }
        require(!normalized.contains('\u0000')) { "Path contains invalid character" }

        val rootFile = root.canonicalFile
        val target = if (normalized == ".") rootFile else File(rootFile, normalized).canonicalFile
        val rootPath = rootFile.path
        val targetPath = target.path
        require(targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
            "Path escapes workspace root: $path"
        }
        return target
    }

    fun resolve(
        root: File,
        path: String,
    ): File = resolvePath(root, path)

    private fun File.toEntry(root: File): WorkspaceFileEntry =
        WorkspaceFileEntry(
            path = relativePath(root),
            name = name,
            isDirectory = isDirectory,
            sizeBytes = if (isFile) length() else 0L,
            updatedAt = lastModified(),
            // 本地 lstat，无网络往返；isDirectory 本身跟随软链，故单独立标志
            isSymlink = Files.isSymbolicLink(toPath()),
        )

    private fun File.relativePath(root: File): String {
        val rootCanonical = root.canonicalFile
        val parentCanonical = (parentFile ?: rootCanonical).canonicalFile
        return File(parentCanonical, name).relativeTo(rootCanonical).path.replace(File.separatorChar, '/')
    }

    private fun Path.normalizeForMatch(): Path = FileSystems.getDefault().getPath(relativeToString())

    private fun Path.relativeToString(): String = joinToString("/") { it.name }
}

/** `File.listFiles() == null` can mean unreadable or failed, not an empty directory. */
private fun listDirectoryOrThrow(directory: File): List<File> =
    directory.listFiles()?.toList()
        ?: throw IllegalStateException(
            "Cannot list directory: ${directory.path} (permission denied or I/O error)",
        )

/**
 * 解析删除目标：末级字面定位，见 [resolveLeafTarget]。
 */
fun resolveDeleteTarget(
    root: File,
    path: String,
    backslashAsSeparator: Boolean = true,
): File = resolveLeafTarget(root, path, backslashAsSeparator, action = "delete")

/**
 * 解析末级字面目标：父目录 canonical 化后校验仍在 [root] 内，末级分量按字面拼接。
 *
 * 不能对整条路径做 canonical 化：末级分量是软链时会被解析成真实目标，
 * 删除/移动/替换就落到目标内容上，链接本身反而留下来。父目录 canonical 化保留了
 * 逃逸检查——经父目录分量里的软链或 `..` 落到区外的操作仍被拒绝；
 * 末级软链指向区外时只动链接本身、不触碰区外内容，故允许，
 * 否则指向区外与已断开的链接在区内永远处理不掉。`.` 与 `..` 按字面逐段
 * 消解（不跟随软链），消解后为空即操作根目录本身，拒绝。
 *
 * [backslashAsSeparator] 为 false 时反斜杠按普通文件名字符处理，
 * 供路径来自文件系统枚举（而非用户输入）的调用方使用。
 * [action] 只用于根目录拒绝文案（delete/move/copy/rename）。
 */
fun resolveLeafTarget(
    root: File,
    path: String,
    backslashAsSeparator: Boolean = true,
    action: String = "delete",
): File {
    if (!root.mkdirs() && !root.isDirectory) {
        error("Failed to create workspace root directory: ${root.path}")
    }
    val normalized = (if (backslashAsSeparator) path.replace('\\', '/') else path).trimStart('/')
    require(!normalized.contains('\u0000')) { "Path contains invalid character" }
    val segments = ArrayDeque<String>()
    normalized.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> require(segments.removeLastOrNull() != null) {
                "Path escapes workspace root: $path"
            }
            else -> segments.addLast(segment)
        }
    }
    require(segments.isNotEmpty()) { "Refusing to $action workspace root" }
    val leaf = segments.removeLast()
    val rootFile = root.canonicalFile
    val parent =
        if (segments.isEmpty()) {
            rootFile
        } else {
            File(rootFile, segments.joinToString(File.separator)).canonicalFile
        }
    require(parent.path == rootFile.path || parent.path.startsWith(rootFile.path + File.separator)) {
        "Path escapes workspace root: $path"
    }
    return File(parent, leaf)
}

/**
 * 不跟随符号链接地删除一棵目录树：目录符号链接只删链接本身，不删目标内容。
 *
 * [File.deleteRecursively] 会穿透目录软链（内部自底向上遍历，未关跟随），工作区里
 * 一条指向他处的目录软链会在一次普通删除中连带删掉目标内容，故这里用默认不跟随
 * 链接的 walkFileTree 自行遍历：链接（文件或目录）按文件删，真实目录后序删除。
 * 与 WorkspaceStats.kt 里 dirSize 同一套遍历口径。
 *
 * 单个条目失败不夭折整棵树：访问失败（例如权限被收紧的目录打不开）时先放开属主
 * 权限再重试一次该子树；仍失败则记下来继续遍历其余条目，最后返回 false，
 * 调用方据此保留数据库记录，不留孤儿目录。
 */
fun deleteRecursivelyNoFollow(file: File): Boolean {
    if (Files.isSymbolicLink(file.toPath())) return file.delete()
    // 不存在即已删净（与 File.deleteRecursively 语义一致），清理残留判定不误报。
    if (!Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
    if (!file.isDirectory) return file.delete()
    val visitor = DeleteTreeVisitor()
    return runCatching {
        Files.walkFileTree(file.toPath(), visitor)
        !visitor.failed
    }.getOrDefault(false)
}

/**
 * 不跟随符号链接地复制文件或整棵目录树：树中任何软链（顶层或嵌套）都明确拒绝，
 * 不静默复制链接目标内容，也不把区外内容带进来。目标须不存在（调用方先查重）。
 *
 * 与 [WorkspaceFileSystem.copy] 的区别：无字节预算，失败抛 [IOException]/
 * [IllegalArgumentException]，供系统文件管理器通道等无预算口径的调用方使用；
 * 复制中途失败时已写出的部分目标由调用方清理。
 */
fun copyRecursivelyNoFollow(source: File, target: File) {
    require(!Files.isSymbolicLink(source.toPath())) {
        "Refusing to copy symbolic link: ${source.name}"
    }
    if (Files.isDirectory(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        require(target.mkdirs() || target.isDirectory) {
            "Failed to create directory: ${target.name}"
        }
        listDirectoryOrThrow(source)
            .sortedBy { it.name.lowercase() }
            .forEach { copyRecursivelyNoFollow(it, File(target, it.name)) }
        return
    }
    require(Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        "Unsupported entry type: ${source.name}"
    }
    target.parentFile?.mkdirs()
    Files.copy(source.toPath(), target.toPath())
}

/**
 * [deleteRecursivelyNoFollow] 的遍历器：单个条目失败记下来继续走，不抛异常；
 * 失败的目录先放开属主权限（700）再重试一次该子树。
 *
 * 注意 walkFileTree 的约定：[visitFileFailed] 返回 CONTINUE 后，遍历器不再进入
 * 该目录、也不再调它的 [postVisitDirectory]，所以重试必须在
 * [visitFileFailed] 内自己重新遍历该子树，只改权限不重试会留下整棵子树。
 */
internal class DeleteTreeVisitor : SimpleFileVisitor<Path>() {
    /** 遍历中有任何条目没删掉（失败已记下，遍历仍走完）。 */
    var failed = false
        private set

    /**
     * 已在 [visitFileFailed] 里重试过的目录。同一条目再次失败时不再重试：
     * 放开权限管不了的情形（例如目标不属于本进程）会让重试一直失败，
     * 若每次都重新 walkFileTree 就会沿同一路径无限递归直到栈溢出。
     */
    internal val retriedDirs = mutableSetOf<Path>()

    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
        runCatching { Files.delete(file) }.onFailure { failed = true }
        return FileVisitResult.CONTINUE
    }

    override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
        runCatching {
            if (Files.isDirectory(file)) {
                // 目录打不开：先放开属主权限再重试一次该子树（重试走同一遍历器，
                // 子树删完后外层不再重复调 postVisitDirectory，不会重复删除）。
                // 已重试过仍失败就记账收手，不再递归。
                if (!retriedDirs.add(file)) {
                    failed = true
                } else {
                    file.makeAccessibleForOwner()
                    Files.walkFileTree(file, this)
                }
            } else {
                Files.deleteIfExists(file)
            }
        }.onFailure { failed = true }
        return FileVisitResult.CONTINUE
    }

    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
        if (exc != null) failed = true
        runCatching { Files.deleteIfExists(dir) }.onFailure { failed = true }
        return FileVisitResult.CONTINUE
    }
}

/** 把路径的属主权限放开为读+写+执行（目录即 700），供删除重试前调用。 */
private fun Path.makeAccessibleForOwner() {
    toFile().apply {
        setReadable(true, true)
        setWritable(true, true)
        setExecutable(true, true)
    }
}
