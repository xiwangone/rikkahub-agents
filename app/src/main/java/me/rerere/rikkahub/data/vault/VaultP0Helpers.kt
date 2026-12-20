package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Credential tool ergonomics helpers: metadata defaults, usage hints and the
 * unified error envelope. Pure functions so the posture rules are unit-testable
 * without Android or a database. Old metadata shapes must never crash these:
 * unknown keys are ignored and missing keys fall back to legacy defaults.
 */

/** Unified error envelope: {"error":{"code":...,"stage":...,"hint":...}}. */
internal fun vaultErrorEnvelope(code: String, stage: String, hint: String): String =
    buildJsonObject {
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("stage", stage)
                put("hint", hint)
            },
        )
    }.toString()

/** Effective HTTP injection defaults after applying credential metadata. */
internal data class VaultHttpDefaults(
    val url: String,
    val scheme: String,
    val headerName: String,
)

/**
 * Resolve url/scheme/header for vault_http_exec.
 *
 * Explicit parameters win. Otherwise metadata supplies the posture:
 * header -> header name, prefix -> scheme ("Bearer " -> Bearer, blank prefix
 * with a custom header -> raw), endpoint+path -> base URL, and a relative
 * url parameter is joined onto endpoint. With no metadata at all the legacy
 * Authorization/Bearer defaults apply, so old credentials behave as before.
 */
internal fun resolveVaultHttpDefaults(
    meta: Map<String, String>,
    urlParam: String?,
    schemeParam: String?,
    headerParam: String?,
): VaultHttpDefaults {
    val endpoint = meta["endpoint"]?.trim()?.trimEnd('/').orEmpty()
    val path = meta["path"]?.trim().orEmpty()
    val rawUrl = urlParam?.trim().orEmpty()
    val url = when {
        rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
        rawUrl.isNotBlank() && endpoint.isNotBlank() ->
            endpoint + "/" + rawUrl.trimStart('/')
        endpoint.isNotBlank() && path.isNotBlank() ->
            endpoint + "/" + path.trimStart('/')
        endpoint.isNotBlank() -> endpoint
        else -> rawUrl
    }
    val metaHeader = meta["header"]?.trim()?.takeIf { it.isNotBlank() }
    val headerName = headerParam?.trim()?.takeIf { it.isNotBlank() } ?: metaHeader ?: "Authorization"
    val prefix = meta["prefix"]?.trim()
    val scheme = schemeParam?.trim()?.takeIf { it.isNotBlank() }
        ?: prefix?.takeIf { it.isNotBlank() }
        ?: if (metaHeader != null && metaHeader != "Authorization") "raw" else "Bearer"
    return VaultHttpDefaults(url = url, scheme = scheme, headerName = headerName)
}

/** One-line usage posture for vault_credential_names output. */
internal fun vaultUsageHint(type: String, meta: Map<String, String>): String =
    vaultUsageHintBase(type, meta) + extraFieldsHint(meta) + vaultPostureSummary(meta)

