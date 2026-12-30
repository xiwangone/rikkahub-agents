package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.repository.buildFallbackNameListJson
import me.rerere.workspace.ssh.MAX_FALLBACK_ADDRESSES
import me.rerere.workspace.ssh.encodeFallbackAddresses
import me.rerere.workspace.ssh.parseFallbackAddressText

private fun requireNonBlank(value: String?, field: String): String =
    value?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("$field is required and must not be blank")

/**
 * Build a [SshHostEntity] from save_ssh_host parameters.
 *
 * Partial edit: when [existing] is non-null, omitted fields keep their stored
 * values (host/user/port, credentials, fallback hosts/addresses, jump host,
 * platform, ssh options, title), so the assistant can edit one aspect — e.g.
 * add fallback addresses or point vault_credential at a vault entry — without
 * re-sending (or wiping) the rest. A field present with a blank value clears
 * it where clearing is meaningful (credentials, jump host, title, options);
 * host/user blank is still rejected. fallback_addresses present (even empty)
 * replaces the stored list; an unparseable entry is rejected, never dropped
 * silently.
 *
 * Security boundary: `proxy_command` is deliberately NOT read here; only the
 * user may set it, from the settings UI.
 */
internal fun sshHostEntityFromSaveInput(
    p: JsonObject,
    nowMs: Long,
    existing: SshHostEntity? = null,
): SshHostEntity {
    val name = requireNonBlank(p.optString("name"), "name")
    val host = if ("host" in p) requireNonBlank(p.optString("host"), "host")
        else requireNonBlank(existing?.host, "host")
    val user = if ("user" in p) requireNonBlank(p.optString("user"), "user")
        else requireNonBlank(existing?.user, "user")
    val port = p.optInt("port") ?: existing?.port ?: 22
    if (port !in 1..65535) {
        throw IllegalArgumentException("port must be in 1..65535, got $port")
    }
    val auth = resolveSaveAuth(p, existing)
    val fallbackHosts = p["fallback_hosts"]?.jsonArrayOrNull
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val fallbackAddressesJson = parseSaveFallbackAddresses(p, existing)
    return SshHostEntity(
        name = name, host = host, port = port, user = user,
        password = auth.password,
        privateKey = auth.privateKey,
        passphrase = auth.passphrase,
        vaultCredentialRef = auth.vaultCredentialRef,
        certificate = auth.certificate,
        vaultCertificateRef = auth.vaultCertificateRef,
        fallbackHostsJson = when {
            "fallback_hosts" in p -> fallbackHosts?.takeIf { it.isNotEmpty() }
                ?.let { buildFallbackNameListJson(it) }
            else -> existing?.fallbackHostsJson
        },
        fallbackAddressesJson = fallbackAddressesJson,
        jumpHost = if ("jump_host" in p) p.optString("jump_host")?.takeIf { it.isNotBlank() }
            else existing?.jumpHost,
        platform = p.optString("platform")?.let { SshPlatform.fromPreference(it).name }
            ?: existing?.platform ?: "AUTO",
        sshOptions = if ("ssh_options" in p) p.optString("ssh_options")?.takeIf { it.isNotBlank() }
            else existing?.sshOptions,
        title = if ("title" in p) p.optString("title")?.takeIf { it.isNotBlank() }
            else existing?.title,
        createdAtMs = existing?.createdAtMs ?: nowMs,
    )
}

private data class SaveAuth(
    val password: String?,
    val privateKey: String?,
    val passphrase: String?,
    val vaultCredentialRef: String?,
    val certificate: String?,
    val vaultCertificateRef: String?,
)

/** 凭证三件套解析：未触碰沿用存量；给了 vault 引用清明文；给了明文清引用。 */
private fun resolveSaveAuth(p: JsonObject, existing: SshHostEntity?): SaveAuth {
    val credentialTouched = listOf("password", "private_key", "vault_credential").any { it in p }
    val vaultCredential = p.optString("vault_credential")?.takeIf { it.isNotBlank() }
    val certificateTouched = listOf("certificate", "vault_certificate").any { it in p }
    val vaultCertificate = p.optString("vault_certificate")?.takeIf { it.isNotBlank() }
    return SaveAuth(
        password = when {
            !credentialTouched -> existing?.password
            vaultCredential != null -> null
            else -> p.optString("password")?.takeIf { it.isNotBlank() }
        },
        privateKey = when {
            !credentialTouched -> existing?.privateKey
            vaultCredential != null -> null
            else -> p.optString("private_key")?.takeIf { it.isNotBlank() }
        },
        passphrase = when {
            "passphrase" in p -> p.optString("passphrase")?.takeIf { it.isNotBlank() }
            credentialTouched -> null
            else -> existing?.passphrase
        },
        vaultCredentialRef = if (credentialTouched) vaultCredential else existing?.vaultCredentialRef,
        certificate = when {
            !certificateTouched -> existing?.certificate
            vaultCertificate != null -> null
            else -> p.optString("certificate")?.takeIf { it.isNotBlank() }
        },
        vaultCertificateRef = if (certificateTouched) vaultCertificate else existing?.vaultCertificateRef,
    )
}

/** fallback_addresses 解析：省略沿用存量；给出则整表替换，非法条目显式拒绝。 */
private fun parseSaveFallbackAddresses(p: JsonObject, existing: SshHostEntity?): String? {
    if ("fallback_addresses" !in p) return existing?.fallbackAddressesJson
    val raw = p["fallback_addresses"]?.jsonArrayOrNull
        ?: throw IllegalArgumentException("fallback_addresses must be an array of address strings")
    val texts = raw.map {
        (it as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalArgumentException("fallback_addresses entries must be strings")
    }
    if (texts.size > MAX_FALLBACK_ADDRESSES) {
        throw IllegalArgumentException(
            "fallback_addresses allows at most $MAX_FALLBACK_ADDRESSES entries, got ${texts.size}",
        )
    }
    val parsed = texts.map { text ->
        parseFallbackAddressText(text)
            ?: throw IllegalArgumentException("invalid fallback address: $text")
    }
    return encodeFallbackAddresses(parsed)
}
