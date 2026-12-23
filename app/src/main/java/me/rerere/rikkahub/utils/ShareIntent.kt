package me.rerere.rikkahub.utils

import android.content.Intent
import android.net.Uri
import android.os.Build
import java.security.SecureRandom

private const val MAX_SHARED_IMAGES = 9

/** 上限取导航参数 Base64 编码后仍远低于 Binder 事务上限的量级。 */
internal const val MAX_SHARED_TEXT_CHARS = 100_000
private const val MAX_SHARED_HTML_CHARS = 512_000

internal fun normalizeSharedUris(uris: List<String>): List<String> =
    normalizeSharedStreams(uris).uris

/** Shared streams after de-duplication and the cap, plus how many were dropped by the cap. */
internal data class SharedStreams(val uris: List<String>, val droppedCount: Int)

internal fun normalizeSharedStreams(uris: List<String>): SharedStreams {
    val distinct = uris.filter { it.isNotBlank() }.distinct()
    return SharedStreams(
        uris = distinct.take(MAX_SHARED_IMAGES),
        droppedCount = (distinct.size - MAX_SHARED_IMAGES).coerceAtLeast(0),
    )
}

/**
 * 外部应用分享进来的附件引用是否可接受。
 *
 * 本应用以自己的身份读取附件并复制落盘，因此指向本应用自身 provider 的引用
 * 必须拒绝：发送方无权读取的内容不能借本应用的身份进入附件流程。`file://`
 * 引用同理，落在本应用私有目录内的路径拒绝，目录外的保留（旧应用仍可能
 * 分享外部存储路径，读不到时复制环节会给出可见提示）。
 */
internal fun isAcceptableSharedStream(
    uri: String,
    ownPackage: String,
    privatePathPrefixes: List<String>,
): Boolean {
    val schemeEnd = uri.indexOf(':')
    if (schemeEnd <= 0) return false
    val scheme = uri.substring(0, schemeEnd).lowercase()
    val rest = uri.substring(schemeEnd + 1)
    return when (scheme) {
        "content", "android.resource" -> {
            val authority = parseAuthority(rest) ?: return false
            authority != ownPackage && !authority.startsWith("$ownPackage.")
        }
        "file" -> {
            val path = normalizeFilePath(rest) ?: return false
            privatePathPrefixes.none { prefix ->
                val normalizedPrefix = prefix.trimEnd('/')
                path == normalizedPrefix || path.startsWith("$normalizedPrefix/")
            }
        }
        else -> false
    }
}

private fun parseAuthority(rest: String): String? {
    if (!rest.startsWith("//")) return null
    val afterSlashes = rest.substring(2)
    val end = afterSlashes.indexOfFirst { it == '/' || it == '?' || it == '#' }
    val authority = if (end < 0) afterSlashes else afterSlashes.substring(0, end)
    // authority 可带 userinfo@ 与 :port，比较前剥掉。
    return authority.substringAfterLast('@').substringBefore(':')
        .takeIf { it.isNotBlank() }?.lowercase()
}

/** 解码百分号编码并折叠 `.`/`..` 段，得到可与私有目录前缀比较的路径。 */
private fun normalizeFilePath(rest: String): String? {
    var path = rest.substringBefore('?').substringBefore('#')
    if (path.startsWith("//")) {
        // file://host/path：host 为空或 localhost 时路径从第三个斜杠起。
        val afterSlashes = path.substring(2)
        val slash = afterSlashes.indexOf('/')
        if (slash < 0) return null
        val host = afterSlashes.substring(0, slash)
        if (host.isNotEmpty() && !host.equals("localhost", ignoreCase = true)) return null
        path = afterSlashes.substring(slash)
    }
    if (!path.startsWith("/")) return null
    val segments = mutableListOf<String>()
    for (raw in path.split('/')) {
        val segment = percentDecode(raw)
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
            else -> segments += segment
        }
    }
    return "/" + segments.joinToString("/")
}

private fun percentDecode(value: String): String {
    if (!value.contains('%')) return value
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < value.length) {
        val hex = if (value[i] == '%' && i + 2 < value.length) {
            value.substring(i + 1, i + 3).toIntOrNull(16)
        } else {
            null
        }
        if (hex != null) {
            bytes += hex.toByte()
            i += 3
        } else {
            value[i].toString().toByteArray(Charsets.UTF_8).forEach { bytes += it }
            i++
        }
    }
    return bytes.toByteArray().toString(Charsets.UTF_8)
}

/**
 * 应用内交接的一次性令牌：相机快捷方式把本应用刚创建的文件经分享入口送入，
 * 该引用指向自身 provider、会被外部引用校验拒绝。令牌只存在于进程内，
 * 外部发送方无法伪造；消费后即失效。
 */
internal object InternalShareHandoff {
    const val EXTRA_TOKEN = "me.rerere.rikkahub.extra.INTERNAL_SHARE_TOKEN"

    @Volatile
    private var pending: Pair<String, String>? = null

    fun register(uri: String): String {
        val tokenBytes = ByteArray(16)
        SecureRandom().nextBytes(tokenBytes)
        val token = tokenBytes.joinToString("") { "%02x".format(it) }
        pending = token to uri
        return token
    }

    fun consume(token: String?, uri: String?): Boolean {
        val current = pending ?: return false
        if (token == null || uri == null) return false
        if (current.first != token || current.second != uri) return false
        pending = null
        return true
    }
}

// 标准分享传的是 Uri Parcelable 而非 String；内部快捷方式链路传 String，两种都接受。
internal fun Intent.resolveSharedStreamUri(): String? {
    val uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
    return uri?.toString() ?: getStringExtra(Intent.EXTRA_STREAM)
}

internal fun Intent.resolveSharedStreamUris(): SharedStreams {
    val uris =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
        }
    return normalizeSharedStreams(uris.orEmpty().map { it.toString() })
}

/** 超限截断并附标记，调用方能看出文本不完整。 */
internal fun capSharedText(text: String, maxChars: Int = MAX_SHARED_TEXT_CHARS): String =
    if (text.length <= maxChars) text else text.take(maxChars) + "\n\n[truncated]"

// 分享带 HTML 时转 Markdown 保留样式，否则用纯文本。转换前先限输入大小，
// 避免超长 HTML 在用户操作路径上整段做正则替换。
internal fun Intent.sharedTextAsMarkdown(): String {
    val html = getStringExtra(Intent.EXTRA_HTML_TEXT)
    if (!html.isNullOrBlank()) {
        val markdown = htmlToMarkdown(html.take(MAX_SHARED_HTML_CHARS))
        if (markdown.isNotBlank()) return capSharedText(markdown)
    }
    return capSharedText(getStringExtra(Intent.EXTRA_TEXT).orEmpty())
}
