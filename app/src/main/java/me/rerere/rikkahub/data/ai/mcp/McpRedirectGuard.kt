package me.rerere.rikkahub.data.ai.mcp

import me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.ProtocolException
import java.util.Locale

/**
 * Redirect policy for the MCP HTTP client.
 *
 * The configured server URL is validated when the server is added, but a
 * redirect can send the follow-up request somewhere else entirely. Every
 * hop is therefore re-checked before it is sent:
 *
 * - Same-origin hops pass as before.
 * - Cross-host hops are re-checked with the same rules as a configured
 *   URL: http/https only, and loopback targets are refused in a headless
 *   context. A self-hosted LAN or tailnet server stays reachable,
 *   including via a cross-host redirect, in an interactive context.
 * - An https-to-http downgrade hop is refused unless the user enabled
 *   the downgrade switch in network settings; the cleartext gate on this
 *   client still applies its own per-hop approval on top.
 * - Credential headers never follow a redirect to another origin (the
 *   plain http-to-https upgrade on the same host keeps them, matching
 *   the cleartext gate). OkHttp itself only strips `Authorization`, so
 *   custom api-key style headers need this too.
 *
 * A refused hop fails the call with an explicit error naming both
 * origins; nothing is silently dropped or silently followed.
 */
internal data class McpRedirectDecision(
    val allowed: Boolean,
    val stripCredentialHeaders: Boolean,
    val reason: String? = null,
)

internal fun mcpRedirectDecision(
    from: HttpUrl,
    to: HttpUrl,
    headless: Boolean,
    allowHttpsDowngrade: Boolean,
): McpRedirectDecision {
    if (to.scheme != "http" && to.scheme != "https") {
        return McpRedirectDecision(
            allowed = false,
            stripCredentialHeaders = true,
            reason = "redirect target scheme '${to.scheme}' is not http or https",
        )
    }
    if (from.scheme == "https" && to.scheme == "http" && !allowHttpsDowngrade) {
        return McpRedirectDecision(
            allowed = false,
            stripCredentialHeaders = true,
            reason = "https to http redirect downgrade is refused; " +
                "configure the http endpoint directly, or enable the downgrade switch " +
                "in network settings",
        )
    }
    val sameOrigin = from.scheme == to.scheme && from.host == to.host && from.port == to.port
    if (!sameOrigin && headless && McpUrlGuard.isLoopback(to.host)) {
        return McpRedirectDecision(
            allowed = false,
            stripCredentialHeaders = true,
            reason = "redirect to loopback host ${to.host} requires an interactive context; " +
                "this call is headless",
        )
    }
    // The common http:80 -> https:443 upgrade on one host keeps headers;
    // any other origin change strips credential headers.
    val defaultPortUpgrade = from.scheme == "http" && from.port == 80 &&
        to.scheme == "https" && to.port == 443 && from.host == to.host
    return McpRedirectDecision(
        allowed = true,
        stripCredentialHeaders = !sameOrigin && !defaultPortUpgrade,
    )
}

private val camelCaseBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])")

/**
 * True for header names that carry a credential or session value, matched
 * by hyphen/underscore/camelCase segment so custom names (`X-Api-Key`,
 * `authToken`) are covered without a fixed vendor list.
 */
internal fun mcpIsCredentialHeaderName(name: String): Boolean {
    val segments = name
        .replace(camelCaseBoundary, "-")
        .lowercase(Locale.ROOT)
        .split('-', '_')
    return segments.any {
        it in setOf(
            "auth", "authorization", "bearer", "token", "secret", "password", "passwd",
            "credential", "credentials", "key", "apikey", "cookie", "session",
        )
    }
}

private fun originLabel(url: HttpUrl): String = "${url.scheme}://${url.host}:${url.port}"

/**
 * Follows redirects manually (the client's own following is disabled) so
 * each hop passes [mcpRedirectDecision] before any connection to the new
 * target is opened. Method and body rewriting follows OkHttp's redirect
 * rules. Non-redirect responses, including SSE streams, pass through
 * untouched.
 */
internal class McpRedirectGuardInterceptor(
    private val headlessProvider: () -> Boolean,
    private val allowHttpsDowngradeProvider: () -> Boolean,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var redirects = 0
        while (true) {
            val response = chain.proceed(request)
            val location = response.header("Location")
            if (response.code !in REDIRECT_CODES || location == null) return response
            val target = request.url.resolve(location) ?: return response
            if (response.code in listOf(307, 308) && request.body?.isOneShot() == true) {
                return response
            }
            val decision = mcpRedirectDecision(
                from = request.url,
                to = target,
                headless = headlessProvider(),
                allowHttpsDowngrade = allowHttpsDowngradeProvider(),
            )
            if (!decision.allowed) {
                response.close()
                throw IOException(
                    "MCP redirect blocked: ${originLabel(request.url)} -> " +
                        "${originLabel(target)}: ${decision.reason}"
                )
            }
            if (++redirects > MAX_REDIRECTS) {
                response.close()
                throw ProtocolException("Too many follow-up requests: $redirects")
            }
            request = followUp(request, response.code, target, decision.stripCredentialHeaders)
            response.close()
        }
    }

    private fun followUp(
        request: Request,
        code: Int,
        target: HttpUrl,
        stripCredentialHeaders: Boolean,
    ): Request {
        val builder = request.newBuilder().url(target)
        if (stripCredentialHeaders) {
            request.headers.names()
                .filter { mcpIsCredentialHeaderName(it) }
                .forEach { builder.removeHeader(it) }
        }
        if (redirectsToGet(request.method, code)) {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        } else {
            builder.method(request.method, request.body)
        }
        return builder.build()
    }

    /** OkHttp's redirect method rules: 301/302/303 become GET, 307/308 keep the method. */
    private fun redirectsToGet(method: String, code: Int): Boolean = when (code) {
        303 -> method != "PROPFIND"
        307, 308 -> false
        else -> method != "PROPFIND" && method != "QUERY"
    }

    private companion object {
        const val MAX_REDIRECTS = 20
        val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
    }
}
