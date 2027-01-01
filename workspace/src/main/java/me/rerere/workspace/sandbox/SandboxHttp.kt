package me.rerere.workspace.sandbox

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** 沙箱 HTTP 请求。headers 含鉴权头时，传输层不得把它们转发到重定向目标。 */
data class SandboxHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
    }
}

data class SandboxHttpResponse(
    val status: Int,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
) {
    fun bodyText(): String = body.toString(Charsets.UTF_8)

    val isSuccess: Boolean get() = status in 200..299
}

/**
 * 沙箱协议的 HTTP 传输面。抽成接口是为了让协议层单测用 mock 传输
 * 断言请求构造（鉴权头、必传字段、dialect 路径），不依赖真实服务。
 */
fun interface SandboxHttpTransport {
    fun execute(request: SandboxHttpRequest): SandboxHttpResponse
}

/**
 * 流式响应（交互终端的事件流）：响应体不预读，调用方逐帧读取；
 * [close] 断开连接，读线程随之收到 IO 错误。非 2xx 时 [input]
 * 是错误体，调用方读完（有上限）后关闭。
 */
class SandboxStreamResponse(
    val status: Int,
    val input: InputStream,
    private val onClose: () -> Unit,
) : Closeable {
    val isSuccess: Boolean get() = status in 200..299

    override fun close() {
        runCatching { input.close() }
        onClose()
    }
}

/** 流式传输面，与 [SandboxHttpTransport] 分开是为了单测能分别注入假实现。 */
fun interface SandboxStreamTransport {
    fun open(request: SandboxHttpRequest): SandboxStreamResponse
}

/**
 * 流式默认传输：与 [UrlConnectionSandboxTransport] 同样不跟随重定向
 * （请求头带 envd access token）。[SandboxHttpRequest.timeoutMillis]
 * 为读超时，0 表示不限时（终端闲置时事件流长时间无数据）；
 * 连接超时固定用默认超时，避免 0 把建连也放成无限等。
 */
class UrlConnectionSandboxStreamTransport : SandboxStreamTransport {
    override fun open(request: SandboxHttpRequest): SandboxStreamResponse {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        var handedOff = false
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = request.method
            connection.connectTimeout = SandboxHttpRequest.DEFAULT_TIMEOUT_MILLIS.toInt()
            connection.readTimeout = request.timeoutMillis.toInt()
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            val body = request.body
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status in 300..399) {
                throw SandboxApiException(
                    status,
                    "Sandbox endpoint returned a redirect (HTTP $status); " +
                        "redirects are not followed so credentials are never forwarded. " +
                        "Check the endpoint configuration.",
                )
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = SandboxStreamResponse(
                status = status,
                input = stream ?: ByteArrayInputStream(ByteArray(0)),
                onClose = { connection.disconnect() },
            )
            // 响应交出去后连接归调用方关；此前任何失败都在 finally 里断开，不漏连接。
            handedOff = true
            return response
        } finally {
            if (!handedOff) connection.disconnect()
        }
    }
}

/** 沙箱服务返回的非预期响应。message 只带状态与服务文案，不带请求头与凭据。 */
class SandboxApiException(
    val status: Int,
    message: String,
) : IOException(message)

/**
 * 默认传输：HttpURLConnection，且**不跟随重定向**。
 *
 * 请求头里带 API key / envd access token，跟随 3xx 会把凭据转发到
 * Location 指向的任意主机。收到 3xx 一律抛 [SandboxApiException] 明示，
 * 由用户检查 endpoint 配置，不静默改道。
 */
class UrlConnectionSandboxTransport : SandboxHttpTransport {
    override fun execute(request: SandboxHttpRequest): SandboxHttpResponse {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.requestMethod = request.method
            val clampedTimeout = request.timeoutMillis.coerceIn(
                MIN_SANDBOX_TIMEOUT_MS,
                MAX_SANDBOX_TIMEOUT_MS,
            ).toInt()
            connection.connectTimeout = clampedTimeout
            connection.readTimeout = clampedTimeout
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            val body = request.body
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            if (status in 300..399) {
                throw SandboxApiException(
                    status,
                    "Sandbox endpoint returned a redirect (HTTP $status); " +
                        "redirects are not followed so credentials are never forwarded. " +
                        "Check the endpoint configuration.",
                )
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { readCappedBytes(it, MAX_SANDBOX_RESPONSE_BYTES) } ?: ByteArray(0)
            val headers = connection.headerFields.entries
                .filter { it.key != null }
                .associate { (it.key as String) to it.value.joinToString(",") }
            return SandboxHttpResponse(status, headers, bytes)
        } finally {
            connection.disconnect()
        }
    }
}

private const val MIN_SANDBOX_TIMEOUT_MS = 1_000L
private const val MAX_SANDBOX_TIMEOUT_MS = 300_000L
private const val MAX_SANDBOX_RESPONSE_BYTES = 16 * 1024 * 1024

private fun readCappedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        total += n
        if (total > maxBytes) {
            throw IOException("Sandbox HTTP response exceeds $maxBytes bytes limit")
        }
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/**
 * 校验用户填写的沙箱 endpoint：https 任意主机；明文 http 只放行
 * 回环与私网地址（自建服务在内网的常见形态），公网 http 与链路本地元数据网段一律拒绝——
 * API key 会以明文过公网，169.254.0.0/16 会触达云主机元数据服务。返回规范化后的 base（去尾部斜杠）。
 */
fun requireSandboxEndpoint(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    val uri = runCatching { URI(trimmed) }.getOrNull()
        ?: throw SandboxConfigException("Sandbox endpoint is not a valid URL: $raw")
    val scheme = uri.scheme?.lowercase()
    val host = uri.host ?: throw SandboxConfigException("Sandbox endpoint has no host: $raw")
    when (scheme) {
        "https" -> Unit
        "http" -> if (!isLoopbackOrPrivateHost(host)) {
            throw SandboxConfigException(
                "Plain http sandbox endpoint is only allowed for loopback/private hosts; " +
                    "use https for public hosts: $host",
            )
        }

        else -> throw SandboxConfigException("Sandbox endpoint must be an http(s) URL: $raw")
    }
    return trimmed
}

/** 回环 / 私网判定（字面量 IP 与 localhost，不做 DNS 解析；排除 169.254.0.0/16 链路本地元数据网段）。 */
fun isLoopbackOrPrivateHost(host: String): Boolean {
    val normalized = host.lowercase().removeSurrounding("[", "]")
    if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
    if (normalized == "::1") return true
    val parts = normalized.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    val (a, b) = octets[0] to octets[1]
    return a == 127 || // loopback 127.0.0.0/8
        a == 10 || // private 10.0.0.0/8
        (a == 172 && b in 16..31) || // private 172.16.0.0/12
        (a == 192 && b == 168) // private 192.168.0.0/16
}
