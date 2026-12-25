package me.rerere.rikkahub.ui.pages.extensions.workspace

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import java.io.ByteArrayInputStream
import java.io.IOException

/** NodeCheck 脚本落到主机后的结果：远程路径与是否命中已有缓存。 */
internal data class NodeCheckDeployResult(
    val remotePath: String,
    val fromCache: Boolean,
)

/**
 * 经同一条 SSH 连接的 SFTP 通道把 NodeCheck 脚本静默传到主机缓存目录。
 *
 * 旧做法把整段 base64 写进 PTY：终端回显刷满屏幕，Windows 侧命令长度远超
 * cmd 上限、卡在输入行里执行不了。SFTP 不经过终端，没有回显；进度经
 * [onProgress] 回报已传字节，调用方显示百分比。
 *
 * 缓存以内容哈希命名（见 nodeCheckCacheFileName）：同版本脚本已在主机上、
 * 大小一致且读回内容逐字节一致时才命中；同名同大小但内容被改动或损坏时
 * 重新上传覆盖，不把来历不明的内容当脚本执行。脚本更新后文件名变化、
 * 自动重传新版。
 * 上传先落临时名、传完再改名，中途断开只留临时文件，下次命中判定不会把
 * 半截文件当缓存。失败抛异常由调用方明示，不静默。
 */
internal fun deployNodeCheckScript(
    session: Session,
    scriptBytes: ByteArray,
    isWindows: Boolean?,
    onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
): NodeCheckDeployResult {
    val total = scriptBytes.size.toLong()
    // openChannel itself can fail (session dropped, channel limit): keep it inside
    // the IOException mapping below so callers only ever see IOException.
    val channel = try {
        session.openChannel("sftp") as ChannelSftp
    } catch (e: JSchException) {
        throw IOException(e.message ?: "SSH transfer failed", e)
    }
    try {
        channel.connect(15_000)
        val home = channel.home?.trimEnd('/')?.takeIf { it.isNotBlank() }
            ?: throw IOException("could not resolve remote home directory")
        val dir = home + "/" + nodeCheckCacheDirRelative(isWindows)
        channel.mkdirsLiteral(dir)
        val target = dir + "/" + nodeCheckCacheFileName(scriptBytes, isWindows)
        val existing = channel.statOrNullLiteral(target)
        val cacheShapeMatches = existing != null && !existing.isDir && existing.size == total
        if (cacheShapeMatches && channel.cacheContentMatches(target, scriptBytes)) {
            onProgress(total, total)
            return NodeCheckDeployResult(remotePath = target, fromCache = true)
        }
        val part = target + ".part-" + java.util.UUID.randomUUID().toString().replace("-", "")
        try {
            uploadPart(channel, part, target, scriptBytes, existing != null, onProgress)
        } catch (e: SftpException) {
            runCatching { channel.rm(part.sftpLiteralPath()) }
            throw IOException(e.message ?: "SFTP transfer failed", e)
        } catch (e: JSchException) {
            runCatching { channel.rm(part.sftpLiteralPath()) }
            throw IOException(e.message ?: "SSH transfer failed", e)
        } catch (e: IOException) {
            runCatching { channel.rm(part.sftpLiteralPath()) }
            throw e
        }
        if (isWindows != true) {
            // 脚本经 bash 显式执行，不依赖可执行位；收紧到仅属主可读即可，
            // 失败不阻断体检（文件已完整落地）。
            runCatching { channel.chmod(0b110_000_000, target.sftpLiteralPath()) }
        }
        onProgress(total, total)
        return NodeCheckDeployResult(remotePath = target, fromCache = false)
    } catch (e: SftpException) {
        throw IOException(e.message ?: "SFTP transfer failed", e)
    } catch (e: JSchException) {
        throw IOException(e.message ?: "SSH transfer failed", e)
    } finally {
        runCatching { channel.disconnect() }
    }
}

