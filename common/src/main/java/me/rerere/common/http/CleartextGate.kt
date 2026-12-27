package me.rerere.common.http

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale

/**
 * Application-layer policy for plain-http (cleartext) requests.
 *
 * The platform is configured to permit cleartext so that user-configured
 * endpoints on the local network keep working; this gate is where the
 * decision is actually made:
 *
 * - Loopback, private, link-local and `.local` mDNS hosts go through
 *   without asking. They are the self-hosted services the cleartext
 *   allowance exists for, and the traffic stays on the local link.
 * - Any other http host needs an approval decision from the app layer
 *   (see [handler]). Without a handler, or when the handler refuses,
 *   the request fails with [CleartextDeniedException] instead of being
 *   sent. Nothing is silently dropped or silently allowed.
 * - https is never gated here.
 *
 * Host classification is by literal form only and never resolves DNS:
 * the decision must be deterministic and must not depend on resolver
 * state. A public name that happens to resolve to a private address
 * still needs approval; that is the safe direction.
 */
object CleartextGate {

    /**
     * Approval decision for one public cleartext host and effective
     * [port], installed by the app layer at startup. Returns true when
     * the request may proceed. Implementations may block the calling
     * thread while the user decides, so this is only ever invoked from
     * network threads. A null handler (app layer not installed yet,
     * e.g. a unit test) denies public cleartext.
     */
    @Volatile
    var handler: ((host: String, port: Int, prompt: Boolean) -> Boolean)? = null

    /**
     * Explicit user opt-in (settings switch, default off) to follow
     * https-to-http redirect downgrades. When on, the downgrade hop
     * still passes the normal cleartext policy for its target (private
     * hosts direct, public hosts by approval) and credential headers
     * are still stripped on origin change; same-origin downgrade
     * traffic itself goes out in plain text, which is the risk the
     * switch text states.
     */
    @Volatile
    var allowHttpsDowngrade: Boolean = false

    /** True when [host] may use plain http without an approval decision. */
    fun isDirectCleartextHost(host: String): Boolean {
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return false
        if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
        if (normalized == "local" || normalized.endsWith(".local")) return true
        if (normalized.contains(':')) return isDirectIpv6(normalized)
        val ipv4 = parseNumericIpv4(normalized) ?: return false
        return isDirectIpv4(ipv4)
    }

    /** Lowercase, unbracketed, trailing-dot-free host form used as approval key. */
    fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.ROOT)

    /**
     * Gate one request target. Returns normally when the request may be
     * sent; throws [CleartextDeniedException] with an explicit reason
     * otherwise. [scheme] other than http always passes. [port] is the
     * effective port (the scheme default when the URL omits it): an
     * approval covers one host and port, not every service on the host.
     */
    fun requireAllowed(scheme: String, host: String, port: Int = 80, prompt: Boolean = true) {
        if (!scheme.equals("http", ignoreCase = true)) return
        val normalized = normalizeHost(host)
        if (isDirectCleartextHost(normalized)) return
        val decide = handler
            ?: throw CleartextDeniedException(
                normalized,
                "cleartext approval is not available yet",
            )
        if (!decide(normalized, port, prompt)) {
            throw CleartextDeniedException(
                normalized,
                "plain http to this host was not approved",
            )
        }
    }

    private fun isDirectIpv4(address: Long): Boolean {
        val a = (address shr 24).toInt()
        val b = (address shr 16).toInt() and 0xFF
        return a == 127 || // loopback 127.0.0.0/8
            a == 10 || // private 10.0.0.0/8
            (a == 172 && b in 16..31) || // private 172.16.0.0/12
            (a == 192 && b == 168) || // private 192.168.0.0/16
            (a == 100 && b in 64..127) || // CGNAT 100.64.0.0/10 (tailnet)
            (a == 169 && b == 254) || // link-local 169.254.0.0/16
            address == 0L // 0.0.0.0, this host
    }

    private fun isDirectIpv6(host: String): Boolean {
        val literal = host.substringBefore('%')
        val address = try {
            // Literal only: a host containing ':' is never a DNS name, so
            // getByName parses without any resolver traffic.
            InetAddress.getByName(literal)
        } catch (e: UnknownHostException) {
            return false
        }
        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isAnyLocalAddress
        ) {
            return true
        }
        val bytes = address.address
        if (bytes.size == 16) {
            val first = bytes[0].toInt() and 0xFF
            // Unique-local fc00::/7 is not covered by isSiteLocalAddress.
            if (first and 0xFE == 0xFC) return true
            // IPv4-mapped ::ffff:a.b.c.d follows the IPv4 ranges.
            val mapped = bytes.take(10).all { it.toInt() == 0 } &&
                bytes[10].toInt() == -1 && bytes[11].toInt() == -1
            if (mapped) {
                var ipv4 = 0L
                for (i in 12 until 16) ipv4 = (ipv4 shl 8) or (bytes[i].toLong() and 0xFF)
                return isDirectIpv4(ipv4)
            }
        }
        return false
    }

    /**
     * Parse an IPv4 literal in the numeric forms a resolver accepts
     * (inet_aton: 1-4 parts, decimal / octal / hex), so `2130706433`,
     * `127.1` and `0x7f000001` classify as 127.0.0.1 instead of slipping
     * through as a "hostname". Returns the 32-bit address, or null when
     * [host] is not such a literal.
     */
    internal fun parseNumericIpv4(host: String): Long? {
        if (host.isEmpty() || host.contains(':')) return null
        val parts = host.split('.')
        if (parts.size > 4) return null
        val values = LongArray(parts.size)
        for ((index, part) in parts.withIndex()) {
            values[index] = parseNumericPart(part) ?: return null
        }
        val lastBits = (4 - (values.size - 1)) * 8
        if (values.dropLast(1).any { it > 0xFF } || values.last() >= (1L shl lastBits)) {
            return null
        }
        var result = values.last()
        values.dropLast(1).forEachIndexed { index, value ->
            result = result or (value shl (24 - index * 8))
        }
        return result
    }

    private fun parseNumericPart(part: String): Long? {
        if (part.isEmpty()) return null
        val parsed = when {
            part.startsWith("0x", ignoreCase = true) ->
                part.substring(2).takeIf { it.isNotEmpty() }?.toLongOrNull(16)
            part.length > 1 && part.startsWith("0") -> part.toLongOrNull(8)
            part.all { it.isDigit() } -> part.toLongOrNull(10)
            else -> null
        } ?: return null
        return parsed.takeIf { it >= 0 }
    }
}

