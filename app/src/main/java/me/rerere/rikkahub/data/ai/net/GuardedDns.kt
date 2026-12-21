package me.rerere.rikkahub.data.ai.net

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * True when this address must never be a tool-driven HTTP target: loopback, link-local,
 * site-local (RFC1918), any-local, multicast, CGNAT (100.64.0.0/10), or IPv6 unique-local
 * (fc00::/7).
 *
 * 169.254.169.254, the cloud metadata address, falls out of the link-local check.
 */
internal fun InetAddress.isBlockedTarget(blockBenchmarking: Boolean = true): Boolean {
    if (isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress
    ) {
        return true
    }
    // 100.64.0.0/10 is not covered by isSiteLocalAddress.
    if (this is Inet4Address) {
        val b = address
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        if (first == 100 && second in 64..127) return true
        if (blockBenchmarking && first == 198 && second in 18..19) return true
        // 198.18.0.0/15 (benchmarking): blocked for IP literals, allowed when it is a DNS
        // answer. TUN fake-ip modes resolve every public domain into this range, so
        // blocking resolved answers breaks all guarded downloads in that setup, while a
        // literal in the URL (initial or redirect hop) stays refused.
    }
    // fc00::/7 (unique-local) is not covered by isSiteLocalAddress, which only matches
    // the deprecated fec0::/10 for Inet6Address.
    if (this is Inet6Address) {
        val first = address[0].toInt() and 0xFF
        if (first and 0xFE == 0xFC) return true
        // IPv4-mapped form (::ffff:a.b.c.d): refuse outright rather than
        // re-checking the embedded address, matching the media path.
        val mapped = address.copyOfRange(0, 10).all { it == 0.toByte() } &&
            (address[10].toInt() and 0xFF) == 0xFF &&
            (address[11].toInt() and 0xFF) == 0xFF
        if (mapped) return true
    }
    return false
}

/**
 * An OkHttp [Dns] that refuses to resolve a hostname to any private or otherwise
 * non-routable address.
 *
 * Guarding here rather than by inspecting the URL string is deliberate: OkHttp resolves
 * every redirect hop through this same [Dns], so a public URL that 302s to
 * `http://127.0.0.1:8080` is blocked without any extra redirect-tracking logic.
 *
 * The entire answer set is rejected if any address in it is unsafe: accepting the safe
 * subset would let a hostile resolver smuggle a private address alongside a public one.
 */
class GuardedDns(
    private val delegate: Dns = Dns.SYSTEM,
    private val allowPrivate: Boolean = false,
    allowedPrivateHosts: Set<String> = emptySet(),
) : Dns {
    private val normalizedAllowedPrivateHosts = allowedPrivateHosts.map(::normalizeDnsHost).toSet()

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        if (allowPrivate || normalizeDnsHost(hostname) in normalizedAllowedPrivateHosts) return addresses

        val blocked = addresses.firstOrNull { it.isBlockedTarget(blockBenchmarking = false) }
        if (blocked != null) {
            throw UnknownHostException(
                "blocked_private_address: $hostname resolves to ${blocked.hostAddress}",
            )
        }
        return addresses
    }
}

private fun normalizeDnsHost(host: String): String = host.trimEnd('.').lowercase(Locale.ROOT)

internal fun HttpUrl.originKey(): String = "$scheme://$host:$port"


/**
 * Parse [host] as an IPv4 literal in any of the numeric forms a resolver accepts
 * (the `inet_aton` forms): a single number, `a.b`, `a.b.c`, or `a.b.c.d`, where each
 * part may be decimal, `0`-prefixed octal, or `0x`-prefixed hexadecimal. The standard
 * dotted-decimal form is only one of these: `2130706433`, `127.1`, `0x7f000001` and
 * `0177.0.0.1` all denote 127.0.0.1, and a proxy-side resolver interprets them the
 * same way, so the literal check must recognise them too. Returns the parsed address,
 * or null when [host] is not such a literal. No DNS lookup happens here: a hostname
 * is never passed to [InetAddress.getByName].
 */
