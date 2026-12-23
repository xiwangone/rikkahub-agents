package me.rerere.rikkahub.browser

import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import java.util.Locale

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
 * settings. A public-looking hostname is not resolved here: the WebView
 * resolves it internally, so a name that later resolves to a private
 * address cannot be constrained at this layer.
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
