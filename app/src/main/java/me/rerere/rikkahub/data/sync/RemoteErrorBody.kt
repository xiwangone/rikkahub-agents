package me.rerere.rikkahub.data.sync

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable

/** 远端错误正文最多读取的字节数：诊断够用，不让异常大的错误页占满内存。 */
internal const val MAX_REMOTE_ERROR_BODY_BYTES = 8 * 1024

/**
 * 限长读取远端错误正文并脱敏。服务端可能回显身份信息、带参数的地址或
 * 诊断字段，原文不进日志与异常；只保留状态码与脱敏后的截断文本。
 */
internal suspend fun HttpResponse.readSanitizedErrorBody(): String {
    val channel = bodyAsChannel()
    val buffer = ByteArray(MAX_REMOTE_ERROR_BODY_BYTES)
    var total = 0
    while (total < buffer.size) {
        val count = channel.readAvailable(buffer, total, buffer.size - total)
        if (count < 0) break
        total += count
    }
    return sanitizeRemoteErrorBody(String(buffer, 0, total, Charsets.UTF_8))
}

/** 脱敏并截断远端错误文本：去掉 URL 查询串与常见凭据形态。 */
internal fun sanitizeRemoteErrorBody(raw: String, maxChars: Int = 2048): String {
    var text = raw
    // URL 查询串常带签名参数：只保留到 ? 之前。
    text = text.replace(Regex("""(https?://[^\s"'<>?]+)\?[^\s"'<>]*"""), "$1?…")
    // Authorization / Basic / Bearer 凭据形态。
    text = text.replace(
        Regex("""(?i)(authorization\s*[:=]\s*)[^\s,;]+(\s+[^\s,;]+)?"""),
        "$1***",
    )
    text = text.replace(Regex("""(?i)\b(basic|bearer)\s+[A-Za-z0-9+/=._-]+"""), "$1 ***")
    // key=value 形态的敏感字段。
    text = text.replace(
        Regex("""(?i)\b(api[_-]?key|access[_-]?key|secret|token|password|signature)\s*[:=]\s*[^\s,;&"']+"""),
        "$1=***",
    )
    val trimmed = text.trim()
    return if (trimmed.length <= maxChars) trimmed else trimmed.take(maxChars) + "…"
}
