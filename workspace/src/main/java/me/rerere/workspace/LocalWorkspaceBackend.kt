package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import me.rerere.common.log.AppLogger
import me.rerere.workspace.ssh.normalizeAbsolute

/** 本机上的工作区: 文件落在 [WorkspaceManager] 管理的目录下, 命令在 PRoot Rootfs 内执行 */
class LocalWorkspaceBackend(
    private val manager: WorkspaceManager,
    private val root: String,
    private val shellCompatibilityMode: Boolean = false,
    /** 该工作区自己的挂载, 叠加在 [WorkspaceManager] 的全局挂载表之后 */
    private val extraMounts: List<WorkspaceBindMount> = emptyList(),
) : WorkspaceBackend {
    override val layout: WorkspaceLayout = manager.layout(extraMounts)

    override fun shell(): String = WorkspaceManager.rootfsShell(manager.linuxDir(root))

    override fun listFiles(area: WorkspaceStorageArea, path: String, limit: Int?): List<WorkspaceFileEntry> {
        manager.ensureWorkspace(root)
        return manager.listFiles(root, path, area, limit)
    }

    override fun listFilesDetailed(area: WorkspaceStorageArea, path: String, limit: Int?): WorkspaceListResult {
        manager.ensureWorkspace(root)
        return manager.listFilesDetailed(root, path, area, limit)
    }

    /** 本地走 Rootfs 挂载映射 (/skills、/upload 等 bind mount), 不用存储区默认映射。 */
    override fun folderTree(path: String, maxDepth: Int): WorkspaceTreeResult {
        manager.ensureWorkspace(root)
        return manager.rootfsTree(root, path, maxDepth)
    }

    override fun readText(path: String): String {
        manager.ensureWorkspace(root)
        return manager.readText(root, path)
    }

    override fun writeText(path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        manager.ensureWorkspace(root)
        return manager.writeText(root, path, text, overwrite)
    }

    override fun importFile(
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        manager.ensureWorkspace(root)
        return manager.importFile(root, destinationPath, area, fileName, inputStream)
    }

    override fun fileSize(area: WorkspaceStorageArea, path: String): Long =
        manager.fileSize(root, path, area)

    override fun exportFile(area: WorkspaceStorageArea, path: String, outputStream: OutputStream) =
        manager.exportFile(root, path, area, outputStream)

    override fun deleteFile(area: WorkspaceStorageArea, path: String, recursive: Boolean): Boolean =
        manager.deleteFile(root, path, recursive, area)

    override fun moveFile(area: WorkspaceStorageArea, source: String, target: String, overwrite: Boolean) =
        manager.moveFile(root, source, target, overwrite, area)

    override fun copyFile(area: WorkspaceStorageArea, source: String, target: String, overwrite: Boolean) =
        manager.copyFile(root, source, target, overwrite, area)

    override fun absoluteFileSize(path: String): Long {
        manager.ensureWorkspace(root)
        return manager.rootfsFileSize(root, path, extraMounts)
    }

    override fun exportAbsoluteFile(path: String, outputStream: OutputStream) {
        manager.ensureWorkspace(root)
        manager.exportRootfsFile(root, path, outputStream, extraMounts)
    }

    // 在 Rootfs 内用 shell 写入: Rootfs 里的绝对路径软链只有 PRoot 内才能正确解析
    override fun writeAbsoluteBytes(path: String, bytes: ByteArray, overwrite: Boolean, mode: String?): WorkspaceFileEntry {
        val targetPath = resolveWritableTextPath(path)
        require(mode == null || mode.matches(OCTAL_MODE)) { "mode must be 3-4 octal digits, got: $mode" }
        require(bytes.size <= manager.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes (limit ${manager.maxWriteBytes} bytes). " +
                "Split it into smaller writes, or write it via shell in chunks."
        }
        // 先写同目录临时文件再改名到位：目标文件从不以半成品形态落地；
        // 临时文件以 0600 独占创建后才写入内容，见 localWriteFileCommand。
        val tmpPath = "$targetPath.tmp-${java.util.UUID.randomUUID()}"
        val result = runCommand(
            action = "Write file",
            command = localWriteFileCommand(path, targetPath, tmpPath, overwrite, mode),
            stdin = bytes,
        )
        return parseSingleEntry(result.stdout, "Write file")
    }

    override fun createAbsoluteFolder(path: String): WorkspaceFileEntry {
        val targetPath = resolveWritableFolderPath(path)
        val pathArg = targetPath.shellQuote()
        val result = runCommand(
            action = "Create folder",
            command = """
                if [ -e $pathArg ] && [ ! -d $pathArg ]; then
                  printf '%s\n' ${"Path already exists and is not a directory: $path".shellQuote()} >&2
                  exit 1
                fi
                mkdir -p -- $pathArg || exit 1
                ${statEntryCommand(path)}
            """.trimIndent(),
            stdin = null,
        )
        return parseSingleEntry(result.stdout, "Create folder")
    }

    override fun localFile(area: WorkspaceStorageArea, path: String): File {
        manager.ensureWorkspace(root)
        return manager.resolveFile(root, path, area)
    }

    override fun localAbsoluteFile(path: String): File = manager.resolveRootfsFile(root, path, extraMounts)

    override fun executeCommand(
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult {
        manager.ensureWorkspace(root)
        return try {
            manager.executeCommand(
                root = root,
                command = command,
                cwd = cwd,
                timeoutMillis = timeoutMillis,
                stdin = stdin,
                env = env,
                shellCompatibilityMode = shellCompatibilityMode,
                extraMounts = extraMounts,
            )
        } catch (caught: CancellationException) {
            throw caught
        } catch (ignored: Exception) {
            // 命令文本可能含 env 值，不记；只记 cwd 与超时，失败详情见异常。
            AppLogger.e(TAG, "executeCommand failed: cwd=$cwd timeoutMs=$timeoutMillis", ignored)
            throw ignored
        }
    }

    /**
     * Rootfs 绝对路径必须在 PRoot 内解析：/workspace 是单独 bind 到 filesDir 的，
     * linuxDir 下同名目录只是挂载点，宿主机 canonicalPath 看不到用户真实软链。
     * 若请求本身属于免审批写区，只允许解析后仍落在免审批写区的目的地；跨到
     * 另一个 writable root（如 /tmp、明确设为 writable 的挂载）仍可用，审批区/根外拒绝。
     */
    private fun resolveWritableTextPath(path: String): String {
        val requestedPath = normalizeAbsolute(path)
        if (!layout.isWritable(requestedPath)) return requestedPath

        // 写入以同目录 rename 落盘，最终分量是软链时会替换链接本身；真正被遍历的是父目录。
        val parent = File(requestedPath).parent ?: "/"
        val fileName = File(requestedPath).name
        require(fileName.isNotEmpty()) { "Path must name a file: $path" }
        val resolvedParent = resolveGuestPath(parent)
        val resolvedTarget = localJoinAbsolute(resolvedParent, fileName)
        require(isResolvedWorkspaceWriteTargetAllowed(layout, requestedPath, resolvedTarget)) {
            "Path '$path' resolves to '$resolvedTarget' outside a no-prompt writable root. " +
                "Use the resolved destination path directly so the normal approval flow can handle it."
        }
        return resolvedTarget
    }

    private fun resolveWritableFolderPath(path: String): String {
        val requestedPath = normalizeAbsolute(path)
        if (!layout.isWritable(requestedPath)) return requestedPath

        val resolvedTarget = resolveGuestPath(requestedPath)
        require(isResolvedWorkspaceWriteTargetAllowed(layout, requestedPath, resolvedTarget)) {
            "Path '$path' resolves to '$resolvedTarget' outside a no-prompt writable root. " +
                "Use the resolved destination path directly so the normal approval flow can handle it."
        }
        return resolvedTarget
    }

    /** 在 PRoot 的 rootfs 和 bind mounts 视角下解析路径，并容忍尚不存在的尾部。 */
    private fun resolveGuestPath(path: String): String {
        val output = runCommand(
            action = "Resolve workspace write path",
            command = canonicalGuestPathCommand(normalizeAbsolute(path)),
            stdin = null,
        ).stdout
        return parseCanonicalGuestPath(output)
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

    private fun runCommand(action: String, command: String, stdin: ByteArray?): WorkspaceCommandResult {
        val result = executeCommand(command, cwd = "", WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS, stdin)
        if (result.timedOut) {
            error("$action timed out")
        }
        if (result.exitCode != 0) {
            val message = result.stderr.ifBlank { result.stdout }.trim()
            error(if (message.isBlank()) "$action failed with exit code ${result.exitCode}" else message)
        }
        if (result.truncated) {
            error("$action output is too large")
        }
        return result
    }

    private companion object {
        private const val TAG = "LocalWorkspaceBackend"
        /** 权限串会拼进 shell 命令, 先限定成 3-4 位八进制 */
        val OCTAL_MODE = Regex("^[0-7]{3,4}$")
    }
}

internal fun localJoinAbsolute(parent: String, name: String): String =
    if (parent == "/") "/$name" else "$parent/$name"

/**
 * 本地后端写文件 shell 命令：同目录临时文件先以 0600 独占创建
 * （umask 077 + noclobber，已存在或为软链时创建失败、不跟随写入），
 * 内容写入期间权限始终 0600，写完再 chmod 到请求模式并原子改名。
 * EXIT trap 统一清理临时文件：cat 写失败（如空间耗尽）不留部分明文，
 * chmod/mv 失败同样清理；改名成功后解除 trap 再输出条目信息。
 * 未指定 mode 时按默认 umask 独占创建（保持通用写入语义），trap 清理
 * 仍覆盖写失败路径。
 */
internal fun localWriteFileCommand(
    displayPath: String,
    targetPath: String,
    tmpPath: String,
    overwrite: Boolean,
    mode: String?,
): String {
    val pathArg = targetPath.shellQuote()
    val tmpArg = tmpPath.shellQuote()
    return """
        if [ -e $pathArg ] && [ ${if (overwrite) 0 else 1} = 1 ]; then
          printf '%s\n' ${"File already exists: $displayPath".shellQuote()} >&2
          exit 1
        fi
        if [ -e $pathArg ] && [ ! -f $pathArg ]; then
          printf '%s\n' ${"Path is not a file: $displayPath".shellQuote()} >&2
          exit 1
        fi
        parent=${'$'}(dirname -- $pathArg) || exit 1
        mkdir -p -- "${'$'}parent" || exit 1
        tmp_file=$tmpArg
        trap 'rm -f -- "${'$'}tmp_file"' EXIT
        ${if (mode != null) "( umask 077; set -C; : > $tmpArg ) || exit 1" else "( set -C; : > $tmpArg ) || exit 1"}
        cat > $tmpArg || exit 1
        ${mode?.let { "chmod $it -- $tmpArg || exit 1" }.orEmpty()}
        mv -f -- $tmpArg $pathArg || exit 1
        trap - EXIT
        ${statEntryCommand(displayPath)}
    """.trimIndent()
}

/**
 * 生成在 rootfs 内解析写路径的 shell 命令，输出格式见 [parseCanonicalGuestPath]。
 *
 * 不用 `realpath -m` / `readlink -m`：busybox（Alpine rootfs）不支持 `-m`。
 * 改为只用 POSIX 能力：从目标向上找最近一个已存在的祖先，目录用 `cd -P && pwd -P`
 * 取规范路径，已存在的非目录（文件/软链，含悬空软链）先规范其父目录、软链再用
 * `readlink -f`（GNU 与 busybox 都支持）跟随，最后拼回不存在的尾部。
 * 入参已经过 [normalizeAbsolute] 词法规范化，尾部不含 `.`/`..`，且尾部各级都不存在
 * （不可能是软链），所以结果与 `realpath -m` 对同一入参等价。
 * 解析失败（如软链链条无法跟随）时 exit 1，按失败处理（fail closed）。
 */
internal fun canonicalGuestPathCommand(normalizedPath: String): String {
    val quotedPath = normalizedPath.shellQuote()
    return """
        printf '%s\n' 'RKH_CANONICAL_PATH_BEGIN'
        cur=$quotedPath
        tail=''
        while :; do
          if [ -d "${'$'}cur" ]; then
            base=${'$'}(cd -P -- "${'$'}cur" && pwd -P) || exit 1
            break
          fi
          if [ -e "${'$'}cur" ] || [ -L "${'$'}cur" ]; then
            if [ -L "${'$'}cur" ]; then
              base=${'$'}(readlink -f -- "${'$'}cur") || exit 1
            else
              dir=${'$'}{cur%/*}
              [ -n "${'$'}dir" ] || dir=/
              dir=${'$'}(cd -P -- "${'$'}dir" && pwd -P) || exit 1
              base="${'$'}{dir%/}/${'$'}{cur##*/}"
            fi
            [ -n "${'$'}base" ] || exit 1
            break
          fi
          tail="/${'$'}{cur##*/}${'$'}tail"
          cur=${'$'}{cur%/*}
          [ -n "${'$'}cur" ] || cur=/
        done
        if [ -n "${'$'}tail" ]; then
          resolved="${'$'}{base%/}${'$'}tail"
        else
          resolved=${'$'}base
        fi
        printf '%s\n' "${'$'}resolved"
        printf '%s\n' 'RKH_CANONICAL_PATH_END'
    """.trimIndent()
}

/** Parse the bounded marker pair emitted by the rootfs realpath command. */
internal fun parseCanonicalGuestPath(output: String): String {
    val beginMarker = "RKH_CANONICAL_PATH_BEGIN"
    val endMarker = "RKH_CANONICAL_PATH_END"
    val begin = output.indexOf(beginMarker)
    require(begin >= 0) { "Could not verify the resolved workspace write path" }
    val end = output.indexOf(endMarker, startIndex = begin + beginMarker.length)
    require(end > begin) { "Could not verify the resolved workspace write path" }
    val resolved = output.substring(begin + beginMarker.length, end).trim('\n', '\r')
    require(resolved.isNotBlank() && !resolved.contains('\n') && !resolved.contains('\r')) {
        "Could not verify the resolved workspace write path"
    }
    return normalizeAbsolute(resolved)
}
