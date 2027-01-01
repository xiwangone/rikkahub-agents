package me.rerere.workspace.sandbox

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceListResult
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.normalizeWorkspacePath
import me.rerere.workspace.ssh.buildRelocateCommand
import me.rerere.workspace.ssh.relocateGuardError

/**
 * 云沙箱会话的 [WorkspaceBackend] 视图：文件读写走 envd 数据面，
 * 目录列举/移动/删除等走会话内 shell（envd 进程面），不经本机落点。
 *
 * 文件区根为 [SandboxConfig.CLOUD_WORKSPACE_DIR]；LINUX 区为会话根文件系统。
 * 路径越出对应区时拒绝，不把 `..` 交给远端 shell 自行解释。
 */
class CloudSandboxBackend(
    private val provider: CloudSandboxProvider,
    private val sessionId: String,
) : WorkspaceBackend {
    override val layout: WorkspaceLayout = WorkspaceLayout(
        workspaceDir = SandboxConfig.CLOUD_WORKSPACE_DIR,
        writableRoots = listOf(SandboxConfig.CLOUD_WORKSPACE_DIR, "/tmp"),
    )

    override fun shell(): String = "/bin/bash"

    override fun listFiles(
        area: WorkspaceStorageArea,
        path: String,
        limit: Int?,
    ): List<WorkspaceFileEntry> = listFilesDetailed(area, path, limit).entries

    override fun listFilesDetailed(
        area: WorkspaceStorageArea,
        path: String,
        limit: Int?,
    ): WorkspaceListResult {
        val absolute = sandboxAbsolutePath(area, path)
        // 与本地/SSH 同口径: 起点不存在或不是目录明确报错, 不把文件当空目录返回。
        val probe = runShell(
            "if [ -d ${shellQuote(absolute)} ]; then printf dir; " +
                "elif [ -e ${shellQuote(absolute)} ] || [ -L ${shellQuote(absolute)} ]; then printf file; " +
                "else printf missing; fi",
        )
        when (probe.stdout.trim()) {
            "dir" -> Unit
            "file" -> throw IllegalArgumentException("Path is not a directory: $path")
            else -> throw IllegalArgumentException("Path does not exist: $path")
        }
        val command = "find ${shellQuote(absolute)} -maxdepth 1 -mindepth 1 " +
            "-printf '%f\\t%y\\t%s\\t%T@\\t%l\\n' 2>/dev/null"
        val result = runShell(command)
        if (result.exitCode != 0) {
            throw IOException("List sandbox directory failed: $absolute (${result.stderr.trim()})")
        }
        val base = sandboxRelativeBase(area, path)
        val all = result.stdout.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line -> parseListLine(line, base) }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .toList()
        val capped = if (limit != null && limit > 0) all.take(limit) else all
        return WorkspaceListResult(
            entries = capped,
            truncated = capped.size < all.size,
            totalCount = all.size,
        )
    }

    override fun readText(path: String): String =
        provider.readFile(sessionId, relativeSessionPath(path)).toString(Charsets.UTF_8)

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry =
        writeBytesAt(
            WorkspaceStorageArea.FILES,
            path,
            text.toByteArray(Charsets.UTF_8),
            overwrite,
        )

    override fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val bytes = inputStream.readBytes()
        val target = joinRelative(destinationPath, fileName)
        // 目标已存在时自动改名（与本地/SSH 后端同口径），不覆盖已有文件。
        var candidate = target
        var counter = 1
        while (sandboxShellExists(provider, sessionId, sandboxAbsolutePath(area, candidate))) {
            candidate = renamedCandidate(target, counter)
            counter++
        }
        return writeBytesAt(area, candidate, bytes, overwrite = false)
    }

    override fun fileSize(area: WorkspaceStorageArea, path: String): Long =
        sandboxStatSize(provider, sessionId, sandboxAbsolutePath(area, path))

    override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) {
        outputStream.write(sandboxReadBytesAbsolute(provider, sessionId, sandboxAbsolutePath(area, path)))
        outputStream.flush()
    }

    override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean {
        val absolute = sandboxAbsolutePath(area, path)
        require(absolute != "/" && absolute != SandboxConfig.CLOUD_WORKSPACE_DIR) {
            "Refusing to delete sandbox root: $absolute"
        }
        // 与本地/SSH 同口径: 不存在返回 false; 真实目录 (非软链) 须 recursive=true;
        // 指向目录的软链只删链接本身。rm -rf 对不存在路径也返回 0, 不能拿它判存在。
        val probe = runShell(
            "if [ -L ${shellQuote(absolute)} ]; then printf link; " +
                "elif [ -d ${shellQuote(absolute)} ]; then printf dir; " +
                "elif [ -e ${shellQuote(absolute)} ]; then printf file; " +
                "else printf missing; fi",
        )
        when (probe.stdout.trim()) {
            "missing" -> return false
            "dir" -> require(recursive) { "Directory delete requires recursive = true" }
            else -> Unit
        }
        val flags = if (recursive) "-rf" else "-f"
        val result = runShell("rm $flags -- ${shellQuote(absolute)}")
        if (result.exitCode != 0) {
            throw IOException("Delete sandbox file failed: $absolute (${result.stderr.trim()})")
        }
        return true
    }

    override fun moveFile(
        area: WorkspaceStorageArea,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = relocate(area, source, target, overwrite, copy = false)

    override fun copyFile(
        area: WorkspaceStorageArea,
        source: String,
        target: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry = relocate(area, source, target, overwrite, copy = true)

    /**
     * 移动/复制与 SSH 后端同一 staged 语义 (复用 [buildRelocateCommand]):
     * 目标是精确目的地 (已存在目录时不移进其内部), overwrite=false 时目标存在
     * (含断链) 即报错, 替换时先备份旧目标、失败可恢复, 源/目标同路径或互为祖先拒绝。
     */
    private fun relocate(
        area: WorkspaceStorageArea,
        source: String,
        target: String,
        overwrite: Boolean,
        copy: Boolean,
    ): WorkspaceFileEntry {
        val from = sandboxAbsolutePath(area, source)
        val to = sandboxAbsolutePath(area, target)
        val areaRoot = when (area) {
            WorkspaceStorageArea.FILES -> SandboxConfig.CLOUD_WORKSPACE_DIR
            WorkspaceStorageArea.LINUX -> "/"
        }
        relocateGuardError(from, to, areaRoot)?.let { throw IllegalArgumentException(it) }
        val result = runShell(
            buildRelocateCommand(from, to, overwrite, copy, source, target),
            // 大目录 cp -a 在 30 秒内跑不完会留半截目标, 与 SSH 后端同给 10 分钟。
            timeoutMillis = if (copy) RELOCATE_COPY_TIMEOUT_MILLIS else SHELL_TIMEOUT_MILLIS,
        )
        if (result.timedOut) {
            throw IOException(
                "${if (copy) "Copy" else "Move"} sandbox file timed out; " +
                    "the target may have been left partially ${if (copy) "copied" else "moved"}",
            )
        }
        if (result.exitCode != 0) {
            val message = result.stderr.ifBlank { result.stdout }.trim()
            throw IOException(
                message.ifBlank { "${if (copy) "Copy" else "Move"} sandbox file failed: $source -> $target" },
            )
        }
        return sandboxEntryOf(provider, sessionId, area, target)
    }

    override fun absoluteFileSize(path: String): Long =
        sandboxStatSize(provider, sessionId, normalizeWorkspacePath(path))

    override fun exportAbsoluteFile(path: String, outputStream: OutputStream) {
        outputStream.write(sandboxReadBytesAbsolute(provider, sessionId, normalizeWorkspacePath(path)))
        outputStream.flush()
    }

    override fun writeAbsoluteBytes(
        path: String,
        bytes: ByteArray,
        overwrite: Boolean,
        mode: String?,
    ): WorkspaceFileEntry {
        val absolute = normalizeWorkspacePath(path)
        if (!overwrite && sandboxShellExists(provider, sessionId, absolute)) {
            throw IOException("Sandbox file already exists: $absolute")
        }
        sandboxEnsureParentDir(provider, sessionId, absolute)
        sandboxWriteBytesAbsolute(provider, sessionId, absolute, bytes)
        mode?.let {
            require(it.matches(Regex("[0-7]{3,4}"))) { "Invalid file mode: $it" }
            runShell("chmod $it -- ${shellQuote(absolute)}")
        }
        return WorkspaceFileEntry(
            path = absolute,
            name = absolute.substringAfterLast('/'),
            isDirectory = false,
            sizeBytes = bytes.size.toLong(),
            updatedAt = System.currentTimeMillis(),
        )
    }

    override fun createAbsoluteFolder(path: String): WorkspaceFileEntry {
        val absolute = normalizeWorkspacePath(path)
        val result = runShell("mkdir -p -- ${shellQuote(absolute)}")
        if (result.exitCode != 0) {
            throw IOException("Create sandbox folder failed: ${result.stderr.trim()}")
        }
        return WorkspaceFileEntry(
            path = absolute,
            name = absolute.substringAfterLast('/'),
            isDirectory = true,
            sizeBytes = 0,
            updatedAt = System.currentTimeMillis(),
        )
    }

    override fun localFile(area: WorkspaceStorageArea, path: String): File? = null

    override fun localAbsoluteFile(path: String): File? = null

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult =
        provider.execute(sessionId, command, cwd, timeoutMillis, stdin, env)

    // ---------- 内部 ----------

    private fun runShell(
        command: String,
        timeoutMillis: Long = SHELL_TIMEOUT_MILLIS,
    ): WorkspaceCommandResult =
        provider.execute(sessionId, command, ".", timeoutMillis, null, emptyMap())

    private fun writeBytesAt(
        area: WorkspaceStorageArea,
        path: String,
        bytes: ByteArray,
        overwrite: Boolean,
    ): WorkspaceFileEntry {
        val relative = relativeSessionPath(path)
        if (!overwrite && sandboxShellExists(provider, sessionId, sandboxAbsolutePath(area, relative))) {
            throw IOException("Sandbox file already exists: $path")
        }
        sandboxEnsureParentDir(provider, sessionId, sandboxAbsolutePath(area, relative))
        sandboxWriteBytesAbsolute(provider, sessionId, sandboxAbsolutePath(area, relative), bytes)
        return WorkspaceFileEntry(
            path = relative,
            name = relative.substringAfterLast('/'),
            isDirectory = false,
            sizeBytes = bytes.size.toLong(),
            updatedAt = System.currentTimeMillis(),
        )
    }

    companion object {
        private const val SHELL_TIMEOUT_MILLIS = 30_000L
        private const val RELOCATE_COPY_TIMEOUT_MILLIS = 10 * 60 * 1000L
    }
}

/** 存储区 + 相对路径 → 会话内绝对路径。FILES 区拒绝越出文件区根。 */
internal fun sandboxAbsolutePath(area: WorkspaceStorageArea, path: String): String = when (area) {
    WorkspaceStorageArea.FILES -> absoluteSessionPath(path)
    WorkspaceStorageArea.LINUX -> normalizeWorkspacePath("/" + path.trimStart('/'))
}

internal fun sandboxRelativeBase(area: WorkspaceStorageArea, path: String): String = when (area) {
    WorkspaceStorageArea.FILES -> relativeSessionPath(path)
    WorkspaceStorageArea.LINUX -> path.trim('/')
}

internal fun parseListLine(line: String, base: String): WorkspaceFileEntry? {
    val parts = line.split('\t')
    if (parts.size < 4) return null
    val name = parts[0]
    val type = parts[1]
    return WorkspaceFileEntry(
        path = if (base.isEmpty()) name else "$base/$name",
        name = name,
        isDirectory = type == "d",
        sizeBytes = parts[2].toLongOrNull() ?: 0,
        updatedAt = ((parts[3].toDoubleOrNull() ?: 0.0) * 1000).toLong(),
        isSymlink = type == "l",
    )
}

internal fun joinRelative(dir: String, name: String): String {
    val cleanDir = relativeSessionPath(dir)
    val cleanName = name.substringAfterLast('/').substringAfterLast('\\')
    require(cleanName.isNotBlank()) { "Invalid sandbox file name: $name" }
    return if (cleanDir.isEmpty()) cleanName else "$cleanDir/$cleanName"
}

internal fun renamedCandidate(target: String, counter: Int): String {
    val dir = target.substringBeforeLast('/', "")
    val name = target.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    val renamed = if (dot > 0) {
        "${name.substring(0, dot)} ($counter)${name.substring(dot)}"
    } else {
        "$name ($counter)"
    }
    return if (dir.isEmpty()) renamed else "$dir/$renamed"
}

/** 会话内 shell 的统一入口（文件面辅助操作用），超时固定 30 秒。 */
internal fun sandboxShell(
    provider: CloudSandboxProvider,
    sessionId: String,
    command: String,
): WorkspaceCommandResult =
    provider.execute(sessionId, command, ".", 30_000L, null, emptyMap())

internal fun sandboxShellExists(
    provider: CloudSandboxProvider,
    sessionId: String,
    absolute: String,
): Boolean =
    sandboxShell(provider, sessionId, "test -e ${shellQuote(absolute)}").exitCode == 0

internal fun sandboxStatSize(
    provider: CloudSandboxProvider,
    sessionId: String,
    absolute: String,
): Long {
    val result = sandboxShell(
        provider,
        sessionId,
        "stat -c %s -- ${shellQuote(absolute)} 2>/dev/null",
    )
    if (result.exitCode != 0) throw IOException("Sandbox file not found: $absolute")
    return result.stdout.trim().toLongOrNull()
        ?: throw IOException("Sandbox file size unreadable: $absolute")
}

internal fun sandboxEnsureParentDir(
    provider: CloudSandboxProvider,
    sessionId: String,
    absolute: String,
) {
    val parent = absolute.substringBeforeLast('/', "")
    if (parent.isNotEmpty()) {
        sandboxShell(provider, sessionId, "mkdir -p -- ${shellQuote(parent)}")
    }
}

/** stat 一个会话内条目并转成 [WorkspaceFileEntry]（移动/复制后回读目标用）。 */
internal fun sandboxEntryOf(
    provider: CloudSandboxProvider,
    sessionId: String,
    area: WorkspaceStorageArea,
    path: String,
): WorkspaceFileEntry {
    val trimmed = path.trim()
    val absolute = if (area == WorkspaceStorageArea.LINUX && trimmed.startsWith("/")) {
        trimmed
    } else {
        sandboxAbsolutePath(area, relativeSessionPath(trimmed))
    }
    val entryPath = if (area == WorkspaceStorageArea.LINUX && trimmed.startsWith("/")) {
        trimmed
    } else {
        relativeSessionPath(trimmed)
    }
    val result = sandboxShell(
        provider,
        sessionId,
        "stat -c '%F\\t%s\\t%Y' -- ${shellQuote(absolute)} 2>/dev/null",
    )
    if (result.exitCode != 0) throw IOException("Sandbox entry not found: $path")
    val parts = result.stdout.trim().split('\t')
    return WorkspaceFileEntry(
        path = entryPath,
        name = entryPath.trimEnd('/').substringAfterLast('/'),
        isDirectory = parts.getOrNull(0)?.contains("directory") == true,
        sizeBytes = parts.getOrNull(1)?.toLongOrNull() ?: 0,
        updatedAt = (parts.getOrNull(2)?.toLongOrNull() ?: 0) * 1000,
    )
}

/**
 * 文件区内走 envd 文件面；区外绝对路径（LINUX 区）走 shell：
 * 读用 base64 输出、写用 stdin 重定向，不绕过路径越界校验。
 */
internal fun sandboxReadBytesAbsolute(
    provider: CloudSandboxProvider,
    sessionId: String,
    absolute: String,
): ByteArray {
    val relative = sandboxRelativeInsideWorkspace(absolute)
    if (relative != null) return provider.readFile(sessionId, relative)
    val result = sandboxShell(provider, sessionId, "base64 -w 0 -- ${shellQuote(absolute)}")
    if (result.exitCode != 0) {
        throw IOException("Read sandbox file failed: $absolute (${result.stderr.trim()})")
    }
    return java.util.Base64.getDecoder().decode(result.stdout.trim())
}

internal fun sandboxWriteBytesAbsolute(
    provider: CloudSandboxProvider,
    sessionId: String,
    absolute: String,
    bytes: ByteArray,
) {
    val relative = sandboxRelativeInsideWorkspace(absolute)
    if (relative != null) {
        provider.writeFile(sessionId, relative, bytes)
        return
    }
    val result = provider.execute(
        sessionId,
        "cat > ${shellQuote(absolute)}",
        ".",
        30_000L,
        bytes,
        emptyMap(),
    )
    if (result.exitCode != 0) {
        throw IOException("Write sandbox file failed: $absolute (${result.stderr.trim()})")
    }
}

/** 绝对路径在文件区内时返回相对文件区根的路径，区外返回 null。 */
internal fun sandboxRelativeInsideWorkspace(absolute: String): String? {
    val root = SandboxConfig.CLOUD_WORKSPACE_DIR
    return when {
        absolute == root -> ""
        absolute.startsWith("$root/") -> absolute.removePrefix("$root/")
        else -> null
    }
}
