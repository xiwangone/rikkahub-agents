package me.rerere.rikkahub.skills

import me.rerere.rikkahub.data.ai.net.isExplicitPrivateHost
import java.net.URI
import java.util.Locale

/**
 * Return a configured URL's host only when it is an explicitly private/LAN endpoint.
 * Public DNS names are deliberately not exempted: their DNS answer may be rebound to
 * a private address after the URL was configured.
 */
internal fun explicitPrivateSkillSourceHost(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase(Locale.ROOT) !in setOf("http", "https")) return null
    val host = uri.host?.let(::normalizeSkillHost)?.takeIf { it.isNotBlank() } ?: return null
    return host.takeIf(::isExplicitPrivateHost)
}

/**
 * A catalog entry earns a private-host exception only when it came from a currently
 * configured source and its URL targets that source's explicitly private/LAN host.
 */
internal fun isPrivateSkillCatalogEntryAllowed(
    sourceId: String?,
    entryUrl: String?,
    configuredSources: List<SkillStoreSource>,
): Boolean {
    if (sourceId.isNullOrBlank() || entryUrl.isNullOrBlank()) return false
    val source = configuredSources.firstOrNull { it.id == sourceId } ?: return false
    val configuredHost = explicitPrivateSkillSourceHost(source.url) ?: return false
    val entryHost = explicitPrivateSkillSourceHost(entryUrl) ?: return false
    return configuredHost == entryHost
}

private fun normalizeSkillHost(host: String): String =
    host.removePrefix("[")
        .removeSuffix("]")
        .trimEnd('.')
        .lowercase(Locale.ROOT)
