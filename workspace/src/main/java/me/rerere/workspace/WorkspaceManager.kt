package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.ArrayDeque
import me.rerere.common.log.AppLogger

/**
 * 可选挂载（开关控制，如 /sdcard）：挂载表 + 启用开关 provider + 访问留痕回调。
 * 独立成类既让 WorkspaceManager 构造参数数保持在阈值内，也为后续更多可选挂载留扩展位。
 */
data class OptionalMounts(
    val mounts: Map<String, WorkspaceBindMount>,
    val enabled: () -> Set<String>,
    val onAccess: (target: String, path: String) -> Unit = { _, _ -> },
)

private fun isSafePathSegment(segment: String): Boolean {
    if (segment.isEmpty()) return false
    if (segment == "." || segment == "..") return false
    if ('/' in segment || '\\' in segment) return false
    return true
}

/**
 * 清空目录内容但保留目录本身（含权限/粘滞位）；不跟随符号链接。
 *
 * 逐段 NOFOLLOW：任何一段是软链就停下，避免清理顺着链接删到工作区外。
 * 放在类外是为了不把 WorkspaceManager 撑过 detekt 的 LargeClass 阈值。
 */
private fun clearContentsNoFollow(root: File, vararg pathSegments: String) {
    var dir = root
    if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    for (segment in pathSegments) {
        if (!isSafePathSegment(segment)) return
        dir = File(dir, segment)
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    }
    dir.listFiles()?.forEach { deleteRecursivelyNoFollow(it) }
}

/**
 * 工作区子目录（files/linux/tmp）：根目录软链已在 WorkspaceManager.workspaceDir 拒绝，
 * 子目录本身是软链时同样拒绝——否则文件区/rootfs/临时区的全部读写会顺着
 * 链接落到工作区外，路径边界校验看到的却是区内路径。探测类入口
 * （hasRootfs/readDistroInfo）把这种情况按「没有」处理，操作类入口抛错明示。
 * 放在类外是为了不把 WorkspaceManager 撑过 detekt 的 LargeClass 阈值。
 */
private fun workspaceSubDir(workspaceDir: File, root: String, name: String): File {
    val dir = File(workspaceDir, name)
    require(!Files.isSymbolicLink(dir.toPath())) {
        "Workspace subdirectory must not be a symbolic link: $root/$name"
    }
    return dir
}

