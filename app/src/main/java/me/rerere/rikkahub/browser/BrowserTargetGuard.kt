package me.rerere.rikkahub.browser

import java.net.IDN
import java.net.InetAddress
import java.util.Locale
import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.isBlockedTarget
import me.rerere.rikkahub.data.ai.net.parseNumericIpv4Literal

/** Outcome of checking a model-driven browser navigation target. */
internal enum class BrowserTargetVerdict {
    ALLOWED,
    INVALID_URL,
    SCHEME_NOT_ALLOWED,
    PRIVATE_TARGET,
}

/**
 * Validate a URL the model asked the browser to open.
 *
 * Only absolute http(s) URLs with a host pass, plus the exact blank page.
 * Private, loopback, link-local and other non-routable IP literals, and
 * local names (localhost and the .local / .internal / .home suffixes), are
 * refused unless the user enabled private browser targets in network
 * settings. A public-looking hostname is not resolved here; the request
 * intercept layer checks its resolution result before the request is
 * handed back to the WebView (see [BrowserDnsVerdictCache]).
 */
internal fun browserTargetVerdict(url: String, allowPrivateTargets: Boolean): BrowserTargetVerdict {
    val trimmed = url.trim()
    if (trimmed.equals("about:blank", ignoreCase = true)) return BrowserTargetVerdict.ALLOWED
    val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
    if (scheme.isEmpty() || '.' in scheme || '/' in scheme) {
        return BrowserTargetVerdict.INVALID_URL
    }
    if (scheme != "http" && scheme != "https") return BrowserTargetVerdict.SCHEME_NOT_ALLOWED
    if (!trimmed.substring(scheme.length).startsWith("://")) {
        return BrowserTargetVerdict.INVALID_URL
    }
    val host = extractUrlHost(trimmed) ?: return BrowserTargetVerdict.INVALID_URL
    if (!allowPrivateTargets && isPrivateBrowserHost(host)) {
        return BrowserTargetVerdict.PRIVATE_TARGET
    }
    return BrowserTargetVerdict.ALLOWED
}

/**
 * True when [url] is an http(s) URL whose host is a private literal or a
 * local name. Used for redirect hops and sub-resource requests issued while
 * a model-driven browser task is active; manual address-bar navigation does
 * not go through this check.
 */
internal fun isPrivateBrowserTargetUrl(url: String): Boolean {
    val trimmed = url.trim()
    val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return false
    val host = extractUrlHost(trimmed) ?: return false
    return isPrivateBrowserHost(host)
}

/** True for localhost, local-name suffixes, and blocked IP literals in any numeric form. */
internal fun isPrivateBrowserHost(host: String): Boolean {
    val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
    if (normalized.isEmpty()) return true
    if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
    if (normalized.endsWith(".local") || normalized.endsWith(".internal") ||
        normalized.endsWith(".home")
    ) {
        return true
    }
    return hostIsBlockedLiteral(normalized)
}

/**
 * Extract the host from an absolute URL without resolving anything. Handles
 * userinfo, ports, bracketed IPv6 literals, and numeric IPv4 forms that
 * java.net.URI refuses to report as a host. Returns null when the authority
 * is missing or malformed.
 */
internal fun extractUrlHost(url: String): String? {
    val authorityStart = url.indexOf("://")
    if (authorityStart < 0) return null
    val rest = url.substring(authorityStart + 3)
    val authority = rest.takeWhile { it != '/' && it != '?' && it != '#' }
    if (authority.isEmpty()) return null
    val hostPort = authority.substringAfterLast('@')
    if (hostPort.isEmpty()) return null
    if (hostPort.startsWith("[")) {
        val close = hostPort.indexOf(']')
        if (close <= 1) return null
        val after = hostPort.substring(close + 1)
        if (after.isNotEmpty() && !after.startsWith(":")) return null
        return hostPort.substring(1, close)
    }
    val host = hostPort.substringBefore(':')
    if (host.isEmpty() || host.any { it.isWhitespace() }) return null
    // Percent-encoded hosts are decoded by some resolvers; decode plain
    // ASCII escapes so an encoded literal cannot slip past the check.
    return percentDecodeAscii(host)
}