/** A plain-http request was refused by [CleartextGate]; [host] names the target. */
class CleartextDeniedException(
    val host: String,
    reason: String,
) : IOException(
    "Cleartext http to $host was blocked: $reason. " +
        "Approve this host in the app to allow plain http, or use https.",
)

/** Exact target whose cleartext use was approved for this call. */
private data class CleartextApprovedTarget(val scheme: String, val host: String, val port: Int)

/** Marks a request whose exact cleartext target was already approved for this call. */
private class CleartextApprovedTag(val target: CleartextApprovedTarget)

private fun cleartextApprovedTarget(url: okhttp3.HttpUrl) =
    CleartextApprovedTarget(url.scheme, CleartextGate.normalizeHost(url.host), url.port)

/** Origin (scheme + host + port) of the first hop, kept across redirect hops. */
private class CleartextOriginTag(val scheme: String, val host: String, val port: Int)

/** Scheme of the previous hop in this call, updated by the network interceptor. */
private class CleartextPreviousHopTag(val scheme: String)

/**
 * Header names that carry a credential or session value. Matched by
 * hyphen/underscore/camelCase segment so custom names (`X-Api-Key`,
 * `X-Auth-Token`, `authToken`, `X-Session-Id`) are covered without a
 * fixed list of vendor names.
 */
private val camelCaseBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])")

private val CREDENTIAL_HEADER_SEGMENTS = setOf(
    "auth", "authorization", "bearer", "token", "secret", "password", "passwd",
    "credential", "credentials", "key", "apikey", "cookie", "session",
    "signature", "jwt", "csrf", "xsrf",
)

private val CREDENTIAL_HEADER_COMPOUNDS = setOf(
    "authtoken", "accesstoken", "refreshtoken", "apitoken", "sessionid",
    "accesskey", "secretkey", "privatekey", "xauth", "xcsrf",
)

internal fun isCredentialHeaderName(name: String): Boolean {
    val lower = name.lowercase(Locale.ROOT)
    val segments = name
        .replace(camelCaseBoundary, "-")
        .lowercase(Locale.ROOT)
        .split('-', '_')
    if (segments.any { it in CREDENTIAL_HEADER_SEGMENTS }) return true
    val compact = lower.replace("-", "").replace("_", "")
    return CREDENTIAL_HEADER_COMPOUNDS.any { compact.contains(it) }
}

/**
 * Refuse an https-to-http redirect downgrade within one call. Stripping
 * known credential headers is not enough: a custom header name the
 * segment match does not recognize, or a request body preserved by a
 * 307/308 hop, would still go out in plain text -- including to a
 * private host or a host previously approved for plain http, neither of
 * which asked for this call's credentials. The failure is explicit so
 * the endpoint can be reconfigured directly as http (where the normal
 * private-host / approval policy applies) instead of silently sending
 * an unauthenticated or plain-text request.
 */
internal fun requireNoHttpsDowngrade(request: Request) {
    // Compare adjacent hops, not just the first hop: an approved http
    // request that upgrades to https mid-call must not come back to
    // plain http on a later hop. The previous-hop tag is refreshed by
    // the network interceptor on every hop it lets through; before the
    // first network hop the origin tag is the previous scheme.
    if (CleartextGate.allowHttpsDowngrade) return
    val previousScheme = request.tag(CleartextPreviousHopTag::class.java)?.scheme
        ?: request.tag(CleartextOriginTag::class.java)?.scheme
        ?: return
    val url = request.url
    if (previousScheme == "https" && url.scheme == "http") {
        throw CleartextDeniedException(
            CleartextGate.normalizeHost(url.host),
            "https to http redirect downgrade is refused; " +
                "configure the http endpoint directly if plain http is intended, " +
                "or enable https downgrade redirects in network settings",
        )
    }
}