@Suppress("LongParameterList", "TooManyFunctions")
class WorkspaceManager(
    private val baseDir: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
    private val shellRunner: WorkspaceShellRunner = HostShellRunner(),
    private val bindMounts: List<WorkspaceBindMount> = emptyList(),
    // 可选挂载（如 /sdcard）：开关 provider 为同步函数（调用点在普通函数里，
    // 调用方负责让它返回最新状态，如经内存缓存桥接设置项）。
    private val optionalMounts: OptionalMounts? = null,
    // chroot 后端（root 设备）：按 backend 分派；不可用或 probe 失败时自动回退 proot 并上报原因
    private val chrootRunner: WorkspaceShellRunner? = null,
    private val backend: () -> WorkspaceShellBackend = { WorkspaceShellBackend.PROOT },
    private val dnsServers: () -> List<String> = { emptyList() },
) {
    constructor(
        baseDir: File,
        config: WorkspaceConfig = WorkspaceConfig(),
        shellRunner: WorkspaceShellRunner = HostShellRunner(),
        bindMounts: List<WorkspaceBindMount> = emptyList(),
        optionalMounts: OptionalMounts? = null,
        chrootRunner: WorkspaceShellRunner? = null,
        chrootEnabled: () -> Boolean,
        @Suppress("UNUSED_PARAMETER") legacyMarker: Boolean = true,
    ) : this(
        baseDir = baseDir,
        config = config,
        shellRunner = shellRunner,
        bindMounts = bindMounts,
        optionalMounts = optionalMounts,
        chrootRunner = chrootRunner,
        backend = {
            if (chrootEnabled()) WorkspaceShellBackend.ROOT_CHROOT else WorkspaceShellBackend.PROOT
        },
    )

    /** 单次绝对路径写入的字节上限，供绝对路径写入口复用同一口径。 */
    internal val maxWriteBytes: Long get() = config.maxWriteBytes

    private val fileSystem = WorkspaceFileSystem(config)
    private val background = WorkspaceBackgroundProcesses(
        cancelHook = { token -> listOfNotNull(chrootRunner, shellRunner).any { it.cancel(token) } },
    )
    private val chrootProbeCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val chrootProbeCachedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 最近一次 ROOT_CHROOT 自动回退到 PROOT 的原因（null = 未触发回退）。 */
    @Volatile
    var lastFallbackReason: String? = null
        internal set

    /** 最近一次回退发生的时间（毫秒），超过 [FALLBACK_RETRY_INTERVAL_MS] 后下次调用自动重试 chroot。 */
    @Volatile
    private var lastFallbackAtMillis: Long = 0L

    /** 自动回退回调（供 Repository/UI 记录日志与展示顶部状态条）。 */
    @Volatile
    var onBackendFallback: (reason: String) -> Unit = {}

    fun configuredBackend(): WorkspaceShellBackend = this.backend.invoke()

    fun effectiveBackend(root: String = "default"): WorkspaceShellBackend =
        when (configuredBackend()) {
            WorkspaceShellBackend.PROOT -> WorkspaceShellBackend.PROOT
            WorkspaceShellBackend.DISABLED -> WorkspaceShellBackend.DISABLED
            WorkspaceShellBackend.ROOT_CHROOT -> {
                // 回退粘滞只保留一段时间：过期后清除原因与探测缓存，下次调用重新探测 chroot，
                // 否则一次瞬时失败会永久粘在 proot，只能手动切后端恢复
                if (lastFallbackReason != null &&
                    System.currentTimeMillis() - lastFallbackAtMillis > FALLBACK_RETRY_INTERVAL_MS
                ) {
                    resetBackendState(root)
                }
                if (chrootRunner == null || chrootProbeCache[root] == false || lastFallbackReason != null) {
                    WorkspaceShellBackend.PROOT
                } else {
                    WorkspaceShellBackend.ROOT_CHROOT
                }
            }
        }

    fun recordFallback(reason: String) {
        lastFallbackReason = reason
        lastFallbackAtMillis = System.currentTimeMillis()
        onBackendFallback(reason)
    }

    fun resetBackendState(root: String? = null) {
        lastFallbackReason = null
        lastFallbackAtMillis = 0L
        if (root == null) {
            chrootProbeCache.clear()
            chrootProbeCachedAt.clear()
        } else {
            chrootProbeCache.remove(root)
            chrootProbeCachedAt.remove(root)
        }
    }

    /** shell 后端分派：按 backend 分派；ROOT_CHROOT 且 runner/probe 不可用时自动回退 PROOT 并上报原因。 */
    private fun runnerFor(root: String): WorkspaceShellRunner =
        when (configuredBackend()) {
            WorkspaceShellBackend.PROOT -> {
                lastFallbackReason = null
                shellRunner
            }
            WorkspaceShellBackend.DISABLED -> {
                lastFallbackReason = null
                DisabledShellRunner
            }
            WorkspaceShellBackend.ROOT_CHROOT -> resolveRootChrootRunner(root)
        }

    private fun resolveRootChrootRunner(root: String): WorkspaceShellRunner {
        val runner = chrootRunner
        if (runner == null) {
            recordFallback("runner_unavailable: chroot helper scripts missing")
            return shellRunner
        }
        // 探测失败的缓存同样只保留一段时间：过期后重新探测，避免一次失败永久粘住
        if (chrootProbeCache[root] == false) {
            val cachedAt = chrootProbeCachedAt[root] ?: 0L
            if (System.currentTimeMillis() - cachedAt <= FALLBACK_RETRY_INTERVAL_MS) {
                return shellRunner
            }
            chrootProbeCache.remove(root)
            chrootProbeCachedAt.remove(root)
            lastFallbackReason = null
        }
        val cached = chrootProbeCache[root]
        if (cached == null) {
            val probeRes = probeChroot(root)
            if (probeRes != null && !probeRes.supported) {
                chrootProbeCache[root] = false
                chrootProbeCachedAt[root] = System.currentTimeMillis()
                recordFallback("probe_failed(branch=${probeRes.branch}, fail=${probeRes.fail})")
                return shellRunner
            }
            if (runner is ChrootShellRunner && probeRes == null) {
                chrootProbeCache[root] = false
                chrootProbeCachedAt[root] = System.currentTimeMillis()
                recordFallback("probe_unavailable: su not accessible")
                return shellRunner
            }
            chrootProbeCache[root] = true
            chrootProbeCachedAt[root] = System.currentTimeMillis()
        }
        lastFallbackReason = null
        return runner
    }

    /**
     * chroot 能力探测（经 WorkspaceShellRunner.probe 接口调用，避免强转）。
     */
    fun probeChroot(root: String): ChrootProbeResult? {
        val runner = chrootRunner ?: return null
        val context = WorkspaceShellContext(
            root = root,
            command = "probe",
            cwd = "",
            filesDir = filesDir(root),
            linuxDir = linuxDir(root),
            tempDir = tempDir(root),
            workingDir = tempDir(root),
            timeoutMillis = 30_000,
        )
        return runner.probe(context)
    }

    /** chroot 后端是否就绪（脚本释放失败 / 未提供 runner 时为 false）。 */
    fun chrootRunnerReady(): Boolean = chrootRunner != null

    /**
     * chroot 挂载的兜底卸载（经 WorkspaceShellRunner.unmount 接口调用，非 chroot runner 返回 null）。
     */
    fun unmountChroot(root: String): WorkspaceCommandResult? {
        val runner = chrootRunner ?: return null
        val context = WorkspaceShellContext(
            root = root,
            command = "unmount",
            cwd = "",
            filesDir = filesDir(root),
            linuxDir = linuxDir(root),
            tempDir = tempDir(root),
            workingDir = tempDir(root),
            timeoutMillis = 30_000,
        )
        return runner.unmount(context)
    }

    /** 切离真 root 时修数据区属主（0:0 → app uid），保证切回 proot 后可读写。 */
    fun fixChrootOwner(root: String): WorkspaceCommandResult? {
        val runner = chrootRunner ?: return null
        val context = WorkspaceShellContext(
            root = root,
            command = "fixowner",
            cwd = "",
            filesDir = filesDir(root),
            linuxDir = linuxDir(root),
            tempDir = tempDir(root),
            workingDir = tempDir(root),
            timeoutMillis = 120_000,
        )
        return runner.fixOwner(context)
    }

    // 让 startBackground 的启动+注册 与 deleteWorkspace 的 killAll+删除 互斥:
    // 要么启动先完成(随后被 killAll 杀掉), 要么删除先完成(随后 shellRunner.start 因 rootfs
    // 缺失而失败并抛出), 不会出现"进程活着但 workspace 目录已删"的孤儿进程
    private val backgroundLifecycleLock = Any()

    // 生效挂载表 = 固定表 + 已启用的可选表（每次调用重算，开关变化即时生效）
    private val optionalMountTargets =
        optionalMounts?.mounts.orEmpty().values.map { it.target.trimEnd('/') }.toSet()

    private fun activeBindMounts(): List<WorkspaceBindMount> {
        val optional = optionalMounts ?: return bindMounts
        val enabled = optional.enabled().orEmpty()
        return bindMounts + optional.mounts.filterKeys { it in enabled }.values
    }

    /**
     * 工作区的目录约定。
     *
     * [extraMounts] 是单个工作区自己的挂载 (如用户配置的外部存储目录), 叠加在全局挂载表之后;
     * 下面凡是带这个参数的方法, 调用方需传入同一份列表, 否则 PRoot 内外看到的路径会对不上。
     */
    fun layout(extraMounts: List<WorkspaceBindMount> = emptyList()): WorkspaceLayout {
        val (writable, approval) = mountsOf(extraMounts).partition { it.writable }
        return WorkspaceLayout(
            workspaceDir = ROOTFS_WORKSPACE_DIR,
            writableRoots = listOf(ROOTFS_WORKSPACE_DIR, "/tmp") + writable.map { it.target.trimEnd('/') },
            approvalRoots = approval.map { it.target.trimEnd('/') },
        )
    }

    fun backend(
        root: String,
        shellCompatibilityMode: Boolean = false,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): WorkspaceBackend = LocalWorkspaceBackend(this, root, shellCompatibilityMode, extraMounts)

    private fun mountsOf(extraMounts: List<WorkspaceBindMount>): List<WorkspaceBindMount> =
        if (extraMounts.isEmpty()) activeBindMounts() else activeBindMounts() + extraMounts

    /**
     * PRoot 会跳过不存在的源目录, 这时 Rootfs 里对应路径落回 Rootfs 自身:
     * 写入能「成功」, 文件却不在挂载源里, 文件工具也读不到。工作区挂载失效时直接报错。
     */
    private fun requireMountsAvailable(extraMounts: List<WorkspaceBindMount>) {
        val unavailable = extraMounts.filterNot { it.source.isDirectory }
        if (unavailable.isNotEmpty()) {
            throw WorkspaceMountUnavailableException(unavailable.map { it.target })
        }
    }

    init {
        if (!baseDir.mkdirs() && !baseDir.isDirectory) {
            error("Failed to create workspace base directory: ${baseDir.path}")
        }
    }

    fun ensureWorkspace(root: String): File {
        val dir = workspaceDir(root)
        listOf(filesDir(root), linuxDir(root)).forEach { subdir ->
            if (!subdir.mkdirs() && !subdir.isDirectory) {
                error("Failed to create workspace directory: ${subdir.path}")
            }
        }
        ensureWorkspaceTempDir(tempDir(root))
        return dir
    }

    fun workspaceDir(root: String): File {
        requireValidRoot(root)
        // root 既是目录名也是删除路径的最后一段：拒绝软链与逃逸，避免 deleteWorkspace 删到 baseDir 之外。
        val dir = File(baseDir, root)
        require(!Files.isSymbolicLink(dir.toPath())) {
            "Workspace root must not be a symbolic link: $root"
        }
        val canonicalBase = baseDir.canonicalFile
        require(dir.canonicalFile.parentFile == canonicalBase) {
            "Workspace root escaped base directory: $root"
        }
        return dir
    }

    fun filesDir(root: String): File = workspaceSubDir(workspaceDir(root), root, FILES_DIR)

    fun linuxDir(root: String): File = workspaceSubDir(workspaceDir(root), root, LINUX_DIR)

    fun tempDir(root: String): File = workspaceSubDir(workspaceDir(root), root, TEMP_DIR)

    fun hasRootfs(root: String): Boolean =
        runCatching { isUsableRootfs(linuxDir(root)) }.getOrDefault(false)

    /** 从 rootfs 的 /etc/os-release（或 /usr/lib/os-release、/etc/issue 回退）识别发行版。 */
    fun readDistroInfo(root: String): WorkspaceDistroInfo? {
        val linuxRoot = runCatching { linuxDir(root) }.getOrNull() ?: return null
        val candidates = listOf("etc/os-release", "usr/lib/os-release", "etc/issue")
        val file = candidates.map { File(linuxRoot, it) }.firstOrNull { it.isFile } ?: return null
        val text =
            runCatching { file.readText() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: return null
        return parseDistroInfo(text, fallbackToIssue = file.name == "issue")
    }

    /** 最近一次删除时 chroot 卸载失败的原因（null = 未失败或未尝试卸载），供调用方区分 EBUSY 删除失败。 */
    @Volatile
    var lastUnmountError: String? = null
        private set

    fun deleteWorkspace(root: String): Boolean = synchronized(backgroundLifecycleLock) {
        // 先验 root：非法名或软链在这里就抛，不进入杀进程/卸载环节。
        workspaceDir(root)
        // 先杀掉该 workspace 所有后台进程, 再删目录, 避免进程仍持有已删除目录下的 fd
        killAllBackground(root)
        // 常驻挂载先卸：bind 挂载在时 deleteRecursively 会 EBUSY；卸载失败要留痕，
        // 否则删除走 EBUSY 失败时调用方无法区分是挂载未卸还是目录本身删不掉
        val unmountResult = unmountChroot(root)
        lastUnmountError =
            if (unmountResult != null && unmountResult.exitCode != 0) {
                unmountResult.stderr.ifBlank { "chroot unmount failed with exit code ${unmountResult.exitCode}" }
            } else {
                null
            }
        deleteRecursivelyNoFollow(workspaceDir(root))
    }

    fun listFiles(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        limit: Int? = null,
    ): List<WorkspaceFileEntry> =
        if (limit == null) {
            fileSystem.list(areaDir(root, area), path)
        } else {
            fileSystem.list(areaDir(root, area), path, limit)
        }

    /** 与 [listFiles] 相同, 但额外返回是否因上限截断以及截断前的总数。 */
    fun listFilesDetailed(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        limit: Int? = null,
    ): WorkspaceListResult =
        if (limit == null) {
            fileSystem.listDetailed(areaDir(root, area), path)
        } else {
            fileSystem.listDetailed(areaDir(root, area), path, limit)
        }

    fun readText(
        root: String,
        path: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): String = fileSystem.readText(filesDir(root), path, charset)

    fun writeText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry = fileSystem.writeText(filesDir(root), path, text, overwrite, charset)

    fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        // fileName 是单个文件名，不是路径：含 / 时会静默建成嵌套子目录，
        // 调用方以为只导入了一个文件。需要子目录请走 destinationPath。
        require(fileName.isNotBlank()) { "File name is required" }
        require(!fileName.contains('/') && !fileName.contains('\\')) {
            "File name must not contain path separators: $fileName"
        }
        val areaRoot = areaDir(root, area)
        val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
        return fileSystem.importBytes(areaRoot, targetPath, inputStream)
    }

    fun fileSize(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Long {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file.length()
    }

    fun resolveFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): File {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file
    }

    fun exportFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        outputStream: OutputStream,
    ) {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /**
     * 把 Rootfs 内的绝对路径映射到宿主机上的真实文件。
     *
     * bind mount 的 source 本身就是 Android 侧的普通目录, 因此 /skills 这类挂载路径
     * 可以直接用文件 IO 访问, 无需经过 PRoot; 只是 Rootfs 目录里对应位置是个空挂载点,
     * 按 [WorkspaceStorageArea.LINUX] 解析必然落空。
     */
    fun resolveRootfsPath(
        root: String,
        path: String,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): RootfsLocation {
        val trimmed = path.trim().trimEnd('/').ifBlank { "/" }
        require(trimmed.startsWith("/")) { "Rootfs path must be absolute: $path" }

        // 按 target 长度降序, 保证 /a/b 优先于 /a 匹配
        mountsOf(extraMounts).sortedByDescending { it.target.trimEnd('/').length }.forEach { mount ->
            val target = mount.target.trimEnd('/')
            if (trimmed == target) {
                if (target in optionalMountTargets) optionalMounts?.onAccess?.invoke(target, trimmed)
                return RootfsLocation(mount.source, "")
            }
            if (trimmed.startsWith("$target/")) {
                if (target in optionalMountTargets) optionalMounts?.onAccess?.invoke(target, trimmed)
                return RootfsLocation(mount.source, trimmed.removePrefix("$target/"))
            }
        }

        if (trimmed == ROOTFS_WORKSPACE_DIR || trimmed.startsWith("$ROOTFS_WORKSPACE_DIR/")) {
            return RootfsLocation(
                rootDir = filesDir(root),
                relativePath = trimmed.removePrefix(ROOTFS_WORKSPACE_DIR).trimStart('/'),
            )
        }

        // 内核伪文件系统: 显式拒绝, 而不是回落到一个必然读不到的物理路径
        KERNEL_FS_MOUNTS.firstOrNull { trimmed == it || trimmed.startsWith("$it/") }?.let {
            error("$it is a kernel filesystem and cannot be read as a file, use workspace_shell instead")
        }

        return RootfsLocation(linuxDir(root), trimmed.trimStart('/'))
    }

    fun rootfsFileSize(
        root: String,
        path: String,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): Long = resolveRootfsFile(root, path, extraMounts).also { it.requireReadableFile(path) }.length()

    fun exportRootfsFile(
        root: String,
        path: String,
        outputStream: OutputStream,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ) {
        val file = resolveRootfsFile(root, path, extraMounts)
        file.requireReadableFile(path)
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /**
     * Rootfs 内绝对路径对应的宿主机文件，不检查是否存在。
     *
     * 先按挂载映射落到宿主机位置，再按该位置解析。Rootfs 内的软链可能指向
     * /workspace 挂载点：其实际位置落在 filesDir 而非 linuxDir，仍在工作区内，
     * 按挂载语义放行；其余越出工作区的位置仍拒绝。
     */
    fun resolveRootfsFile(
        root: String,
        path: String,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): File {
        val location = resolveRootfsPath(root, path, extraMounts)
        require(!location.relativePath.contains('\u0000')) { "Path contains invalid character" }
        val rootDir = location.rootDir
        if (!rootDir.mkdirs() && !rootDir.isDirectory) {
            error("Failed to create workspace root directory: ${rootDir.path}")
        }
        val rootCanonical = rootDir.canonicalFile
        val candidate =
            if (location.relativePath.isBlank()) {
                rootCanonical
            } else {
                File(rootCanonical, location.relativePath).canonicalFile
            }
        val filesCanonical = filesDir(root).canonicalFile
        val allowedRoots = listOf(rootCanonical, filesCanonical)
        require(
            allowedRoots.any { allowed ->
                candidate.path == allowed.path ||
                    candidate.path.startsWith(allowed.path + File.separator)
            },
        ) {
            "Path escapes workspace root: $path"
        }
        return candidate
    }

    private fun File.requireReadableFile(path: String) {
        require(exists()) { "File does not exist: $path" }
        require(isFile) { "Path is not a file: $path" }
    }

    fun deleteFile(
        root: String,
        path: String,
        recursive: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Boolean = fileSystem.delete(areaDir(root, area), path, recursive)

    fun moveFile(
        root: String,
        source: String,
        target: String,
        overwrite: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceFileEntry = fileSystem.move(areaDir(root, area), source, target, overwrite)

    fun copyFile(
        root: String,
        source: String,
        target: String,
        overwrite: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceFileEntry = fileSystem.copy(areaDir(root, area), source, target, overwrite)

    fun glob(
        root: String,
        pattern: String,
        path: String = "",
    ): List<WorkspaceFileEntry> = fileSystem.glob(filesDir(root), pattern, path)

    /** 与 [glob] 相同, 但空结果时附带提示（如建议用递归 pattern）。 */
    fun globDetailed(
        root: String,
        pattern: String,
        path: String = "",
    ): WorkspaceGlobResult = fileSystem.globDetailed(filesDir(root), pattern, path)

    fun grep(
        root: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> = fileSystem.grep(filesDir(root), query, path, regex, ignoreCase, includeGlob)

    /** 与 [grep] 相同, 但额外返回是否截断以及跳过的大文件数。 */
    fun grepDetailed(
        root: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): WorkspaceSearchResult = fileSystem.grepDetailed(filesDir(root), query, path, regex, ignoreCase, includeGlob)

    fun executeCommand(
        root: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        env: Map<String, String> = emptyMap(),
        shellCompatibilityMode: Boolean = false,
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): WorkspaceCommandResult = synchronized(backgroundLifecycleLock) {
        require(command.isNotBlank()) { "Command is required" }
        requireMountsAvailable(extraMounts)
        val workingDir = resolveCommandWorkingDir(root, cwd)

        val ctx = WorkspaceShellContext(
            root = root,
            command = command,
            cwd = cwd,
            filesDir = filesDir(root),
            linuxDir = linuxDir(root),
            tempDir = tempDir(root),
            workingDir = workingDir,
            timeoutMillis = timeoutMillis,
            stdin = stdin,
            bindMounts = mountsOf(extraMounts),
            workspaceMounts = extraMounts,
            env = env,
            shellCompatibilityMode = shellCompatibilityMode,
            dnsServers = dnsServers(),
        )
        val runner = runnerFor(root)
        val result = runner.execute(ctx)
        if (runner === chrootRunner && result.exitCode == -1 && result.stderr.contains("chroot backend unavailable")) {
            chrootProbeCache[root] = false
            chrootProbeCachedAt[root] = System.currentTimeMillis()
            recordFallback("su_unavailable: ${result.stderr}")
            // chroot 后端 su 丢失时回退 proot：记一条 w，否则「这次命令其实是
            // proot 跑的」在时间线里看不出来。
            AppLogger.w(TAG, "executeCommand: chroot backend unavailable, falling back to proot (root=$root)")
            return@synchronized shellRunner.execute(ctx)
        }
        result
    }

    /**
     * Starts [command] as a long-lived background process for [root]. The process runs
     * in the foreground of its own proot invocation; the caller polls/kills it via
     * [backgroundStatus]/[killBackground]. Throws IllegalStateException if [root] is
     * already at the running-process cap.
     */
    fun startBackground(
        root: String,
        command: String,
        cwd: String = "",
        env: Map<String, String> = emptyMap(),
        extraMounts: List<WorkspaceBindMount> = emptyList(),
    ): BackgroundStatus =
        synchronized(backgroundLifecycleLock) {
            require(command.isNotBlank()) { "Command is required" }
            requireMountsAvailable(extraMounts)
            val workingDir = resolveCommandWorkingDir(root, cwd)
            val taskToken = java.util.UUID.randomUUID().toString()

            val context = WorkspaceShellContext(
                root = root,
                command = command,
                cwd = cwd,
                filesDir = filesDir(root),
                linuxDir = linuxDir(root),
                tempDir = tempDir(root),
                workingDir = workingDir,
                timeoutMillis = 0L,
                bindMounts = mountsOf(extraMounts),
            workspaceMounts = extraMounts,
                env = env,
                taskToken = taskToken,
                dnsServers = dnsServers(),
            )
            val runner = runnerFor(root)
            val process = try {
                runner.start(context)
            } catch (e: IllegalStateException) {
                // 与 executeCommand 同口径：chroot 后端 su 丢失时回退 proot，而不是直接抛给调用方
                if (runner === chrootRunner) {
                    chrootProbeCache[root] = false
                    chrootProbeCachedAt[root] = System.currentTimeMillis()
                    recordFallback("su_unavailable: ${e.message}")
                    AppLogger.w(TAG, "startBackground: chroot backend unavailable, falling back to proot (root=$root)", e)
                    shellRunner.start(context)
                } else {
                    throw e
                }
            }
            background.start(root, process, command, cwd, taskToken)
        }

    fun backgroundStatus(root: String, id: String): BackgroundStatus? = background.status(root, id)

    fun listBackground(root: String): List<BackgroundStatus> = background.list(root)

    fun killBackground(root: String, id: String): Boolean = background.kill(root, id)

    fun killAllBackground(root: String) = background.killAll(root)

    /** 按 Rootfs 内绝对路径递归列出目录树。 */
    fun rootfsTree(root: String, path: String, maxDepth: Int = 10): WorkspaceTreeResult {
        val location = resolveRootfsPath(root, path)
        return fileSystem.tree(location.rootDir, location.relativePath, maxDepth)
    }

    private fun resolveCommandWorkingDir(root: String, cwd: String): File {
        val workingDir = fileSystem.resolve(filesDir(root), cwd)
        require(workingDir.exists()) { "Working directory does not exist: $cwd" }
        require(workingDir.isDirectory) { "Working path is not a directory: $cwd" }
        return workingDir
    }

    private fun requireValidRoot(root: String) {
        // root 既是磁盘目录名，也是删除路径的最后一段：`.`/`..` 能通过字符校验，
        // 但 File(baseDir, "..") 指到 baseDir 的父目录，删除会越界。root 正常来自
        // Uuid.random()，这里挡的是备份/DB 导入等异常来源。
        require(root != "." && root != ".." && root.matches(ROOT_NAME_REGEX)) {
            "Invalid workspace root name: $root"
        }
    }

    private fun areaDir(
        root: String,
        area: WorkspaceStorageArea,
    ): File =
        when (area) {
            WorkspaceStorageArea.FILES -> filesDir(root)
            WorkspaceStorageArea.LINUX -> linuxDir(root)
        }

    fun cleanupAllTempDirs() {
        // 软链目录本身不当工作区：跳过而不是让整个清理抛错。
        val roots = baseDir.listFiles()
            ?.filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            ?: return
        for (dir in roots) {
            val root = dir.name
            if (!root.matches(ROOT_NAME_REGEX)) continue
            val workspaceRoot = runCatching { workspaceDir(root) }.getOrNull() ?: continue
            // PRoot temp files：整个目录删（下次使用会自动重建）。
            // 直接拼路径不用 tempDir()：tmp 本身是软链时跳过清理、保留链接，
            // 不顺着链接删到区外，也不让整个清理抛错中断其余工作区。
            File(workspaceRoot, TEMP_DIR).let {
                if (Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    deleteRecursivelyNoFollow(it)
                }
            }
            // Rootfs 的 /tmp 与 /var/tmp：只清内容、**保留目录本身**。
            // 删目录会让容器里这两个路径消失（要等下一次 RootfsPatcher 才重建），
            // 期间依赖它们的程序（包管理器、编辑器备份文件）当场报错。
            clearContentsNoFollow(workspaceRoot, LINUX_DIR, "tmp")
            clearContentsNoFollow(workspaceRoot, LINUX_DIR, "var", "tmp")
        }
    }

    /**
     * 列出没有对应记录的 Workspace 目录（孤儿）。
     *
     * 成因：创建流程先建目录再写库，写库失败会留下目录；恢复旧数据库后也会出现。
     * 这些目录在 UI 里看不到，只能靠这个入口发现与清理。
     */
    fun listOrphanWorkspaceDirs(knownRoots: Set<String>): List<File> =
        baseDir.listFiles()
            ?.filter {
                Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    it.name.matches(ROOT_NAME_REGEX) &&
                    it.name !in knownRoots &&
                    runCatching { workspaceDir(it.name) }.isSuccess
            }
            ?: emptyList()

    companion object {
        private const val TAG = "WorkspaceManager"
        private const val FILES_DIR = "files"
        private const val LINUX_DIR = "linux"
        private const val TEMP_DIR = "tmp"
        const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L

        /** 回退/探测失败缓存的有效期：过期后自动重新探测 chroot，而不是永久粘在 proot */
        const val FALLBACK_RETRY_INTERVAL_MS = 5 * 60_000L

        /** Rootfs 内工作区文件区的挂载点 */
        const val ROOTFS_WORKSPACE_DIR = "/workspace"

        /** Rootfs 内的 HOME 目录 (ProotShellRunner 固定注入 HOME= 该值) */
        const val ROOTFS_HOME_DIR = "/root"

        /** 由宿主机透传的内核伪文件系统, 只能通过 shell 访问 */
        val KERNEL_FS_MOUNTS = listOf("/dev", "/proc", "/sys")

        /** 优先使用 bash，否则用 sh；该路径按 rootfs/chroot 语义返回。 */
        fun rootfsShell(linuxDir: File): String =
            if (isUsableRootfsEntry(linuxDir, "bin/bash")) "/bin/bash" else "/bin/sh"

        /**
         * 解析 os-release 文本（`/etc/os-release` 的内容）识别发行版。
         *
         * 单独成函数：本机 Rootfs 直接读文件，远程工作区经 SFTP 读，两边共用同一套解析。
         * [fallbackToIssue] 对应 `/etc/issue` 回退：那里只有一行发行版描述，没有键值对。
         */
        fun parseDistroInfo(text: String, fallbackToIssue: Boolean = false): WorkspaceDistroInfo? {
            if (fallbackToIssue) {
                val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
                return WorkspaceDistroInfo(name = line, version = null, prettyName = line)
            }
            val fields =
                text
                    .lineSequence()
                    .mapNotNull { line ->
                        val index = line.indexOf('=')
                        if (index <= 0) return@mapNotNull null
                        val key = line.substring(0, index).trim()
                        val value = line.substring(index + 1).trim().trim('"', '\'')
                        if (key.isEmpty() || value.isEmpty()) null else key to value
                    }
                    .toMap()
            val name = fields["NAME"] ?: fields["ID"]?.replaceFirstChar { it.uppercase() } ?: return null
            val version = fields["VERSION_ID"]
            return WorkspaceDistroInfo(
                name = name,
                version = version,
                prettyName = fields["PRETTY_NAME"] ?: listOfNotNull(name, version).joinToString(" "),
            )
        }

        /** 检查 shell 入口是否最终指向 rootfs 内的普通文件。 */
        fun isUsableRootfs(linuxDir: File): Boolean =
            isUsableRootfsEntry(linuxDir, "bin/bash") || isUsableRootfsEntry(linuxDir, "bin/sh")

        /**
         * rootfs 内某相对路径是否可解析为普通文件（symlink 感知：绝对链接按 chroot 内
         * 路径解析，越界/循环拒绝）。供 [ProotShellRunner] 解析实际存在的 shell 入口
         * （bash 优先、sh 兜底）——与 [isUsableRootfs] 同一判定口径。
         */
        fun hasRootfsEntry(linuxDir: File, relativePath: String): Boolean =
            isUsableRootfsEntry(linuxDir, relativePath)

        private fun isUsableRootfsEntry(linuxDir: File, relativePath: String): Boolean {
            val root = linuxDir.toPath().toAbsolutePath().normalize()
            val resolved =
                runCatching { resolveRootfsPath(root, root.resolve(relativePath)) }
                    .getOrNull() ?: return false
            return Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)
        }

        /** 将绝对 symlink 视为 chroot 内路径，并拒绝越界与循环链接。 */
        private fun resolveRootfsPath(root: Path, path: Path): Path? {
            val normalizedRoot = root.toAbsolutePath().normalize()
            val normalizedPath = path.toAbsolutePath().normalize()
            if (!normalizedPath.startsWith(normalizedRoot)) return null

            val pending = ArrayDeque<Path>()
            normalizedRoot.relativize(normalizedPath).forEach(pending::addLast)
            var current = normalizedRoot
            var linkCount = 0

            while (pending.isNotEmpty()) {
                val component = pending.removeFirst()
                val name = component.toString()
                if (name.isEmpty() || name == ".") continue
                if (name == "..") {
                    current = current.parent ?: return null
                    if (!current.startsWith(normalizedRoot)) return null
                    continue
                }

                val next = current.resolve(component)
                if (!next.startsWith(normalizedRoot)) return null
                if (Files.isSymbolicLink(next)) {
                    // Linux 对单次路径解析最多跟随 40 个 symlink；该限制同时阻止循环。
                    if (++linkCount > 40) return null
                    val link = Files.readSymbolicLink(next)
                    val remainder = ArrayDeque(pending)
                    pending.clear()
                    current = if (link.isAbsolute) normalizedRoot else next.parent ?: return null
                    link.forEach(pending::addLast)
                    remainder.forEach(pending::addLast)
                } else {
                    current = next
                }
            }

            return current.takeIf {
                it.startsWith(normalizedRoot) && Files.exists(it, LinkOption.NOFOLLOW_LINKS)
            }
        }

        private val ROOT_NAME_REGEX = Regex("[A-Za-z0-9._-]+")
    }
}

/** 工作区挂载的源目录不存在或无权访问; 消息是英文, 会原样交给 AI, 界面按 [targets] 自行本地化 */
class WorkspaceMountUnavailableException(
    val targets: List<String>,
) : IllegalArgumentException(
    "Mounted directories are unavailable (missing, or storage permission not granted): " +
        targets.joinToString() + ". Fix or remove them in the workspace settings."
)

/** Rootfs 内绝对路径在宿主机上的落点 */
data class RootfsLocation(
    val rootDir: File,
    val relativePath: String,
)

/** rootfs 发行版信息（来自 /etc/os-release）。 */
data class WorkspaceDistroInfo(
    val name: String,
    val version: String?,
    val prettyName: String,
)

/**
 * tmp 是可重建的临时区：被普通文件占位时（shell 在工作区根 `touch tmp`、
 * 恢复残留等）不能让整个工作区初始化失败。把占位文件改名保留
 * （`tmp.blocked-<时间戳>`，不删用户数据）再建目录；软链已由调用方的
 * 目录校验拒绝，不顺着链接写到区外。
 */
private fun ensureWorkspaceTempDir(tmp: File) {
    if (tmp.exists() && !tmp.isDirectory) {
        val aside = File(tmp.parentFile, "tmp.blocked-${System.currentTimeMillis()}")
        check(tmp.renameTo(aside)) {
            "Workspace temp path is blocked by a file and cannot be moved aside: ${tmp.path}"
        }
    }
    if (!tmp.mkdirs() && !tmp.isDirectory) {
        error("Failed to create workspace directory: ${tmp.path}")
    }
}
