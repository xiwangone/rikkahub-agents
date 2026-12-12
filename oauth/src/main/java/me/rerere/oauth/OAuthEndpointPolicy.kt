package me.rerere.oauth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * OAuth 端点传输安全策略。
 *
 * OAuth metadata and credentials use HTTPS by default; HTTP is allowed on loopback.
 * A per-MCP-server opt-in can enable remote HTTP, which may expose or alter OAuth traffic.
 */
object OAuthEndpointPolicy {

    data class RequestOptions(val allowInsecureHttp: Boolean)

    /** HTTPS is allowed; HTTP is limited to loopback unless the user opted in for this server. */
    fun isAllowedEndpoint(url: String, allowInsecureHttp: Boolean = false): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return when (parsed.scheme) {
            "https" -> true
            "http" -> allowInsecureHttp || isLoopbackHost(parsed.host)
            else -> false
        }
    }

    /** Validate an OAuth endpoint before a request is sent or credentials are used. */
    fun requireAllowedEndpoint(
        url: String,
        label: String,
        allowInsecureHttp: Boolean = false,
    ): String {
        val parsed = url.toHttpUrlOrNull()
            ?: error("Invalid OAuth $label URL: $url")
        if (!isAllowedEndpoint(url, allowInsecureHttp)) {
            error(
                "Refusing insecure OAuth $label over ${parsed.scheme}://${parsed.host}: " +
                    "https is required (http is allowed only for loopback unless enabled in MCP settings)"
            )
        }
        return url
    }

    /** Guard OAuth discovery requests against HTTPS-to-HTTP redirects unless the user opted in. */
    fun guardedClient(client: OkHttpClient): OkHttpClient =
        client.newBuilder()
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                val options = request.tag(RequestOptions::class.java)
                val location = response.header("Location")
                if (options != null && response.code in 300..399 && !location.isNullOrBlank() &&
                    shouldBlockRedirect(request.url.toString(), location, options.allowInsecureHttp)
                ) {
                    response.close()
                    throw IOException("Refusing OAuth redirect from HTTPS to HTTP")
                }
                response
            }
            .build()

    fun tagRequest(builder: Request.Builder, allowInsecureHttp: Boolean): Request.Builder =
        builder.tag(RequestOptions::class.java, RequestOptions(allowInsecureHttp))

    /** HTTPS-to-HTTP redirects are denied by default; safe upgrades and same-scheme redirects remain allowed. */
    fun shouldBlockRedirect(
        fromUrl: String,
        location: String,
        allowInsecureHttp: Boolean = false,
    ): Boolean {
        if (allowInsecureHttp) return false
        val from = fromUrl.toHttpUrlOrNull() ?: return false
        val target = from.resolve(location) ?: return false
        return from.scheme == "https" && target.scheme == "http"
    }

    /**
     * 元数据声明的 issuer 必须与发现来源一致（RFC 8414 §3.3），
     * 防止被劫持的元数据把流程引到另一台授权服务器。
     * 元数据未声明 issuer 时不拦截，端点本身仍受 [requireAllowedEndpoint] 约束。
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
