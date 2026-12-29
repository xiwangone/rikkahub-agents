package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * 单个工作区的执行环境, 屏蔽本地 PRoot 与远程等不同实现。
 *
 * 路径有两套寻址方式:
 * - 存储区 + 相对路径: 应用内文件浏览器使用, 见 [WorkspaceStorageArea]
 * - 环境内绝对路径: AI 工具与 shell 看到的路径, 如 /workspace/notes.md
 *
 * 方法都是阻塞 IO, 调用方负责切到 IO 线程; 取消时会中断调用线程。
 */
@Suppress("TooManyFunctions")
// 工作区后端契约：方法数随能力（文件读写 / 命令执行 / 目录树 / 挂载）自然增长，
// 按能力拆成多个接口会把同一类操作割裂到多处调用点。
interface WorkspaceBackend {
    val layout: WorkspaceLayout

    /** 执行命令实际使用的 shell 路径 */
    fun shell(): String

    /** 列出目录, [limit] 为空时用工作区配置的默认上限 */
    fun listFiles(area: WorkspaceStorageArea, path: String, limit: Int? = null): List<WorkspaceFileEntry>

    /** 与 [listFiles] 相同, 但额外返回是否因上限截断以及截断前的总数 */
    fun listFilesDetailed(area: WorkspaceStorageArea, path: String, limit: Int? = null): WorkspaceListResult

    /**
     * 递归目录树, [path] 为环境内绝对路径; 条目 path 相对起始目录, 直接子项 depth=1,
     * 目录优先按名排序, 条目数与深度超限时 truncated=true。
     *
     * 默认实现按存储区映射逐层 [listFilesDetailed] 广度优先拼树 (云沙箱等只有
     * listFiles 的后端直接可用); 有原生遍历的后端 (SSH SFTP / 本地 Rootfs 挂载映射)
     * 覆写本方法。软链只列出本身、不展开指向的目录, 避免沿软链循环下钻。
     */
    fun folderTree(path: String, maxDepth: Int = 10): WorkspaceTreeResult {
        val normalized = normalizeWorkspacePath(path)
        val (area, startRelative) = areaOfAbsolutePath(layout, normalized)
        val entries = mutableListOf<WorkspaceTreeEntry>()
        var truncated = false
        var frontier = listOf(startRelative to 1)
        while (frontier.isNotEmpty() && !truncated) {
            val next = mutableListOf<Pair<String, Int>>()
            for ((dir, depth) in frontier) {
                if (depth > maxDepth) {
                    truncated = true
                    break
                }
                val remaining = MAX_FOLDER_TREE_ENTRIES - entries.size
                // 多取一条判断是否截断; listFilesDetailed 本身也会报 truncated/totalCount
                val listed = listFilesDetailed(area, dir, remaining + 1)
                val children = listed.entries
                    .sortedWith(compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
                if (appendFolderTreeChildren(children, startRelative, depth, entries, next)) {
                    truncated = true
                }
                if (listed.truncated && listed.totalCount > children.size) truncated = true
                if (truncated) break
            }
            frontier = next
        }
        return WorkspaceTreeResult(entries = entries, truncated = truncated)
    }

    /** 读取文件区内的文本, 自带大小保护 */
    fun readText(path: String): String

    /** 写入文件区内的文本 */
    fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry

    /** 导入文件, 目标已存在时自动改名 */
    fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry

    fun fileSize(area: WorkspaceStorageArea, path: String): Long

    fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream)

    fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean

    /** 移动或重命名文件区内的条目, [target] 为相对同一存储区的路径 */
    fun moveFile(area: WorkspaceStorageArea, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry

    /** 复制文件区内的条目, [target] 为相对同一存储区的路径 */
    fun copyFile(area: WorkspaceStorageArea, source: String, target: String, overwrite: Boolean): WorkspaceFileEntry

    fun absoluteFileSize(path: String): Long

    fun exportAbsoluteFile(path: String, outputStream: OutputStream)

    /**
     * 按环境内绝对路径写入 UTF-8 文本, 父目录不存在时自动创建; 返回的条目 path 为绝对路径。
     * [mode] 为八进制权限(如 755), 由调用方校验后传入, 为空时保持环境默认。
     */
    fun writeAbsoluteText(path: String, text: String, overwrite: Boolean, mode: String? = null): WorkspaceFileEntry =
        writeAbsoluteBytes(path, text.toByteArray(Charsets.UTF_8), overwrite, mode)

    /** 按环境内绝对路径写入原始字节（二进制文件凭证注入用），语义同 [writeAbsoluteText]。 */
    fun writeAbsoluteBytes(path: String, bytes: ByteArray, overwrite: Boolean, mode: String? = null): WorkspaceFileEntry

    /** 按环境内绝对路径创建目录, 已是目录时直接返回该条目 */
    fun createAbsoluteFolder(path: String): WorkspaceFileEntry

    /** 宿主机上可直接访问的文件; 没有本地落点的环境返回 null */
    fun localFile(area: WorkspaceStorageArea, path: String): File?

    /** 按环境内绝对路径解析宿主机上的文件, 不检查是否存在; 没有本地落点的环境返回 null */
    fun localAbsoluteFile(path: String): File?

    /** 执行命令, [cwd] 为相对文件区的路径；[env] 由调用方注入, 各后端按自己的方式传入子进程 */
    fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String> = emptyMap(),
    ): WorkspaceCommandResult
}