/** 上传到临时名并改名落位：进度经 [onProgress] 回报，失败由调用方清临时文件。 */
private fun uploadPart(
    channel: ChannelSftp,
    part: String,
    target: String,
    scriptBytes: ByteArray,
    targetExists: Boolean,
    onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
) {
    val total = scriptBytes.size.toLong()
    var sent = 0L
    val monitor = object : SftpProgressMonitor {
        override fun init(op: Int, src: String?, dest: String?, max: Long) = Unit

        override fun count(count: Long): Boolean {
            sent += count
            onProgress(sent.coerceAtMost(total), total)
            return true
        }

        override fun end() = Unit
    }
    channel.put(
        ByteArrayInputStream(scriptBytes),
        part.sftpLiteralPath(),
        monitor,
        ChannelSftp.OVERWRITE,
    )
    // 目标可能是旧的半截/损坏文件（大小对不上才走到这里）：先删再改名，
    // 避免 rename 在部分 SFTP 服务端上因目标存在而失败。
    if (targetExists) {
        runCatching { channel.rm(target.sftpLiteralPath()) }
    }
    channel.rename(part.sftpLiteralPath(), target.sftpLiteralPath())
}

/**
 * 读回缓存文件并与本地脚本逐字节比对：文件名里的哈希只说明它本应是什么，
 * 不证明主机上的内容没被改动。读回失败按未命中处理，走重新上传自愈；
 * 上传再失败时由上传路径抛错明示。读取上限为脚本大小加一字节，
 * 文件在 stat 之后变大也不会无界读入。
 */
private fun ChannelSftp.cacheContentMatches(target: String, scriptBytes: ByteArray): Boolean =
    runCatching {
        get(target.sftpLiteralPath()).use { input ->
            nodeCheckCacheContentMatches(scriptBytes, input.readNBytesBounded(scriptBytes.size + 1))
        }
    }.getOrDefault(false)

/** 缓存内容判定：长度与逐字节内容都一致才算命中。 */
internal fun nodeCheckCacheContentMatches(expected: ByteArray, actual: ByteArray): Boolean =
    expected.size == actual.size &&
        java.security.MessageDigest.isEqual(expected, actual)

/**
 * 有上限的字节收集器：超过 [limit] 的部分丢弃并记溢出，调用方据此判定
 * 内容不匹配。缓存读回校验用它，避免文件在大小探测后被换成大文件时无界读入。
 */
internal class BoundedByteSink(private val limit: Int) : java.io.OutputStream() {
    private val out = java.io.ByteArrayOutputStream()
    var overflowed: Boolean = false
        private set

    override fun write(b: Int) {
        if (out.size() < limit) out.write(b) else overflowed = true
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        val room = limit - out.size()
        when {
            room <= 0 -> overflowed = true
            len <= room -> out.write(b, off, len)
            else -> {
                out.write(b, off, room)
                overflowed = true
            }
        }
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

private fun java.io.InputStream.readNBytesBounded(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var remaining = limit
    while (remaining > 0) {
        val read = read(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}

/** JSch 的 stat/put/rm/rename/mkdir 会把路径里的通配符展开，转义后按字面处理。 */
internal fun String.sftpLiteralPath(): String =
    replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?")
        .replace("[", "\\[").replace("]", "\\]")

private fun ChannelSftp.statOrNullLiteral(path: String) = try {
    stat(path.sftpLiteralPath())
} catch (e: SftpException) {
    if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
}

/** 逐级创建目录，已存在的跳过；路径段按字面处理，不做通配符展开。 */
private fun ChannelSftp.mkdirsLiteral(dir: String) {
    var current = if (dir.startsWith("/")) "" else "."
    dir.split('/').filter { it.isNotEmpty() }.forEach { segment ->
        current += "/$segment"
        val attrs = statOrNullLiteral(current)
        if (attrs == null) {
            mkdir(current.sftpLiteralPath())
        } else if (!attrs.isDir) {
            throw IOException("Not a directory: $current")
        }
    }
}