/** Extra named fields for any type: names in order, expired names flagged. */
private fun extraFieldsHint(meta: Map<String, String>): String {
    val names = meta["field_names"]?.takeIf { it.isNotBlank() } ?: return ""
    return buildString {
        append(" fields=").append(names)
        val now = System.currentTimeMillis()
        val expired = meta["field_expiries"].orEmpty().split(',')
            .mapNotNull { part ->
                val name = part.substringBefore('=').trim()
                val expiry = parseExpiryMs(part.substringAfter('=', ""))
                if (name.isNotEmpty() && expiry != null && now >= expiry) name else null
            }
        if (expired.isNotEmpty()) {
            append(" fields_expired=").append(expired.joinToString(","))
        }
        val leadDays = meta["expiry_remind_days"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
        if (leadDays > 0) {
            val soon = meta["field_expiries"].orEmpty().split(',')
                .mapNotNull { part ->
                    val name = part.substringBefore('=').trim()
                    val expiry = parseExpiryMs(part.substringAfter('=', ""))
                    val dueSoon = expiry != null && now < expiry &&
                        now >= expiry - leadDays * 86_400_000L
                    if (name.isNotEmpty() && dueSoon) name else null
                }
            if (soon.isNotEmpty()) append(" fields_expiring_soon=").append(soon.joinToString(","))
        }
        meta["field_biometric"]?.takeIf { it.isNotBlank() }?.let {
            append(" fields_biometric=").append(it)
        }
    }
}

private fun vaultUsageHintBase(rawType: String, meta: Map<String, String>): String =
    typedUsageHint(CredentialType.normalize(rawType), meta) ?: when (CredentialType.normalize(rawType)) {
        CredentialType.SSH_KEY -> "use=vault_ssh_exec auth=key"
        CredentialType.API_KEY ->
            if (meta["query_param"].isNullOrBlank()) {
                "use=vault_http_exec mode=header"
            } else {
                "use=vault_http_exec mode=query query_param=" + meta["query_param"]
            }
        CredentialType.OAUTH2_CC -> "use=vault_http_exec mode=oauth2"
        CredentialType.OAUTH2_REFRESH -> "use=vault_http_exec mode=oauth2-refresh"
        CredentialType.CLOUD_AK ->
            if (meta["sign_profile"].isNullOrBlank()) {
                "use=vault_http_exec mode=header"
            } else {
                "use=vault_http_exec mode=aksk-sign profile=" + meta["sign_profile"]
            }
        CredentialType.BASIC_AUTH -> "use=vault_http_exec mode=basic or vault_ssh_exec auth=password"
        CredentialType.FILE -> "use=vault_export_file"
        CredentialType.TOTP -> "use=vault_totp_code"
        else -> "use=unknown-type"
    }

private fun StringBuilder.appendMeta(meta: Map<String, String>, key: String, label: String) {
    meta[key]?.takeIf { it.isNotBlank() }?.let { append(" ").append(label).append("=").append(it) }
}

private fun typedUsageHint(type: String, meta: Map<String, String>): String? = when (type) {
    CredentialType.SSH_CERT -> buildString {
        append("use=vault_ssh_exec auth=key mode=ssh-certificate")
        appendMeta(meta, "ssh_cert_principals", "principals")
        appendMeta(meta, "ssh_cert_not_after", "cert_not_after")
    }
    CredentialType.MULTI -> buildString {
        append("use=vault_http_exec mode=multi-template")
        appendMeta(meta, "field_names", "fields")
        if (!meta["body_template"].isNullOrBlank()) append(" body_template=yes")
        if (!meta["header_template"].isNullOrBlank()) append(" header_template=yes")
    }
    CredentialType.MTLS -> buildString {
        append("use=vault_http_exec mode=mtls")
        appendMeta(meta, "mtls_format", "format")
        appendMeta(meta, "cert_not_after", "cert_not_after")
        appendMeta(meta, "cert_subject", "subject")
    }
    CredentialType.COOKIE -> cookieUsageHint(meta)
    CredentialType.SAML -> buildString {
        append("use=vault_http_exec mode=saml-form")
        appendMeta(meta, "saml_audience", "audience")
        appendMeta(meta, "saml_not_after", "not_after")
    }
    else -> null
}

private fun cookieUsageHint(meta: Map<String, String>): String = buildString {
    append("use=vault_http_exec mode=cookie")
    appendMeta(meta, "cookie_names", "cookies")
    val expiry = parseExpiryMs(meta["expires_at"])
    if (expiry != null) {
        append(if (System.currentTimeMillis() >= expiry) " cookie_expired=yes" else " cookie_expired=no")
    }
    append(" refresh=manual-relogin")
}

/** Infer ssh auth kind from credential type; explicit parameter wins. */
internal fun inferVaultSshAuth(type: String, authParam: String?): String? {
    val explicit = authParam?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
    if (explicit != null) return explicit
    return when (CredentialType.normalize(type)) {
        CredentialType.SSH_KEY, CredentialType.SSH_CERT -> "key"
        CredentialType.BASIC_AUTH -> "password"
        else -> null
    }
}

/** Infer ssh user from metadata username/account or endpoint user@host. */
internal fun inferVaultSshUser(meta: Map<String, String>, userParam: String?): String? {
    val explicit = userParam?.trim()?.takeIf { it.isNotBlank() }
    if (explicit != null) return explicit
    meta["username"]?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
    meta["account"]?.trim()?.takeIf { it.isNotBlank() && !it.contains("@") }?.let { return it }
    val endpoint = meta["endpoint"]?.trim().orEmpty()
    val authority = endpoint.substringAfter("://", endpoint).substringBefore("/")
    if (authority.contains("@")) {
        return authority.substringBefore("@").takeIf { it.isNotBlank() }
    }
    return null
}