/** 工作区在执行环境内的目录约定 */
data class WorkspaceLayout(
    /** 文件区在环境内的绝对路径, 也是 shell 的默认工作目录 */
    val workspaceDir: String,
    /** AI 写入时免强制审批的目录 */
    val writableRoots: List<String>,
    /** AI 写入时需要审批的挂载目录; 嵌套在 [writableRoots] 里时以更深的那一层为准 */
    val approvalRoots: List<String> = emptyList(),
) {
    /** 存储区内的相对路径转成环境内的绝对路径 */
    fun absolutePath(area: WorkspaceStorageArea, path: String): String {
        val relative = path.trim('/')
        return when (area) {
            WorkspaceStorageArea.FILES -> if (relative.isEmpty()) workspaceDir else "$workspaceDir/$relative"
            WorkspaceStorageArea.LINUX -> "/$relative"
        }
    }

    /** 文件区内的绝对路径转成相对文件区的路径, 不在文件区内时原样返回 */
    fun relativeToWorkspace(path: String): String =
        path.removePrefix("$workspaceDir/").removePrefix(workspaceDir)

    /** 按最长匹配的目录判断: 例如 /a 免审批、/a/b 需审批时, /a/b 下的路径需要审批 */
    fun isWritable(path: String): Boolean {
        val normalized = normalizeAbsolutePath(path) ?: return false
        fun List<String>.deepestMatch(): Int? = filter { root ->
            normalized == root || normalized.startsWith("$root/")
        }.maxOfOrNull { it.length }
        val writable = writableRoots.deepestMatch() ?: return false
        val approval = approvalRoots.deepestMatch() ?: return true
        return writable > approval
    }

    private companion object {
        /** 消掉 . 和 .., 避免 /workspace/../x 这类路径绕过审批; 越过根目录时返回 null */
        fun normalizeAbsolutePath(path: String): String? {
            if (!path.startsWith("/")) return null
            val segments = ArrayDeque<String>()
            path.split('/').forEach { segment ->
                when (segment) {
                    "", "." -> Unit
                    ".." -> segments.removeLastOrNull() ?: return null
                    else -> segments.addLast(segment)
                }
            }
            return segments.joinToString(separator = "/", prefix = "/")
        }
    }
}

/** [WorkspaceBackend.folderTree] 默认实现的条目上限, 与 [WorkspaceConfig.maxListEntries] 默认值同口径。 */
const val MAX_FOLDER_TREE_ENTRIES = 500

/**
 * 把一层目录的子项追加进目录树: 条目 path 相对起始目录, 真实目录 (非软链)
 * 排进下一层 [next]。达到条目上限时停下并返回 true (截断)。
 */
internal fun appendFolderTreeChildren(
    children: List<WorkspaceFileEntry>,
    startRelative: String,
    depth: Int,
    entries: MutableList<WorkspaceTreeEntry>,
    next: MutableList<Pair<String, Int>>,
): Boolean {
    for (child in children) {
        if (entries.size >= MAX_FOLDER_TREE_ENTRIES) return true
        val relative = child.path.removePrefix(
            if (startRelative.isEmpty()) "" else "$startRelative/",
        )
        entries += WorkspaceTreeEntry(
            path = relative,
            name = child.name,
            isDirectory = child.isDirectory,
            sizeBytes = if (child.isDirectory) 0L else child.sizeBytes,
            depth = depth,
            isSymlink = child.isSymlink,
        )
        if (child.isDirectory && !child.isSymlink) next += child.path to depth + 1
    }
    return false
}

/**
 * 环境内绝对路径落在哪个存储区, 以及相对该存储区根的路径:
 * [WorkspaceLayout.workspaceDir] 内为 FILES, 其余为 LINUX (环境根)。
 * 本地 Rootfs 的 bind mount 路径 (/skills 等) 不在此映射内, 本地后端覆写 folderTree 走挂载映射。
 */
fun areaOfAbsolutePath(layout: WorkspaceLayout, path: String): Pair<WorkspaceStorageArea, String> {
    val normalized = normalizeWorkspacePath(path)
    val dir = layout.workspaceDir.trimEnd('/').ifEmpty { "/" }
    return if (normalized == dir || normalized.startsWith("$dir/")) {
        WorkspaceStorageArea.FILES to normalized.removePrefix(dir).trimStart('/')
    } else {
        WorkspaceStorageArea.LINUX to normalized.trimStart('/')
    }
}

/**
 * A path outside the no-prompt writable roots is handled by the caller's normal approval gate.
 * A no-prompt path must resolve to a destination that is itself writable without approval.
 */
internal fun isResolvedWorkspaceWriteTargetAllowed(
    layout: WorkspaceLayout,
    requestedPath: String,
    resolvedPath: String,
): Boolean = !layout.isWritable(requestedPath) || layout.isWritable(resolvedPath)

/**
 * 按字面规范化执行环境内的绝对路径: 去掉多余的 / 与 ., 逐段解析 .., 不跟随软链。
 *
 * 审批闸门（[WorkspaceLayout.isWritable] 与 app 侧的 workspace 工具）在比较前必须
 * 先经过这里, 否则 `/root/../etc` 这类路径可以绕过前缀检查跳过强制审批。
 * 公开给 app 模块复用；ssh 后端内的 [me.rerere.workspace.ssh.normalizeAbsolute]
 * 也委托到本函数，保证整条链路只有一种规范化语义。
 */
fun normalizeWorkspacePath(path: String): String {
    require(path.startsWith("/")) { "Path must be absolute: $path" }
    require(!path.contains('\u0000')) { "Path contains invalid character" }
    val segments = ArrayDeque<String>()
    path.split('/').forEach { segment ->
        when (segment) {
            "", "." -> Unit
            ".." -> segments.removeLastOrNull()
            else -> segments.addLast(segment)
        }
    }
    return "/" + segments.joinToString("/")
}