private fun percentDecodeAscii(value: String): String {
    if (!value.contains('%')) return value
    val out = StringBuilder(value.length)
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '%' && index + 2 < value.length) {
            val decoded = value.substring(index + 1, index + 3).toIntOrNull(16)
            if (decoded != null && decoded in 0x20..0x7E) {
                out.append(decoded.toChar())
                index += 3
                continue
            }
        }
        out.append(ch)
        index++
    }
    return out.toString()
}

/**
 * Resolution-result check for model-driven browser requests.
 *
 * The literal check above cannot see a public-looking hostname whose DNS
 * answer is a private, loopback or link-local address, so the intercept
 * layer resolves the host first and refuses the request when any answer
 * is a blocked target. The whole answer set is judged, matching the
 * guarded HTTP client: accepting the public subset would let a hostile
 * answer smuggle a private address alongside a public one. Benchmarking
 * range answers (198.18.0.0/15) stay allowed, as TUN fake-ip setups
 * resolve every public name into that range.
 *
 * Boundary: the WebView exposes no DNS pinning, so the checked answer
 * cannot be bound to the socket the WebView later opens. What this does
 * close is a name that resolves to a private address at check time,
 * which is the static form of the problem; an answer that flips between
 * the check and the connect (short-TTL rebinding) remains possible and
 * is narrowed, not eliminated, by the short allowed-verdict cache.
 * A resolution failure is not treated as private: the request is handed
 * back and the WebView surfaces its own network error instead of a
 * misleading private-target page.
 *
 * Callers must invoke this off the UI thread; resolution blocks.
 */
internal class BrowserDnsVerdictCache(
    private val resolver: (String) -> List<InetAddress> = { host ->
        InetAddress.getAllByName(host).toList()
    },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val allowedTtlMs: Long = 30_000L,
    private val blockedTtlMs: Long = 60_000L,
    private val failureTtlMs: Long = 5_000L,
    private val maxEntries: Int = 256,
) {
    private data class Entry(val blocked: Boolean, val expiresAtMs: Long)

    private val entries = LinkedHashMap<String, Entry>()

    /**
     * True when [host] resolves to any blocked address. IP literals and
     * local names are judged by [isPrivateBrowserHost] and never resolved
     * here, so they return false from this layer.
     */
    fun resolvesToPrivate(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (normalized.isEmpty() || isPrivateBrowserHost(normalized)) return false
        if (normalized.contains(':') || parseNumericIpv4Literal(normalized) != null) return false
        val now = clockMs()
        synchronized(entries) {
            entries[normalized]?.let { entry ->
                if (now < entry.expiresAtMs) return entry.blocked
                entries.remove(normalized)
            }
        }
        val lookupName = runCatching { IDN.toASCII(normalized) }.getOrDefault(normalized)
        val answers = runCatching { resolver(lookupName) }.getOrNull()
        val blocked = answers?.any { it.isBlockedTarget(blockBenchmarking = false) } == true
        val ttl = when {
            answers == null -> failureTtlMs
            blocked -> blockedTtlMs
            else -> allowedTtlMs
        }
        synchronized(entries) {
            entries[normalized] = Entry(blocked, clockMs() + ttl)
            while (entries.size > maxEntries) {
                entries.remove(entries.keys.first())
            }
        }
        return blocked
    }
}

/** Process-wide verdict cache shared by the foreground and headless clients. */
internal val browserDnsVerdictCache = BrowserDnsVerdictCache()

/**
 * True when [url] is an http(s) URL whose host resolves to a blocked
 * address. Blocking; call off the UI thread.
 */
internal fun browserUrlResolvesToPrivate(
    url: String,
    cache: BrowserDnsVerdictCache = browserDnsVerdictCache,
): Boolean {
    val trimmed = url.trim()
    val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return false
    val host = extractUrlHost(trimmed) ?: return false
    return cache.resolvesToPrivate(host)
}
