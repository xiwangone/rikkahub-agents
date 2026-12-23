package me.rerere.workspace.ssh

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CancellationException
import me.rerere.common.log.AppLogger
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceConfig
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceListResult
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceTreeEntry
import me.rerere.workspace.WorkspaceTreeResult
import me.rerere.workspace.buildEnvAssignments
import me.rerere.workspace.normalizeWorkspacePath
import me.rerere.workspace.shellQuote
import me.rerere.workspace.statEntryCommand
import me.rerere.workspace.parseShellEntries
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * 远程 SSH 主机上的工作区: 文件走 SFTP, 命令走 exec channel。
 *
 * 存储区映射: [WorkspaceStorageArea.FILES] 为远程工作目录, [WorkspaceStorageArea.LINUX] 为远程根目录。
 */
@Suppress("TooManyFunctions")
// SSH 后端完整实现上述契约（SFTP 读写 + exec 命令 + 目录遍历 + 连接池协作），方法数由接口决定。
class SshWorkspaceBackend(
    private val pool: SshConnectionPool,
    private val id: String,
    private val config: SshConnectionConfig,
    private val workspaceConfig: WorkspaceConfig = WorkspaceConfig(),
) : WorkspaceBackend {
    override val layout = layoutOf(config.remoteDir)

    /** 远端是 Windows 时后台任务的 POSIX detached 模型不适用，调用方据此给明确报错。 */
    val isWindows: Boolean get() = config.platform == "WINDOWS"

    private val workspaceDir = layout.workspaceDir

    override fun shell(): String = pool.use(id, config, retry = true) { it.shell }

    override fun listFiles(area: WorkspaceStorageArea, path: String, limit: Int?): List<WorkspaceFileEntry> =
        listFilesDetailed(area, path, limit).entries

    /**
     * 与 [listFiles] 相同, 但额外返回是否因上限截断以及截断前的总数,
     * 调用方据此判断目录是否还有未列出的条目。
     */
    override fun listFilesDetailed(area: WorkspaceStorageArea, path: String, limit: Int?): WorkspaceListResult {
        val dir = resolve(area, path)
        return withSftp(area, retry = true) { sftp ->
            // A symlinked start directory must not list outside the area root.
            if (area != WorkspaceStorageArea.LINUX) {
                sftp.requireWithinRoot(areaRoot(area), dir, path)
            }
            val attrs = sftp.requireStat(dir, path)
            require(attrs.isDir) { "Path is not a directory: $path" }
            val capped = (limit ?: workspaceConfig.maxListEntries).coerceAtLeast(0)
            // Stream entries with a bounded store: counting continues for an
            // exact total, but a huge directory cannot grow memory unbounded
            // before the limit is applied.
            val scan = sftp.scanDirectory(dir, maxOf(capped, workspaceConfig.maxListEntries))
            val all = scan.entries
                .map { entry ->
                    val child = dir.joinChild(entry.filename)
                    val isDirectory = entry.attrs.isDir ||
                        entry.attrs.isLink && sftp.statOrNull(child)?.isDir == true
                    entry.attrs.toWorkspaceEntry(relativePath(area, child), entry.filename, isDirectory)
                }
                .sortedWith(compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
            WorkspaceListResult(
                entries = all.take(capped),
                truncated = scan.total > capped,
                totalCount = scan.total,
            )
        }
    }

    override fun readText(path: String): String {
        val file = resolve(WorkspaceStorageArea.FILES, path)
        return withSftp(WorkspaceStorageArea.FILES, retry = true) { sftp ->
            val size = sftp.requireFile(file, path, WorkspaceStorageArea.FILES).size
            require(size <= workspaceConfig.maxReadBytes) {
                "File is too large to read: $size bytes (limit ${workspaceConfig.maxReadBytes} bytes). " +
                    "Read it in parts (start_line/end_line), or narrow it down with grep, " +
                    "or use shell head/tail to inspect a slice."
            }
            // 有界读取：不先信 stat 的大小，读到上限+1 字节即报错，避免 TOCTOU 下文件
            // 变大撑满内存（本地侧 readText 同口径）；不用 get 返回的流：它关闭时要读完
            // 未到的回应，读取被打断后会再次卡住。
            val out = ByteArrayOutputStream()
            sftp.get(file.sftpQuote(), BoundedOutputStream(out, workspaceConfig.maxReadBytes))
            val bytes = out.toByteArray()
            // 二进制按 UTF-8 解码只会得到替换字符，读出来"看着像文本"其实已损坏；
            // 显式拒绝，让调用方改用导出/下载工具取原文件。
            require(!bytes.hasBinaryContent()) {
                "File looks binary: $path (${bytes.size} bytes). " +
                    "Export or download it instead of reading it as text."
            }
            bytes.toString(Charsets.UTF_8)
        }
    }

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        return pool.withWorkspaceMutationLock(id) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= workspaceConfig.maxWriteBytes) {
                "Content is too large to write: ${bytes.size} bytes (limit ${workspaceConfig.maxWriteBytes} bytes). " +
                    "Split it into smaller writes, or write it via shell in chunks."
            }
            val file = resolve(WorkspaceStorageArea.FILES, path)
            withSftp(WorkspaceStorageArea.FILES, retry = false) { sftp ->
                sftp.writeSftpBytes(file, bytes, overwrite, path, area = WorkspaceStorageArea.FILES)
                    .toWorkspaceEntry(relativePath(WorkspaceStorageArea.FILES, file), file.fileName())
            }
        }
    }

    override fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        return pool.withWorkspaceMutationLock(id) {
            // fileName 是单个文件名，不是路径：含 / 时会静默建成嵌套子目录。
            // 需要子目录请走 destinationPath。
            require(fileName.isNotBlank()) { "File name is required" }
            require(!fileName.contains('/') && !fileName.contains('\\')) {
                "File name must not contain path separators: $fileName"
            }
            val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
            val file = resolve(area, targetPath)
            inputStream.use { input ->
                withSftp(area, retry = false) { sftp ->
                    // mkdirs 会跟随父目录软链，先校验父目录的实际位置。
                    sftp.requireWithinRoot(areaRoot(area), file.parentPath(), targetPath)
                    sftp.mkdirs(file.parentPath())
                    val target = if (sftp.lstatOrNull(file) == null) file else sftp.resolveConflict(file)
                    require(sftp.lstatOrNull(target)?.isLink != true) {
                        "Refusing to import through symbolic link: $targetPath"
                    }
                    val counting = CountingInputStream(input, workspaceConfig.maxImportBytes)
                    // 原子写入：先传同目录临时文件再 rename，避免中断留下半截文件
                    val tempTarget = target.parentPath().joinChild(".${target.fileName()}.import-tmp-${System.nanoTime()}")
                    try {
                        sftp.requireWithinRoot(areaRoot(area), tempTarget, targetPath)
                        sftp.put(counting, tempTarget.sftpQuote(), ChannelSftp.OVERWRITE)
                        if (sftp.lstatOrNull(target) != null) {
                            sftp.requireWithinRoot(areaRoot(area), target.parentPath(), targetPath)
                            runCatching { sftp.rm(target.sftpQuote()) }
                        }
                        sftp.requireWithinRoot(areaRoot(area), target.parentPath(), targetPath)
                        sftp.requireWithinRoot(areaRoot(area), tempTarget, targetPath)
                        sftp.rename(tempTarget.sftpQuote(), target.sftpQuote())
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        runCatching { sftp.removeTemporaryFile(tempTarget, areaRoot(area), targetPath) }
                        AppLogger.e(TAG, "importBytes failed: $targetPath", e)
                        throw e
                    }
                    sftp.requireStat(target, targetPath).toWorkspaceEntry(relativePath(area, target), target.fileName())
                }
            }
        }
    }

    override fun fileSize(area: WorkspaceStorageArea, path: String): Long {
        val file = resolve(area, path)
        return withSftp(area, retry = true) { it.requireFile(file, path, area).size }
    }

    override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) {
        val file = resolve(area, path)
        withSftp(area, retry = false) { sftp -> sftp.export(file, path, outputStream, area) }
    }

    override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean {
        return pool.withWorkspaceMutationLock(id) {
            require(path.isNotBlank() && path != ".") { "Refusing to delete workspace root" }
            val target = resolve(area, path)
            require(target != areaRoot(area)) { "Refusing to delete workspace root" }
            withSftp(area, retry = false) { sftp ->
                // 删的是链接本身还是目标由 lstat 决定；父目录分量里的软链会让 rm 落到根外，
                // 先校验父目录的实际位置。
                sftp.requireWithinRoot(areaRoot(area), target.parentPath(), path)
                // 用 lstat: 删除指向目录的软链时只删链接本身
                val attrs = try {
                    sftp.lstat(target.sftpQuote())
                } catch (e: SftpException) {
                    if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return@withSftp false
                    throw e.wrap(path)
                }
                if (attrs.isDir && !attrs.isLink) {
                    require(recursive) { "Directory delete requires recursive = true" }
                    sftp.deleteRecursively(target, areaRoot(area), path)
                } else {
                    sftp.requireWithinRoot(areaRoot(area), target.parentPath(), path)
                    sftp.rm(target.sftpQuote())
                }
                true
            }
        }
    }

    // 移动/复制交给远程的 mv/cp: 与本地一致按目标路径处理目录, 且不依赖各服务器对 SFTP rename 扩展的支持差异
    override fun moveFile(area: WorkspaceStorageArea, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry =
        relocateByShell(area, source, target, overwrite, copy = false)

    override fun copyFile(area: WorkspaceStorageArea, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry =
        relocateByShell(area, source, target, overwrite, copy = true)

    override fun absoluteFileSize(path: String): Long {
        val file = normalizeAbsolute(path)
        return pool.use(id, config, retry = true) { connection ->
            connection.sftp { it.requireFile(file, path).size }
        }
    }

    override fun exportAbsoluteFile(path: String, outputStream: OutputStream) {
        val file = normalizeAbsolute(path)
        pool.use(id, config, retry = false) { connection ->
            connection.sftp { it.export(file, path, outputStream) }
        }
    }

    override fun writeAbsoluteBytes(path: String, bytes: ByteArray, overwrite: Boolean, mode: String?): WorkspaceFileEntry = pool.withWorkspaceMutationLock(id) {
        val file = normalizeAbsolute(path)
        val requestedBoundaryRoot = findWritableRootForAbsolutePath(file, layout.writableRoots)
        // mode 先校验再写：之前是写完才校验，非法 mode 报错时文件已落地。
        require(mode == null || mode.matches(OCTAL_MODE)) { "mode must be 3-4 octal digits, got: $mode" }
        require(bytes.size <= workspaceConfig.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes (limit ${workspaceConfig.maxWriteBytes} bytes). " +
                "Split it into smaller writes, or write it via shell in chunks."
        }
        pool.use(id, config, retry = false) { connection ->
            connection.sftp { sftp ->
                // 父目录软链可把 /workspace 下的路径指向另一个免审批根（如 /tmp）；
                // 按 SFTP realpath 结果选实际目的根，仍拒绝落入审批区或根外。
                val boundaryRoot = sftp.resolveBoundaryRoot(file, requestedBoundaryRoot, layout, path)
                sftp.writeSftpBytes(
                    file, bytes, overwrite, path, mode, root = boundaryRoot,
                    windowsAcl = if (isWindows && mode != null) {
                        { tempPath, requestedMode -> applyWindowsAcl(connection, tempPath, requestedMode, path) }
                    } else {
                        null
                    },
                )
                    .toWorkspaceEntry(file, file.fileName())
            }
        }
    }

    /**
     * Windows 上落实 mode 的等价保护：对空临时文件跑 icacls 去继承、
     * 只授当前用户/SYSTEM/Administrators（组/其他读位映射 Users:R，
     * 写位映射 Users:M），成功后才写入内容，改名后 ACL 随文件保留。
     * icacls 失败明确抛错，不虚报保护已落实。
     */
    private fun applyWindowsAcl(
        connection: SshConnection,
        tempPath: String,
        mode: String,
        displayPath: String,
    ) {
        val result = connection.exec(
            buildWindowsAclCommand(toWindowsDir(tempPath), mode),
            WINDOWS_ACL_TIMEOUT_MS,
        )
        if (result.timedOut || result.exitCode != 0) {
            throw IllegalStateException(
                "Failed to restrict Windows ACL for $displayPath " +
                    "(icacls exit=${result.exitCode}): ${result.stderr.trim().take(300)}",
            )
        }
    }

    override fun createAbsoluteFolder(path: String): WorkspaceFileEntry = pool.withWorkspaceMutationLock(id) {
        val dir = normalizeAbsolute(path)
        val requestedBoundaryRoot = findWritableRootForAbsolutePath(dir, layout.writableRoots)
        withSftp(areaOfAbsolute(dir).first, retry = false) { sftp ->
            val boundaryRoot = sftp.resolveBoundaryRoot(dir, requestedBoundaryRoot, layout, path)
            val safeDir = boundaryRoot?.let { sftp.requireWithinRoot(it, dir, path) } ?: dir
            require(sftp.lstatOrNull(dir)?.isLink != true) {
                "Refusing to create a folder through symbolic link: $path"
            }
            val existing = sftp.statOrNull(safeDir)
            require(existing == null || existing.isDir) {
                "Path already exists and is not a directory: $path"
            }
            boundaryRoot?.let { sftp.requireWithinRoot(it, safeDir, path) }
            sftp.mkdirs(safeDir)
            boundaryRoot?.let { sftp.requireWithinRoot(it, safeDir, path) }
            sftp.requireStat(safeDir, path).toWorkspaceEntry(dir, dir.fileName())
        }
    }

    override fun localFile(area: WorkspaceStorageArea, path: String): File? = null

    override fun localAbsoluteFile(path: String): File? = null

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult {
        val workingDir = normalizeAbsolute(layout.absolutePath(WorkspaceStorageArea.FILES, cwd))
        return try {
            pool.use(id, config, retry = false) { connection ->
            connection.ensureDir(workspaceDir)
            if (config.platform == "WINDOWS") {
                executeWindowsCommand(connection, workingDir, command, timeoutMillis, stdin, env)
            } else {
                executePosixCommand(connection, workingDir, command, timeoutMillis, stdin, env)
            }
        }
        } catch (caught: CancellationException) {
            throw caught
        } catch (ignored: Exception) {
            // 命令文本可能含 env 值，不记；只记 cwd 与超时，失败详情见异常。
            AppLogger.e(TAG, "executeCommand failed: cwd=$cwd timeoutMs=$timeoutMillis", ignored)
            throw ignored
        }
    }

    // Windows env values travel in an ACL-restricted JSON file loaded by the
    // script, never as assignments inside the -EncodedCommand payload (which
    // any local user can decode from the process command line).
    private fun executeWindowsCommand(
        connection: SshConnection,
        workingDir: String,
        command: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult {
        val envFile = uploadWindowsEnvFile(connection, env)
        try {
            return connection.exec(
                buildWindowsCommand(workingDir, command, envFile?.let { toWindowsDir(it) }),
                timeoutMillis,
                stdin,
            )
        } finally {
            if (envFile != null) deleteRemoteEnvFile(connection, envFile)
        }
    }

    private fun uploadWindowsEnvFile(connection: SshConnection, env: Map<String, String>): String? {
        if (env.isEmpty()) return null
        val path = workspaceDir.joinChild(remoteEnvFileName() + ".json")
        connection.sftp { sftp ->
            sftp.writeSftpBytes(
                path,
                buildWindowsEnvJsonContent(env).toByteArray(Charsets.UTF_8),
                overwrite = true,
                displayPath = path,
                mode = "600",
                root = workspaceDir,
                windowsAcl = { tempPath, requestedMode ->
                    applyWindowsAcl(connection, tempPath, requestedMode, path)
                },
            )
        }
        return path
    }

    internal fun buildWindowsCommand(workingDir: String, command: String, envFile: String?): String {
        val winDir = toWindowsDir(workingDir)
        val loadEnv = if (envFile == null) {
            ""
        } else {
            "\$__rikkaEnvFile='${envFile.replace("'", "''")}'; " +
                "try { (Get-Content -Raw -LiteralPath \$__rikkaEnvFile | ConvertFrom-Json)" +
                ".PSObject.Properties | ForEach-Object { Set-Item -Path ('env:' + \$_.Name) -Value \$_.Value }; " +
                "Remove-Item -LiteralPath \$__rikkaEnvFile -Force -ErrorAction SilentlyContinue } " +
                "finally { Remove-Item -LiteralPath \$__rikkaEnvFile -Force -ErrorAction SilentlyContinue }; "
        }
        return "\$env:CI='true'; \$env:NO_COLOR='1'; \$env:PAGER='cat'; " +
            loadEnv +
            "Set-Location -LiteralPath '${winDir.replace("'", "''")}'; $command"
    }

    // 非登录 shell：远程登录 shell 会 source /etc/profile、~/.profile，
    // 里面的 echo/欢迎信息直接打到 stdout，机器解析的输出（搜索、
    // stat 元数据）会被污染；Rootfs 的 profile 由应用控制且静默，
    // 所以本地仍用 -l，远程这里只用 -c。
    // 命令通过位置参数传入, eval "$3" 对命令文本只求值一次。
    // env 改走远端 0600 临时文件（P2-11）：旧形态把值放在外层 env 命令参数里，
    // 同台机器的其他用户 ps 可见。文件由 SFTP 先设 600 并回读验证，再写入内容，
    // 见 writeSftpBytes；命令结束时 shell 的 EXIT trap 删除；上传失败直接
    // 报错，绝不回退到命令行传值。
    private fun executePosixCommand(
        connection: SshConnection,
        workingDir: String,
        command: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult {
        val envFile = uploadRemoteEnvFile(connection, env)
        try {
            return connection.exec(
                buildRemotePosixCommand(connection.shell, workingDir, command, envFile),
                timeoutMillis,
                stdin,
            )
        } finally {
            // trap 已删文件；此处是兜底（exec 未启动等 trap 没跑到的情况），删不到也无妨。
            if (envFile != null) deleteRemoteEnvFile(connection, envFile)
        }
    }

    /** env 非空时上传 0600 临时文件并返回远端路径；为空返回 null（保持旧形态不变）。上传失败直接抛错，绝不回退到命令行传值。 */
    private fun uploadRemoteEnvFile(connection: SshConnection, env: Map<String, String>): String? {
        if (env.isEmpty()) return null
        val path = workspaceDir.joinChild(remoteEnvFileName())
        connection.sftp { sftp ->
            sftp.writeSftpBytes(
                path,
                buildEnvFileContent(env).toByteArray(Charsets.UTF_8),
                overwrite = true,
                displayPath = path,
                mode = "600",
                root = workspaceDir,
            )
        }
        return path
    }

    /** 删 env 临时文件（兜底清理），删不到也无妨。 */
    private fun deleteRemoteEnvFile(connection: SshConnection, path: String) {
        runCatching { connection.sftp { it.rm(path.sftpQuote()) } }
    }

    /** SFTP 习惯写法 `/C:/Users/x` → `C:\Users\x`；UNC 保留前导 `\\`；空串原样。 */
    internal fun toWindowsDir(dir: String): String =
        dir.trim().removePrefix("/").replace('/', '\\')
            .let { if (it.startsWith("\\\\")) it.trimEnd('\\') else it.trim('\\') }

    /**
     * Windows 交互终端启动命令。
     *
     * ⚠ **不能经 `cmd /c … && (…) || (…)` 中转**：分配 PTY 时 sshd 把命令交给**当前默认 shell**
     * 解析，而 Windows 上 sshd 的 DefaultShell 常是 pwsh —— 裸 cmd 语法里的 `(`/`&` 会被当
     * PowerShell 表达式 → `ParserError: 表达式中缺少右括号`，交互终端无法启动。
     * 加双引号也救不了：PTY 路径下引号同样由默认 shell 预处理。
     *
     * 所以只发「exe + 参数」形式（无 `()&|>` 任何运算符），任何默认 shell 都只当普通命令执行；
     * 切目录放进 EncodedCommand 的脚本里，不依赖 shell 语法。
     *
     * @param exe 目标解释器，默认 pwsh（Windows Server / Win10+ 可装）；只有 powershell 5.1
     *   的机器可传 "powershell"（同样支持 -EncodedCommand）。
     */
    internal fun windowsShellCommand(dir: String, exe: String = "pwsh"): String {
        val winDir = toWindowsDir(dir)
        val script = buildString {
            append("[Console]::OutputEncoding=[Text.Encoding]::UTF8")
            if (winDir.isNotBlank()) {
                append("; Set-Location -LiteralPath '").append(winDir.replace("'", "''")).append("'")
            }
        }
        val enc = java.util.Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        return "$exe -NoLogo -NoProfile -NoExit -EncodedCommand $enc"
    }

    /** 打开交互式终端: 在工作目录下启动用户的登录 shell */
    fun openShell(columns: Int, rows: Int): SshShell =
        pool.openShell(id, config) { connection, onClose ->
            connection.ensureDir(workspaceDir)
            // POSIX：外层交给探测到的 shell 解析，再 exec 用户的登录 shell（$SHELL 缺失时退回探测结果）
            val remoteCommand = if (isWindows) windowsShellCommand(workspaceDir) else {
                listOf(
                    connection.shell,
                    "-c",
                    "cd -- \"\$1\"; exec \"\${SHELL:-\$0}\" -l",
                    connection.shell,
                    workspaceDir,
                ).joinToString(" ") { it.shellQuote() }
            }
            connection.openShell(remoteCommand, columns, rows, onClose)
        }

    /** 文件区操作前确保远程工作目录存在, 和本地工作区自动创建目录的行为一致 */
    private fun <T> withSftp(area: WorkspaceStorageArea, retry: Boolean, block: (ChannelSftp) -> T): T =
        pool.use(id, config, retry) { connection ->
            if (area == WorkspaceStorageArea.FILES) connection.ensureDir(workspaceDir)
            connection.sftp(block)
        }

    /** 粗判二进制：含 NUL 字节，或按 UTF-8 解码后大量字符无法还原。 */
    @Suppress("MagicNumber")
    private fun ByteArray.hasBinaryContent(): Boolean {
        if (isEmpty()) return false
        val probe = if (size > 8 * 1024) copyOfRange(0, 8 * 1024) else this
        if (probe.any { it == 0.toByte() }) return true
        val decoded = probe.toString(Charsets.UTF_8)
        val replacement = decoded.count { it == '\uFFFD' }
        return replacement > 0 && replacement * 10 > decoded.length
    }

    /**
     * 递归目录树, [path] 为环境内绝对路径; 返回形态与本地 Rootfs 的目录树一致
     * (path 相对起始目录、目录优先按名排序、条目数受 maxListEntries 限制)。
     */
    fun folderTree(path: String, maxDepth: Int): WorkspaceTreeResult {
        val (area, relative) = areaOfAbsolute(path)
        val start = resolve(area, relative)
        return withSftp(area, retry = true) { sftp ->
            if (area != WorkspaceStorageArea.LINUX) {
                sftp.requireWithinRoot(areaRoot(area), start, path)
            }
            require(sftp.requireStat(start, path).isDir) { "Path is not a directory: $path" }
            sftp.collectTree(start, maxDepth, area)
        }
    }

    /**
     * 逐层（广度优先）收集目录树。深度优先会让某个深层子树吃满 maxListEntries，
     * 把同层的其它条目（尤其顶层文件）整个挤掉。
     */
    private fun ChannelSftp.collectTree(
        start: String,
        maxDepth: Int,
        area: WorkspaceStorageArea,
    ): WorkspaceTreeResult {
        val entries = mutableListOf<WorkspaceTreeEntry>()
        var frontier = listOf(start to 1)
        var truncated = false
        while (frontier.isNotEmpty() && !truncated) {
            val next = mutableListOf<Pair<String, Int>>()
            for ((dir, depth) in frontier) {
                if (depth > maxDepth) {
                    truncated = true
                    break
                }
                truncated = appendLevel(dir, depth, start, entries, next, area)
                if (truncated) break
            }
            frontier = next
        }
        return WorkspaceTreeResult(entries = entries, truncated = truncated)
    }

    /** 列出一层并追加到 [entries]，可继续下探的目录写进 [next]；返回是否因条目上限截断。 */
    private fun ChannelSftp.appendLevel(
        dir: String,
        depth: Int,
        start: String,
        entries: MutableList<WorkspaceTreeEntry>,
        next: MutableList<Pair<String, Int>>,
        area: WorkspaceStorageArea,
    ): Boolean {
        // Each entered directory is re-checked: a link swapped in after the
        // parent listing must not take the walk outside the area root.
        if (area != WorkspaceStorageArea.LINUX) {
            requireWithinRoot(areaRoot(area), dir, dir)
        }
        for (child in listLevel(dir, depth, start)) {
            if (entries.size >= workspaceConfig.maxListEntries) return true
            entries += child.entry
            if (child.expandable) next += start.joinChild(child.entry.path) to depth + 1
        }
        return false
    }

    private fun ChannelSftp.listLevel(dir: String, depth: Int, start: String): List<TreeChild> =
        scanDirectory(dir, workspaceConfig.maxListEntries + 1).entries
            .map { lsEntry ->
                val entry = treeEntry(start, dir.joinChild(lsEntry.filename), lsEntry.filename, lsEntry.attrs, depth)
                TreeChild(entry, expandable = entry.isDirectory && !lsEntry.attrs.isLink)
            }
            .sortedWith(
                compareBy<TreeChild> { !it.entry.isDirectory }.thenBy { it.entry.name.lowercase() },
            )

    private fun ChannelSftp.treeEntry(
        start: String,
        absolute: String,
        name: String,
        attrs: SftpATTRS,
        depth: Int,
    ): WorkspaceTreeEntry {
        // 软链跟随一次 stat：显示目标的大小与类型，避免把链接本身的
        // 长度当成文件大小，也避免指向目录的链接被当成文件。
        val target = if (attrs.isLink) statOrNull(absolute) else null
        val isDirectory = attrs.isDir || target?.isDir == true
        val sizeBytes = when {
            attrs.isReg -> attrs.size
            target?.isReg == true -> target.size
            else -> 0L
        }
        return WorkspaceTreeEntry(
            path = absolute.removePrefix(start).trimStart('/'),
            name = name,
            isDirectory = isDirectory,
            sizeBytes = sizeBytes,
            depth = depth,
            isSymlink = attrs.isLink,
            // readlink 经 isUnique 做 glob 展开，路径里的 * ? [ ] 须先 sftpQuote；
            // 老服务端不支持 readlink 时返回空，不阻塞整棵树
            linkTarget = if (attrs.isLink) runCatching { readlink(absolute.sftpQuote()) }.getOrNull() else null,
        )
    }

    private data class TreeChild(val entry: WorkspaceTreeEntry, val expandable: Boolean)

    private fun areaRoot(area: WorkspaceStorageArea): String = when (area) {
        WorkspaceStorageArea.FILES -> workspaceDir
        WorkspaceStorageArea.LINUX -> "/"
    }

    private fun resolve(area: WorkspaceStorageArea, path: String): String {
        val root = areaRoot(area)
        val relative = path.replace('\\', '/').trim().trimStart('/')
        val resolved = normalizeAbsolute(if (relative.isEmpty()) root else "$root/$relative")
        require(root == "/" || resolved == root || resolved.startsWith("$root/")) {
            "Path escapes workspace root: $path"
        }
        return resolved
    }

    private fun relativePath(area: WorkspaceStorageArea, path: String): String =
        path.removePrefix(areaRoot(area)).trimStart('/')

    /** 环境内绝对路径落在哪个存储区, 以及相对该存储区根的路径 */
    private fun areaOfAbsolute(path: String): Pair<WorkspaceStorageArea, String> {
        val normalized = normalizeAbsolute(path)
        return if (normalized == workspaceDir || normalized.startsWith("$workspaceDir/")) {
            WorkspaceStorageArea.FILES to normalized.removePrefix(workspaceDir).trimStart('/')
        } else {
            WorkspaceStorageArea.LINUX to normalized.trimStart('/')
        }
    }

    private fun relocateByShell(
        area: WorkspaceStorageArea,
        source: String,
        target: String,
        overwrite: Boolean,
        copy: Boolean,
    ): WorkspaceFileEntry = pool.withWorkspaceMutationLock(id) {
        require(source.isNotBlank() && source != ".") { "Refusing to move workspace root" }
        val src = resolve(area, source)
        val dst = resolve(area, target)
        relocateGuardError(src, dst, areaRoot(area))?.let { error ->
            throw IllegalArgumentException(error)
        }
        // shell 的 rm -rf/mv/cp -a 会跟随父目录软链，只做字面规范化的 resolve() 看不到；
        // 先用 realpath 展开源与目标父目录的实际位置，越界即拒绝。只校验父目录：
        // 移动/复制的最终分量本身是软链时，mv/cp -a 只搬链接本身，不跟随。
        withSftp(area, retry = true) { sftp ->
            sftp.requireWithinRoot(areaRoot(area), src.parentPath(), source)
            sftp.requireWithinRoot(areaRoot(area), dst.parentPath(), target)
        }
        val result = runShell(
            if (isWindows) {
                val transfer = if (copy) "cp -a" else "mv -f"
                """
                [ -e ${src.shellQuote()} ] || { printf '%s\n' ${"Source does not exist: $source".shellQuote()} >&2; exit 1; }
                if [ -e ${dst.shellQuote()} ]; then
                  ${if (overwrite) "rm -rf -- ${dst.shellQuote()}" else "printf '%s\n' ${"Target already exists: $target".shellQuote()} >&2; exit 1"}
                fi
                mkdir -p -- ${'$'}(dirname -- ${dst.shellQuote()}) || exit 1
                $transfer -- ${src.shellQuote()} ${dst.shellQuote()} || exit 1
                ${statEntryCommand(dst)}
                """.trimIndent()
            } else {
                buildRelocateCommand(src, dst, overwrite, copy, source, target)
            },
            // 大目录 cp -a 在 30 秒前台超时内跑不完，超时杀掉后会留半截目标；
            // 复制给更长的超时，移动（同文件系统内改名）仍用默认超时。
            timeoutMillis = if (copy) RELOCATE_COPY_TIMEOUT_MS else WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
            action = if (copy) "Copy" else "Move",
        )
        parseSingleEntry(result.stdout, if (copy) "Copy" else "Move").let {
            it.copy(path = relativePath(area, dst), name = dst.fileName())
        }
    }

    /**
     * stat 输出解析失败时，`single()` 的裸报错（"List is empty" /
     * "Collection has more than one element"）看不出是元数据解析失败；
     * 包一层动作名并附原始输出片段。只改报错文案，不改解析逻辑本身。
     */
    private fun parseSingleEntry(output: String, action: String): WorkspaceFileEntry =
        try {
            output.parseShellEntries().single()
        } catch (error: Exception) {
            val snippet = output.replace('\u0000', ' ').trim().take(200)
            AppLogger.e(TAG, "parseSingleEntry failed: $action", error)
            throw IllegalStateException(
                "$action failed: could not parse file metadata from shell output " +
                    "(${error.message}); output was: \"$snippet\"",
                error,
            )
        }

    private fun runShell(command: String, timeoutMillis: Long, action: String): WorkspaceCommandResult {
        val result = executeCommand(command, cwd = "", timeoutMillis, stdin = null)
        if (result.timedOut) {
            error(
                "$action timed out after ${timeoutMillis / 1000} seconds; " +
                    "the target may have been left partially copied or moved",
            )
        }
        if (result.exitCode != 0) {
            val message = result.stderr.ifBlank { result.stdout }.trim()
            error(if (message.isBlank()) "Command failed with exit code ${result.exitCode}" else message)
        }
        if (result.truncated) error("Command output is too large")
        return result
    }

    companion object {
        private const val TAG = "SshWorkspaceBackend"

        /** 权限串会拼进远程命令, 先限定成 3-4 位八进制 */
        private val OCTAL_MODE = Regex("^[0-7]{3,4}$")

        /** 远程大目录复制的前台超时：30 秒默认值对大目录太短，超时后会留半截目标。 */
        private const val RELOCATE_COPY_TIMEOUT_MS = 10 * 60 * 1000L

        /** 不需要连接即可得到的目录约定, 供界面展示路径使用 */
        fun layoutOf(remoteDir: String): WorkspaceLayout {
            val workspaceDir = normalizeAbsolute(remoteDir)
            return WorkspaceLayout(
                workspaceDir = workspaceDir,
                writableRoots = listOf(workspaceDir, "/tmp"),
            )
        }
    }

    private fun ChannelSftp.requireStat(path: String, displayPath: String): SftpATTRS =
        try {
            statOrNull(path)
        } catch (e: SftpException) {
            throw e.wrap(displayPath)
        } ?: throw IllegalArgumentException("Path does not exist: $displayPath")

    private fun ChannelSftp.requireFile(
        path: String,
        displayPath: String,
        area: WorkspaceStorageArea? = null,
    ): SftpATTRS {
        // 用 lstat：目标是软链时拒绝读穿；写侧（writeSftpBytes）同口径。
        val linkAttrs = lstatOrNull(path)
            ?: throw IllegalArgumentException("File does not exist: $displayPath")
        require(!linkAttrs.isLink) { "Refusing to read through symbolic link: $displayPath" }
        val attrs = try {
            statOrNull(path)
        } catch (e: SftpException) {
            throw e.wrap(displayPath)
        } ?: throw IllegalArgumentException("File does not exist: $displayPath")
        require(attrs.isReg) { "Path is not a file: $displayPath" }
        // 父目录分量里的软链 lstat 看不到：用 realpath 展开后比对根目录，越界即拒绝。
        if (area != null) requireWithinRoot(areaRoot(area), path, displayPath)
        return attrs
    }

    private fun ChannelSftp.export(
        path: String,
        displayPath: String,
        outputStream: OutputStream,
        area: WorkspaceStorageArea? = null,
    ) {
        val expected = requireFile(path, displayPath, area).size
        require(expected <= workspaceConfig.maxExportBytes) {
            "File is too large to export: $expected bytes (limit ${workspaceConfig.maxExportBytes} bytes)"
        }
        val counting = CountingOutputStream(outputStream, workspaceConfig.maxExportBytes)
        counting.use { get(path.sftpQuote(), it) }
        require(counting.total == expected) {
            "Export size mismatch for $displayPath: expected $expected bytes, received ${counting.total}"
        }
    }

    private fun ChannelSftp.writeSftpBytes(
        path: String,
        bytes: ByteArray,
        overwrite: Boolean,
        displayPath: String,
        mode: String? = null,
        area: WorkspaceStorageArea? = null,
        root: String? = null,
        windowsAcl: ((String, String) -> Unit)? = null,
    ): SftpATTRS {
        // Windows 上 POSIX mode 以 icacls ACL 落实（windowsAcl 回调）；
        // 没有回调时仍在任何远端变更之前拒绝，不虚报保护。
        if (windowsAcl == null) requireSftpModeSupported(mode, isWindows, displayPath)
        // 用 lstat：目标是软链时拒绝写穿，只写链接本身指向的远端文件是越权
        val existing = lstatOrNull(path)
        require(existing == null || overwrite) { "File already exists: $displayPath" }
        require(existing == null || !existing.isDir) { "Path is not a file: $displayPath" }
        require(existing?.isLink != true) { "Refusing to write through symbolic link: $displayPath" }
        // 父目录分量里的软链 lstat 看不到：用 realpath 展开后比对根目录，越界即拒绝。
        // 目标不存在时取父目录展开（逐级上溯到存在的祖先）。
        val boundaryRoot = root ?: area?.let { areaRoot(it) }
        val safePath = boundaryRoot?.let { requireWithinRoot(it, path, displayPath) } ?: path
        mkdirs(safePath.parentPath())
        if (boundaryRoot != null) requireWithinRoot(boundaryRoot, safePath.parentPath(), displayPath)
        val effectiveMode = mode
        // 同目录临时文件先按请求设置并验证权限，再写敏感内容，最后原子改名到位。
        val temp = safePath.parentPath().joinChild(".${safePath.fileName()}.tmp-${java.util.UUID.randomUUID()}")
        try {
            if (boundaryRoot != null) requireWithinRoot(boundaryRoot, temp, displayPath)
            if (effectiveMode == null) {
                put(ByteArrayInputStream(bytes), temp.sftpQuote(), ChannelSftp.OVERWRITE)
            } else {
                // Create only an empty file with the server's default mode, then protect and verify it
                // before any sensitive bytes are sent. JSch reopens the path for APPEND with CREAT;
                // concurrent replacement between checks is not atomic in path-based SFTP.
                put(ByteArrayInputStream(byteArrayOf()), temp.sftpQuote(), ChannelSftp.OVERWRITE)
                if (isWindows && windowsAcl != null) {
                    // 先收紧空临时文件 ACL 再写内容；改名后 ACL 保留。
                    windowsAcl(temp, effectiveMode)
                    put(ByteArrayInputStream(bytes), temp.sftpQuote(), ChannelSftp.APPEND)
                } else {
                    setTemporaryFileMode(temp, effectiveMode, boundaryRoot, displayPath)
                    put(ByteArrayInputStream(bytes), temp.sftpQuote(), ChannelSftp.APPEND)
                    requireTemporaryFileMode(temp, effectiveMode, boundaryRoot, displayPath)
                }
            }
            if (boundaryRoot != null) requireWithinRoot(boundaryRoot, safePath, displayPath)
            rename(temp.sftpQuote(), safePath.sftpQuote())
        } catch (e: Exception) {
            runCatching { removeTemporaryFile(temp, boundaryRoot, displayPath) }
            AppLogger.e(TAG, "writeAtomic failed: $displayPath", e)
            throw e
        }
        val attributes = requireStat(safePath, displayPath)
        // Windows 的 SFTP 权限位是合成值，保护由 icacls 结果保证，不核 mode。
        if (effectiveMode != null && !isWindows) {
            requireSftpFileMode(attributes.permissions, effectiveMode)
        }
        return attributes
    }

    private fun ChannelSftp.resolveConflict(path: String): String {
        val parent = path.parentPath()
        val name = path.fileName()
        // 点文件（如 .gitignore）的 stem 为空时不能用 "$stem ($n)$ext"，
        // 否则会产出首字符是空格的名字；此时把整个文件名当 stem 用。
        val stem = name.substringBeforeLast('.', name).ifBlank { name }
        val ext =
            if (stem == name) {
                ""
            } else {
                name.substringAfterLast('.', "").let { if (it.isNotEmpty()) ".$it" else "" }
            }
        var n = 1
        var candidate: String
        do {
            candidate = parent.joinChild("$stem ($n)$ext")
            n++
        } while (statOrNull(candidate) != null)
        return candidate
    }

    private fun ChannelSftp.deleteRecursively(dir: String, root: String, displayPath: String) {
        requireWithinRoot(root, dir, displayPath)
        ls(dir.sftpQuote())
            .filter { it.filename != "." && it.filename != ".." }
            .forEach { entry ->
                val child = dir.joinChild(entry.filename)
                if (entry.attrs.isDir && !entry.attrs.isLink) {
                    deleteRecursively(child, root, displayPath)
                } else {
                    requireWithinRoot(root, child.parentPath(), displayPath)
                    rm(child.sftpQuote())
                }
            }
        requireWithinRoot(root, dir.parentPath(), displayPath)
        rmdir(dir.sftpQuote())
    }

    private fun SftpATTRS.toWorkspaceEntry(path: String, name: String, isDirectory: Boolean = isDir, isSymlink: Boolean = isLink) = WorkspaceFileEntry(
        path = path,
        name = name,
        isDirectory = isDirectory,
        sizeBytes = if (isReg) size else 0L,
        // SFTP v3 的 mtime 是无符号 32 位秒数
        updatedAt = (mTime.toLong() and 0xFFFFFFFFL) * 1_000L,
        // ls 返回的是 lstat 语义的属性，isLink 即为该条目本身是否软链，无需额外往返
        isSymlink = isSymlink,
    )

    private fun SftpException.wrap(displayPath: String): IOException = when (id) {
        ChannelSftp.SSH_FX_PERMISSION_DENIED -> IOException("Permission denied: $displayPath", this)
        else -> IOException("SFTP error on $displayPath: $message", this)
    }
}

/** chmod then lstat a temporary file before writing sensitive bytes; failures are closed. */
@Suppress("TooGenericExceptionCaught") // Wrap SFTP transport and validation failures in one fail-closed permission error.
private fun ChannelSftp.setTemporaryFileMode(path: String, mode: String, root: String?, displayPath: String) {
    try {
        if (root != null) requireWithinRoot(root, path, displayPath)
        chmod(mode.toInt(8), path.sftpQuote())
        requireTemporaryFileMode(path, mode, root, displayPath)
    } catch (e: Exception) {
        AppLogger.e("SshWorkspaceBackend", "Failed to set permissions $mode for $displayPath", e)
        throw IllegalStateException(
            "Failed to set permissions $mode for $displayPath: ${e.message}",
            e,
        )
    }
}

private fun ChannelSftp.requireTemporaryFileMode(path: String, mode: String, root: String?, displayPath: String) {
    if (root != null) requireWithinRoot(root, path, displayPath)
    val attributes = lstatOrNull(path)
        ?: throw IllegalStateException("Temporary file disappeared while setting permissions: $displayPath")
    requireSftpFileMode(attributes.permissions, mode)
}

/**
 * 校验 [path] 经软链解析后的实际位置仍在 [root] 内，并返回该真实路径供后续操作使用。
 * SFTP realpath 会解析父目录链接；路径不存在时逐级上溯到存在的祖先，再拼回剩余分量。
 */
private fun ChannelSftp.requireWithinRoot(root: String, path: String, displayPath: String): String {
    val canonicalRoot = canonicalize(root)
        ?: throw IOException("Cannot resolve workspace root: $root")
    val canonical = canonicalize(path)
        ?: throw IOException("Cannot resolve path: $displayPath")
    require(isSameOrChildPath(canonicalRoot, canonical)) {
        "Path escapes workspace root through a symbolic link: $displayPath"
    }
    return canonical
}

/**
 * 已命中免审批写根时，按 SFTP realpath 结果重新选实际目的根（父目录软链可能把路径指到
 * 另一个免审批根）；未命中写根的路径返回 null，仍交上层审批。放在类外是为了不把
 * SshWorkspaceBackend 撑过 detekt 的 LargeClass 阈值。
 */
private fun ChannelSftp.resolveBoundaryRoot(
    path: String,
    requestedRoot: String?,
    layout: WorkspaceLayout,
    displayPath: String,
): String? =
    if (requestedRoot == null) {
        null
    } else {
        findWritableRootForResolvedAbsolutePath(path, layout)
            ?: throw IOException("Path resolves outside no-prompt writable roots: $displayPath")
    }

/** 按 SFTP 实际路径解析结果，选择最长匹配的免审批写根；审批根同样按最长路径优先。 */
private fun ChannelSftp.findWritableRootForResolvedAbsolutePath(
    path: String,
    layout: WorkspaceLayout,
): String? {
    val canonicalPath = canonicalize(path)
        ?: throw IOException("Cannot resolve workspace write path: $path")
    val canonicalWritableRoots = layout.writableRoots.map { root ->
        canonicalize(normalizeAbsolute(root))
            ?: throw IOException("Cannot resolve writable root: $root")
    }
    val canonicalApprovalRoots = layout.approvalRoots.map { root ->
        canonicalize(normalizeAbsolute(root))
            ?: throw IOException("Cannot resolve approval root: $root")
    }
    return findWritableRootForResolvedAbsolutePath(
        canonicalPath,
        canonicalWritableRoots,
        canonicalApprovalRoots,
    )
}

/** 清理同目录临时文件前再校验父目录，避免失败路径的清理请求穿过已替换的父软链。 */
private fun ChannelSftp.removeTemporaryFile(path: String, root: String?, displayPath: String) {
    if (root != null) requireWithinRoot(root, path, displayPath)
    rm(path.sftpQuote())
}

/** realpath 展开路径；不存在的分量逐级上溯到存在的祖先，展开后再把剩余分量拼回。 */
private fun ChannelSftp.canonicalize(path: String): String? {
    var current = path
    val suffix = ArrayDeque<String>()
    while (true) {
        val resolved = try {
            realpath(current)
        } catch (e: SftpException) {
            if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e
            null
        }
        if (resolved != null) {
            var result = resolved
            while (suffix.isNotEmpty()) result += "/" + suffix.removeFirst()
            return normalizeAbsolute(result)
        }
        val parent = current.parentPath()
        if (parent == current) return null
        suffix.addFirst(current.fileName())
        current = parent
    }
}

/** 按字面规范化绝对路径: 去掉 . 和多余的 /, 解析 .., 不跟随软链 */
internal fun normalizeAbsolute(path: String): String = normalizeWorkspacePath(path.replace('\\', '/').trim())

/** 返回绝对路径命中的最具体免审批写根；其他路径仍由上层审批决定是否允许写入。 */
internal fun findWritableRootForAbsolutePath(path: String, writableRoots: List<String>): String? {
    val normalizedPath = normalizeAbsolute(path)
    return writableRoots.asSequence()
        .map(::normalizeAbsolute)
        .filter { isSameOrChildPath(it, normalizedPath) }
        .maxByOrNull { it.length }
}

/** Writable/approval roots supplied here are already canonicalized in the remote filesystem view. */
internal fun findWritableRootForResolvedAbsolutePath(
    canonicalPath: String,
    canonicalWritableRoots: List<String>,
    canonicalApprovalRoots: List<String> = emptyList(),
): String? {
    val writableRoot = findWritableRootForAbsolutePath(canonicalPath, canonicalWritableRoots) ?: return null
    val approvalRoot = findWritableRootForAbsolutePath(canonicalPath, canonicalApprovalRoots)
    return if (approvalRoot == null || normalizeAbsolute(writableRoot).length > normalizeAbsolute(approvalRoot).length) {
        writableRoot
    } else {
        null
    }
}

/** 两个已规范化绝对路径之间的根/后代判断，避免 `/tmp2` 被误认作 `/tmp` 的子路径。 */
internal fun isSameOrChildPath(root: String, path: String): Boolean =
    root == "/" || path == root || path.startsWith("$root/")

/** 不跟随软链的 stat：不存在返回 null，其他错误照常抛出 */
internal fun ChannelSftp.lstatOrNull(path: String): SftpATTRS? =
    try {
        lstat(path.sftpQuote())
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

/** 限流输出流：累计超过 [maxBytes] 即抛错，避免无上限读入撑满内存。 */
private class BoundedOutputStream(
    private val out: OutputStream,
    private val maxBytes: Long,
) : OutputStream() {
    private var total = 0L

    override fun write(b: Int) {
        total++
        require(total <= maxBytes) {
            "File is too large to read: more than $maxBytes bytes. " +
                "Read it in parts (start_line/end_line), or narrow it down with grep, " +
                "or use shell head/tail to inspect a slice."
        }
        out.write(b)
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        total += length
        require(total <= maxBytes) {
            "File is too large to read: more than $maxBytes bytes. " +
                "Read it in parts (start_line/end_line), or narrow it down with grep, " +
                "or use shell head/tail to inspect a slice."
        }
        out.write(buffer, offset, length)
    }

    override fun flush() = out.flush()
}

/** 限流输入流：累计超过 [maxBytes] 即抛错，避免无上限导入撑满远端磁盘 */
private class CountingInputStream(
    private val input: InputStream,
    private val maxBytes: Long,
) : InputStream() {
    private var total = 0L

    override fun read(): Int {
        val byte = input.read()
        if (byte >= 0) {
            total++
            require(total <= maxBytes) { "File is too large to import: more than $maxBytes bytes" }
        }
        return byte
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = input.read(buffer, offset, length)
        if (read > 0) {
            total += read
            require(total <= maxBytes) { "File is too large to import: more than $maxBytes bytes" }
        }
        return read
    }

    override fun close() = input.close()
}

private fun String.joinChild(name: String): String = if (this == "/") "/$name" else "$this/$name"

private fun String.parentPath(): String = substringBeforeLast('/').ifEmpty { "/" }

private fun String.fileName(): String = substringAfterLast('/').ifEmpty { "/" }

/** 远程 env 临时文件名（工作区内隐藏文件，0600，命令结束后删除）。 */
internal fun remoteEnvFileName(): String = ".rikkahub-env-${System.nanoTime()}"

/**
 * 渲染远程 env 文件内容：`KEY='value'` 行（单引号转义），供远端 shell `set -a; . file` 读入。
 * 与 [buildEnvAssignments] 同口径（非法键丢弃、值去 NUL），只是值多一层 shell 单引号，
 * 因为文件是被 source 而不是被当作 execve 参数。
 */
internal fun buildEnvFileContent(env: Map<String, String>): String =
    buildEnvAssignments(env).joinToString("\n") { assignment ->
        val key = assignment.substringBefore('=')
        val value = assignment.substringAfter('=', "")
        "$key=${value.shellQuote()}"
    }

/**
 * 远端 POSIX 命令（纯函数，供单测断言 env 值不出现在命令行里）。
 *
 * env 为空时保持旧形态（`env CI=true ... shell -c 'cd -- "$1" && eval "$2"'`）；
 * env 非空时 [envFile] 为已上传的 0600 临时文件路径，命令改为
 * `shell -c 'trap ... EXIT/INT/TERM/HUP; set -a; . "$1"; set +a; cd -- "$2" && eval "$3"'`，
 * env 值只进文件、不进命令行（同台机器的其他用户 ps 不可见）。
 * trap 在 shell 退出或收到 INT/TERM/HUP 时删文件（非交互 sh 收 SIGHUP 不跑 EXIT trap，
 * 调用方另有 SFTP 兜底删除。
 */
internal fun buildRemotePosixCommand(
    shell: String,
    workingDir: String,
    command: String,
    envFile: String?,
): String {
    return if (envFile == null) {
        (
            listOf(
                "env",
                "CI=true",
                "NO_COLOR=1",
                "PAGER=cat",
            ) + listOf(
                shell,
                "-c",
                "cd -- \"\$1\" && eval \"\$2\"",
                "rikkahub",
                workingDir,
                command,
            )
        ).joinToString(" ") { it.shellQuote() }
    } else {
        (
            listOf(
                shell,
                "-c",
                // trap 覆盖 EXIT/INT/TERM/HUP：异常终止（app 被杀/断连）时远端
                // shell 收 SIGHUP，非交互 sh 的 EXIT trap 不执行，含密文件残留远端。
                // 信号分支显式 exit，避免 trap 处理后 shell 继续跑剩余命令。
                "trap 'rm -f -- \"\$1\"' EXIT; " +
                    "trap 'rm -f -- \"\$1\"; exit 130' INT; " +
                    "trap 'rm -f -- \"\$1\"; exit 143' TERM; " +
                    "trap 'rm -f -- \"\$1\"; exit 129' HUP; " +
                    "set -a; . \"\$1\"; set +a; cd -- \"\$2\" && eval \"\$3\"",
                "rikkahub",
                envFile,
                workingDir,
                command,
            )
        ).joinToString(" ") { it.shellQuote() }
    }
}


/**
 * A Windows remote has no POSIX permission bits (SFTP reports synthetic
 * values, chmod is ineffective, and inherited NTFS ACLs cannot be verified
 * over SFTP), so a write that requests a mode is refused before any bytes
 * are sent instead of reporting protection that was never applied. Writes
 * without a mode are unaffected.
 */
internal const val WINDOWS_ACL_TIMEOUT_MS = 30_000L

/**
 * icacls 命令：去继承，只授当前用户与 SYSTEM/Administrators 完全控制；
 * mode 的组/其他读位映射为 Users:R、写位映射为 Users:M（600 即仅属主）。
 * 路径单引号包裹，内嵌单引号按 PowerShell 规则双写。
 */
internal fun buildWindowsAclCommand(windowsPath: String, mode: String): String {
    val bits = mode.toInt(8)
    val grants = mutableListOf(
        "\"\$env:USERNAME`:F\"",
        "\"SYSTEM:F\"",
        "\"Administrators:F\"",
    )
    if (bits and 0b000_010_010 != 0) grants += "\"Users:M\""
    else if (bits and 0b000_100_100 != 0) grants += "\"Users:R\""
    val quoted = windowsPath.replace("'", "''")
    return "icacls '$quoted' /inheritance:r " +
        grants.joinToString(" ") { "/grant:r $it" } +
        "; exit \$LASTEXITCODE"
}

internal fun requireSftpModeSupported(mode: String?, isWindows: Boolean, displayPath: String) {
    if (mode != null && isWindows) {
        throw IllegalStateException(
            "Cannot enforce file mode $mode on a Windows SSH remote " +
                "(NTFS ACL inheritance cannot be verified over SFTP); " +
                "refusing to write $displayPath. Use a POSIX workspace for " +
                "mode-protected files, or check the target directory ACL manually.",
        )
    }
}

/** Verifies the SFTP-reported permission bits, excluding the file-type bits. */
internal fun requireSftpFileMode(actualPermissions: Int, expectedMode: String) {
    val actualMode = actualPermissions and 0x0FFF
    val expectedBits = expectedMode.toInt(8)
    if (actualMode != expectedBits) {
        throw IllegalStateException(
            "Remote file mode ${actualMode.toString(8)} does not match requested mode $expectedMode",
        )
    }
}


/**
 * Relocate guard: source and target must differ, neither may contain the
 * other (copying a/b onto a would delete the source when the target is
 * replaced), and the target may not be the area root itself.
 */
internal fun relocateGuardError(src: String, dst: String, root: String): String? = when {
    src == dst -> "Source and target are the same path: $dst"
    dst == root -> "Refusing to relocate onto the workspace root: $dst"
    dst.startsWith(src.trimEnd('/') + "/") ->
        "Refusing to relocate '$src' into its own subtree: $dst"
    src.startsWith(dst.trimEnd('/') + "/") ->
        "Refusing to relocate '$src' onto its own ancestor: $dst"
    else -> null
}

/**
 * Staged relocate: copy/move into a same-directory staging path first, then
 * swap it into place, keeping the previous target as a backup until the swap
 * succeeds. A transfer failure therefore loses neither source nor target.
 */
internal fun buildRelocateCommand(
    src: String,
    dst: String,
    overwrite: Boolean,
    copy: Boolean,
    sourceDisplay: String,
    targetDisplay: String,
): String {
    val transfer = if (copy) "cp -a" else "mv -f"
    val existsError = "Target already exists: $targetDisplay".shellQuote()
    val missingError = "Source does not exist: $sourceDisplay".shellQuote()
    return """
        [ -e ${src.shellQuote()} ] || [ -L ${src.shellQuote()} ] || { printf '%s\n' $missingError >&2; exit 1; }
        if { [ -e ${dst.shellQuote()} ] || [ -L ${dst.shellQuote()} ]; } && [ "${if (overwrite) "1" else "0"}" != "1" ]; then
          printf '%s\n' $existsError >&2; exit 1
        fi
        mkdir -p -- ${'$'}(dirname -- ${dst.shellQuote()}) || exit 1
        STAGE=${dst.shellQuote()}".rikkahub-stage-${'$'}${'$'}-${'$'}RANDOM"
        BACKUP=${dst.shellQuote()}".rikkahub-backup-${'$'}${'$'}-${'$'}RANDOM"
        while [ -e "${'$'}STAGE" ] || [ -L "${'$'}STAGE" ]; do STAGE="${'$'}STAGE-x"; done
        while [ -e "${'$'}BACKUP" ] || [ -L "${'$'}BACKUP" ]; do BACKUP="${'$'}BACKUP-x"; done
        if ! $transfer -- ${src.shellQuote()} "${'$'}STAGE"; then
          rm -rf -- "${'$'}STAGE"
          exit 1
        fi
        if [ -e ${dst.shellQuote()} ] || [ -L ${dst.shellQuote()} ]; then
          if ! mv -f -- ${dst.shellQuote()} "${'$'}BACKUP"; then
            ${if (copy) "rm -rf -- \"\${'$'}STAGE\"" else "mv -f -- \"\${'$'}STAGE\" ${src.shellQuote()} 2>/dev/null || true"}
            exit 1
          fi
          if ! mv -f -- "${'$'}STAGE" ${dst.shellQuote()}; then
            mv -f -- "${'$'}BACKUP" ${dst.shellQuote()} 2>/dev/null || true
            ${if (copy) "rm -rf -- \"\${'$'}STAGE\"" else "mv -f -- \"\${'$'}STAGE\" ${src.shellQuote()} 2>/dev/null || true"}
            exit 1
          fi
          rm -rf -- "${'$'}BACKUP"
        else
          if ! mv -f -- "${'$'}STAGE" ${dst.shellQuote()}; then
            ${if (copy) "rm -rf -- \"\${'$'}STAGE\"" else "mv -f -- \"\${'$'}STAGE\" ${src.shellQuote()} 2>/dev/null || true"}
            exit 1
          fi
        fi
        ${statEntryCommand(dst)}
    """.trimIndent()
}

/** Directory scan result: bounded stored entries plus the exact total count. */
internal data class DirectoryScan(
    val entries: List<ChannelSftp.LsEntry>,
    val total: Int,
)

/**
 * Stream a directory listing, storing at most [storeCap] entries while still
 * counting the rest, so a huge directory cannot exhaust memory before the
 * caller's limit applies.
 */
internal fun ChannelSftp.scanDirectory(dir: String, storeCap: Int): DirectoryScan {
    val stored = mutableListOf<ChannelSftp.LsEntry>()
    var total = 0
    ls(dir.sftpQuote(), object : ChannelSftp.LsEntrySelector {
        override fun select(entry: ChannelSftp.LsEntry): Int {
            if (entry.filename != "." && entry.filename != "..") {
                total++
                if (stored.size < storeCap) stored += entry
            }
            return ChannelSftp.LsEntrySelector.CONTINUE
        }
    })
    return DirectoryScan(stored, total)
}

/** Counting output stream with a hard cap, for bounded export. */
internal class CountingOutputStream(
    private val output: OutputStream,
    private val maxBytes: Long,
) : OutputStream() {
    var total: Long = 0
        private set

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        total += length
        // maxBytes <= 0 lifts the cap explicitly.
        require(maxBytes <= 0 || total <= maxBytes) {
            "File is too large to export: more than $maxBytes bytes"
        }
        output.write(buffer, offset, length)
    }

    override fun flush() = output.flush()
    override fun close() = output.close()
}


/** JSON env file body for Windows remotes; values never enter the command text. */
internal fun buildWindowsEnvJsonContent(env: Map<String, String>): String =
    buildEnvAssignments(env).joinToString(",", "{", "}") { assignment ->
        val key = assignment.substringBefore('=')
        val value = assignment.substringAfter('=', "")
        "\"" + jsonEscapeWorkspace(key) + "\":\"" + jsonEscapeWorkspace(value) + "\""
    }

private fun jsonEscapeWorkspace(value: String): String = buildString {
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
    }
}