/**
 * Parse one numeric IPv4 part (`inet_aton` form): `0x`-prefixed hex,
 * `0`-prefixed octal, or plain decimal. Returns null when the part is
 * empty or not a valid number in its form.
 */
internal fun parseIpv4Part(part: String): Long? {
    if (part.isEmpty()) return null
    return when {
        part.startsWith("0x", ignoreCase = true) -> {
            if (part.length == 2) return null
            val digits = part.substring(2)
            // toLongOrNull accepts a sign; a negative part would wrap into a
            // different address instead of being rejected.
            if (!digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            digits.toLongOrNull(16)
        }
        part.length > 1 && part[0] == '0' -> {
            if (!part.all { it in '0'..'7' }) return null
            part.toLongOrNull(8)
        }
        part.all { it.isDigit() } -> part.toLongOrNull(10)
        else -> null
    }
}

internal fun parseNumericIpv4Literal(host: String): InetAddress? {
    if (host.contains(':')) return null
    val parts = host.split('.')
    if (parts.size !in 1..4) return null
    val values = LongArray(parts.size)
    for ((index, part) in parts.withIndex()) {
        values[index] = parseIpv4Part(part) ?: return null
    }
    val combined: Long = when (parts.size) {
        1 -> values[0].takeIf { it <= 0xFFFFFFFFL } ?: return null
        2 -> if (values[0] > 0xFF || values[1] > 0xFFFFFF) return null
            else (values[0] shl 24) or values[1]
        3 -> if (values[0] > 0xFF || values[1] > 0xFF || values[2] > 0xFFFF) return null
            else (values[0] shl 24) or (values[1] shl 16) or values[2]
        else -> {
            if (values.any { it > 0xFF }) return null
            (values[0] shl 24) or (values[1] shl 16) or (values[2] shl 8) or values[3]
        }
    }
    val bytes = byteArrayOf(
        ((combined shr 24) and 0xFF).toByte(),
        ((combined shr 16) and 0xFF).toByte(),
        ((combined shr 8) and 0xFF).toByte(),
        (combined and 0xFF).toByte(),
    )
    return InetAddress.getByAddress(bytes)
}

private val NUMERIC_IPV4_ATTEMPT_RE =
    Regex("""^(0[xX][0-9a-fA-F]+|[0-9]+)(\.(0[xX][0-9a-fA-F]+|[0-9]+)){0,3}$""")

/**
 * True when [host] is an IP literal that [isBlockedTarget] refuses (benchmarking-range
 * literals included; only DNS answers in that range are allowed). OkHttp routes a
 * literal-IP host straight to the socket without consulting the custom [Dns] (its route
 * selector short-circuits `canParseAsIpAddress`), so [GuardedDns] never sees it; a caller
 * uses this to reject such a host before dialing.
 *
 * A host counts as a literal when it parses as an IPv4 literal in any numeric form
 * (see [parseNumericIpv4Literal]) or contains ':' (an OkHttp `HttpUrl.host` for IPv6 is
 * bracket-free, and a real hostname never contains ':'). Only literals are inspected,
 * so no DNS query happens here; a hostname returns false. A null or blank host also
 * returns false: it is not a literal, and such a host only arises from an unparseable
 * URL that never dials. A numeric-looking host that does not parse as a valid literal
 * (for example `999.999.999.999`) is refused (fail closed) rather than handed to a
 * resolver that might interpret it differently.
 */
@Suppress("SwallowedException") // fail-closed：解析失败的字面量直接按“被禁”处理，返回值本身就是处理结果；UnknownHostException 已是具体类型，无法再收窄。
internal fun hostIsBlockedLiteral(host: String): Boolean {
    if (host.contains(':')) {
        return try {
            // No DNS lookup happens for an IP literal; getByName just parses it.
            InetAddress.getByName(host).isBlockedTarget()
        } catch (e: UnknownHostException) {
            true
        }
    }
    parseNumericIpv4Literal(host)?.let { return it.isBlockedTarget() }
    return NUMERIC_IPV4_ATTEMPT_RE.matches(host)
}


/**
 * Wrap [this] client so tool-driven requests cannot reach a private target by either name or
 * literal. The [GuardedDns] wrapper covers hostname resolution on every hop; the network
 * interceptor covers literal-IP hosts, which OkHttp routes without consulting [Dns]. A
 * caller-side [hostIsBlockedLiteral] pre-check on the initial URL makes that case
 * deterministic, while this interceptor still guards literal-IP redirect hops.
 *
 * Also sets a 30 s [OkHttpClient.Builder.callTimeout] bounding the entire call, including
 * trickling reads: a coroutine `withTimeoutOrNull` around a blocking `execute()` has no
 * suspension point to interrupt, so it cannot enforce a caller-side timeout on its own.
 * Pass [callTimeoutSeconds] = 0 for large downloads that legitimately run longer; the
 * private-target guard itself is unaffected.
 */
internal fun OkHttpClient.withEgressGuard(
    allowPrivate: Boolean = false,
    callTimeoutSeconds: Long = 30,
    allowedPrivateHosts: Set<String> = emptySet(),
    allowedPrivateOrigins: Set<HttpUrl> = emptySet(),
): OkHttpClient {
    val normalizedAllowedPrivateHosts = allowedPrivateHosts.map(::normalizeDnsHost).toSet()
    val normalizedAllowedPrivateOrigins = allowedPrivateOrigins.map(HttpUrl::originKey).toSet()
    return newBuilder()
        .dns(GuardedDns(this.dns, allowPrivate, allowedPrivateHosts))
        .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            val host = url.host
            val blockedLiteral = normalizeDnsHost(host) !in normalizedAllowedPrivateHosts &&
                hostIsBlockedLiteral(host)
            val privateAddressOutsideAllowedOrigin = normalizedAllowedPrivateOrigins.isNotEmpty() &&
                url.originKey() !in normalizedAllowedPrivateOrigins &&
                chain.connection()?.route()?.socketAddress?.address?.isBlockedTarget(blockBenchmarking = false) == true
            if (!allowPrivate && (blockedLiteral || privateAddressOutsideAllowedOrigin)) {
                throw UnknownHostException("blocked_private_address: $host")
            }
            chain.proceed(chain.request())
        }
        .build()
}

