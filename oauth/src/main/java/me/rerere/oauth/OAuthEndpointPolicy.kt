package me.rerere.oauth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * OAuth 端点传输安全策略。
 *
 * 授权码、PKCE verifier、client_secret 与 refresh token 只允许发往 https 端点；
 * http 仅放行 loopback（本机开发/测试的授权服务器不出设备，没有中间人面）。
 * 局域网 http 端点一律拒绝：发现元数据可被劫持指向攻击者地址，
 * 局域网地址本身不构成可信边界，且当前授权流程没有显式确认交互面。
 */
object OAuthEndpointPolicy {

    /** 端点是否可承载 OAuth 凭证：https，或 loopback 上的 http。 */
    fun isSecureEndpoint(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return when (parsed.scheme) {
            "https" -> true
            "http" -> isLoopbackHost(parsed.host)
            else -> false
        }
    }

    /**
     * 校验端点可承载 OAuth 凭证，不合规时抛带原因的 [IllegalStateException]，
     * 调用方不得静默吞掉后改走其它地址。
     */
    fun requireSecureEndpoint(url: String, label: String): String {
        val parsed = url.toHttpUrlOrNull()
            ?: error("Invalid OAuth $label URL: $url")
        if (!isSecureEndpoint(url)) {
            error(
                "Refusing insecure OAuth $label over ${parsed.scheme}://${parsed.host}: " +
                    "https is required (http is only allowed for loopback)"
            )
        }
        return url
    }

    /**
     * 元数据声明的 issuer 必须与发现来源一致（RFC 8414 §3.3），
     * 防止被劫持的元数据把流程引到另一台授权服务器。
     * 元数据未声明 issuer 时不拦截，端点本身仍受 [requireSecureEndpoint] 约束。
     */
    fun requireIssuerMatch(expectedIssuer: String, metadataIssuer: String?) {
        if (metadataIssuer.isNullOrBlank()) return
        val expected = normalizeIssuer(expectedIssuer)
        val actual = normalizeIssuer(metadataIssuer)
        if (expected == null || actual == null || expected != actual) {
            error(
                "OAuth issuer mismatch: metadata declares $metadataIssuer " +
                    "but discovery started from $expectedIssuer"
            )
        }
    }

    private fun normalizeIssuer(issuer: String): String? {
        val url = issuer.toHttpUrlOrNull() ?: return null
        val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
        val path = url.encodedPath.trimEnd('/')
        return "${url.scheme}://${url.host}$port$path"
    }

    private fun isLoopbackHost(host: String): Boolean {
        val normalized = host.trim('[', ']').lowercase()
        if (normalized == "localhost" || normalized == "::1") return true
        val parts = normalized.split('.')
        return parts.size == 4 &&
            parts[0] == "127" &&
            parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }
    }
}