/**
 * Whether a redirect hop leaves the first hop's origin. A same-host
 * http:80 -> https:443 upgrade counts as the same origin, so credential
 * headers survive the common "redirect plain http to https" setup; any
 * other port change (or a host change) is still cross-origin.
 */
internal fun isCrossOriginHop(
    originScheme: String,
    originHost: String,
    originPort: Int,
    scheme: String,
    host: String,
    port: Int,
): Boolean {
    if (CleartextGate.normalizeHost(host) != originHost) return true
    if (port == originPort) return false
    val defaultPortUpgrade = originScheme == "http" && originPort == 80 && scheme == "https" && port == 443
    return !defaultPortUpgrade
}

/**
 * Drop credential headers when a redirect leaves the origin host or
 * port. OkHttp itself only strips `Authorization` on a host change, so
 * a custom credential header would otherwise be forwarded to the
 * redirect target. The approval decision for the target host is
 * unchanged; only the credential headers do not follow.
 */
internal fun stripCredentialHeadersOnRedirect(request: Request): Request {
    val origin = request.tag(CleartextOriginTag::class.java) ?: return request
    val url = request.url
    val crossOrigin = isCrossOriginHop(origin.scheme, origin.host, origin.port, url.scheme, url.host, url.port)
    if (!crossOrigin) return request
    val names = request.headers.names().filter { isCredentialHeaderName(it) }
    if (names.isEmpty()) return request
    val builder = request.newBuilder()
    names.forEach { builder.removeHeader(it) }
    return builder.build()
}

/**
 * Install the cleartext gate on this client. The application interceptor
 * decides before any connection is opened; the network interceptor
 * re-checks every redirect hop, so a redirect to a different http target
 * (scheme, host, or port; including an https-to-http downgrade) needs its
 * own approval. A hop to the same target already approved for this call
 * passes without asking again, which is what "allow once" means for one request. An
 * https-to-http downgrade hop is refused unless the user opted in (see
 * [requireNoHttpsDowngrade]) and credential headers never follow a
 * redirect to another host or port (see
 * [stripCredentialHeadersOnRedirect]); the approval policy for a
 * directly configured http endpoint (private hosts direct, public http
 * by approval) is unchanged.
 */
fun OkHttpClient.Builder.addCleartextGate(): OkHttpClient.Builder =
    addInterceptor(CleartextApplicationInterceptor())
        .addNetworkInterceptor(CleartextNetworkInterceptor())

internal class CleartextApplicationInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val url = original.url
        // Tag the first hop's origin so redirect hops can tell a downgrade
        // or origin change from the original target. A derived client that
        // carries the gate twice keeps the first tag.
        val request = if (original.tag(CleartextOriginTag::class.java) == null) {
            original.newBuilder()
                .tag(
                    CleartextOriginTag::class.java,
                    CleartextOriginTag(url.scheme, CleartextGate.normalizeHost(url.host), url.port),
                )
                .build()
        } else {
            original
        }
        if (url.scheme != "http" || CleartextGate.isDirectCleartextHost(url.host)) {
            return chain.proceed(request)
        }
        // A client derived from an already gated client carries the gate
        // twice; the tag keeps that from asking twice for one call.
        if (request.tag(CleartextApprovedTag::class.java)?.target == cleartextApprovedTarget(url)) {
            return chain.proceed(request)
        }
        CleartextGate.requireAllowed(url.scheme, url.host, url.port)
        val tagged = request.newBuilder()
            .tag(CleartextApprovedTag::class.java, CleartextApprovedTag(cleartextApprovedTarget(url)))
            .build()
        return chain.proceed(tagged)
    }
}

internal class CleartextNetworkInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        // Downgrade refusal and credential-header stripping run before
        // the approval check so a hop to a direct (private) or
        // previously approved target still cannot carry credentials in
        // plain text or to a different origin.
        requireNoHttpsDowngrade(chain.request())
        var request: Request = stripCredentialHeadersOnRedirect(chain.request())
        val url = request.url
        if (url.scheme == "http" && !CleartextGate.isDirectCleartextHost(url.host) &&
            request.tag(CleartextApprovedTag::class.java)?.target != cleartextApprovedTarget(url)
        ) {
            CleartextGate.requireAllowed(url.scheme, url.host, url.port)
            request = request.newBuilder()
                .tag(CleartextApprovedTag::class.java, CleartextApprovedTag(cleartextApprovedTarget(url)))
                .build()
        }
        // Record this hop's scheme so the next hop is compared against
        // it (adjacent-hop downgrade check). The follow-up request is
        // built from this request, so the tag carries across hops.
        val tagged = request.newBuilder()
            .tag(CleartextPreviousHopTag::class.java, CleartextPreviousHopTag(url.scheme))
            .build()
        return chain.proceed(tagged)
    }
}