/** Build one media-download hop with automatic redirects disabled and an exact-origin LAN exception. */
internal fun OkHttpClient.withMediaResultEgressGuard(
    baseUrl: HttpUrl?,
    targetUrl: HttpUrl,
    callTimeoutSeconds: Long = 0,
): OkHttpClient {
    // The private-origin exception only covers an endpoint the user
    // explicitly configured as private: a private IP literal, or a LAN name
    // (localhost / .local / .internal / .home). A public hostname that merely
    // matches the provider origin gets no exception, so a rebound DNS answer
    // for it is still rejected by GuardedDns at connect time.
    val allowedPrivateOrigin = baseUrl?.takeIf {
        it.originKey() == targetUrl.originKey() && isExplicitPrivateHost(it.host)
    }
    if (allowedPrivateOrigin == null && hostIsBlockedLiteral(targetUrl.host)) {
        throw UnknownHostException("blocked_private_address: ${targetUrl.host}")
    }
    return withEgressGuard(
        callTimeoutSeconds = callTimeoutSeconds,
        allowedPrivateHosts = allowedPrivateOrigin?.let { setOf(it.host) }.orEmpty(),
        allowedPrivateOrigins = allowedPrivateOrigin?.let { setOf(it) }.orEmpty(),
    ).newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
}

/** True for a host the user explicitly pointed at a private endpoint. */
internal fun isExplicitPrivateHost(host: String): Boolean {
    val normalized = normalizeDnsHost(host)
    if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
    if (normalized.endsWith(".local") || normalized.endsWith(".internal") ||
        normalized.endsWith(".home")
    ) {
        return true
    }
    return hostIsBlockedLiteral(normalized)
}
