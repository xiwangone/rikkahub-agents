package me.rerere.rikkahub.data.vault

import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * vault_totp_code: generate the current TOTP code for a totp credential.
 * The seed never leaves the vault; only the short-lived numeric code is
 * returned. Metadata algorithm/digits/period are honoured when present.
 */
fun vaultTotpCodeTool(
    context: Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_totp_code",
    description =
        "Generate the current one-time code for a totp credential stored in the vault. " +
            "Only the numeric code is returned; the seed never leaves the vault. " +
            "Use when a login flow asks for a two-factor code. Approval required.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("credential_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Vault totp credential name (see vault_credential_names)")
                })
            },
            required = listOf("credential_name"),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input ->
        val name = input.jsonObjectOrNull?.optString("credential_name")
        if (name.isNullOrBlank() || VaultSessionManager(context).hasActiveAuthorization(name)) {
            ToolApprovalPreparation.Prepared(input)
        } else {
            ToolApprovalPreparation.Failed(
                listOf(
                    UIMessagePart.Text(
                        vaultErrorEnvelope(
                            code = "vault_not_authorized",
                            stage = "approval_precheck",
                            hint = "Complete Vault authorization first (30 minutes or always valid), then call this tool again",
                        ),
                    ),
                ),
            )
        }
    },
    execute = { params ->
        val name = params.jsonObjectOrNull?.optString("credential_name")?.trim().orEmpty()
        if (name.isEmpty()) {
            return@Tool listOf(
                UIMessagePart.Text(vaultErrorEnvelope("invalid_argument", "validate_params", "credential_name is required")),
            )
        }
        val sessionManager = VaultSessionManager(context)
        if (!sessionManager.hasActiveAuthorization(name)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    vaultErrorEnvelope(
                        "vault_not_authorized",
                        "resolve_credential",
                        "Complete Vault authorization first (30 minutes or always valid), then call this tool",
                    ),
                ),
            )
        }
        val resolved = CredentialResolver(
            repository,
            isAuthorized = { sessionManager.hasActiveAuthorization(it) },
            biometricGate = vaultBiometricGate(context),
        )
            .resolve(
                name,
                CredentialPurpose.LOCAL_USE,
                caller = "ai-tool",
            )
        val granted = resolved as? CredentialResolution.Granted
            ?: return@Tool listOf(
                UIMessagePart.Text(vaultErrorEnvelope("credential_unavailable", "resolve_credential", resolved.message)),
            )
        if (CredentialBinding.effectiveType(granted.entry, granted.value) != CredentialType.TOTP) {
            return@Tool listOf(
                UIMessagePart.Text(
                    vaultErrorEnvelope(
                        "credential_type_mismatch",
                        "resolve_credential",
                        "Credential $name is not a totp credential; pick a totp entry or fix its type in the credential editor",
                    ),
                ),
            )
        }
        val meta = CredentialMeta.decode(granted.entry.metaJson)
        val code = totpCode(
            seed = granted.value,
            algorithm = meta["algorithm"].orEmpty(),
            digits = meta["digits"]?.toIntOrNull() ?: 6,
            periodSeconds = meta["period"]?.toLongOrNull() ?: 30L,
            nowMs = System.currentTimeMillis(),
        ) ?: return@Tool listOf(
            UIMessagePart.Text(
                vaultErrorEnvelope(
                    "invalid_totp_seed",
                    "generate_code",
                    "Stored TOTP seed is not valid Base32 (or algorithm/digits/period metadata is unsupported); fix it in the credential editor",
                ),
            ),
        )
        listOf(UIMessagePart.Text("code=$code"))
    },
)

/** RFC 6238 TOTP over an RFC 4226 HOTP core; null on malformed seed/params. */
internal fun totpCode(
    seed: String,
    algorithm: String,
    digits: Int,
    periodSeconds: Long,
    nowMs: Long,
): String? {
    if (periodSeconds <= 0) return null
    val prepared = prepareTotp(seed, algorithm, digits) ?: return null
    val counter = (nowMs / 1000) / periodSeconds
    return hotpCode(prepared.key, prepared.macAlgorithm, counter, digits)
}

/**
 * ±1 周期窗口计数器（counter-1 / counter / counter+1），供时钟小幅漂移时的容差校验；
 * 计数器不为负。生成侧仍返回当前周期代码，窗口只用于校验侧逐槽比对。
 */
internal fun totpWindowCounters(nowMs: Long, periodSeconds: Long): List<Long> {
    if (periodSeconds <= 0) return emptyList()
    val counter = (nowMs / 1000) / periodSeconds
    return listOf(counter - 1, counter, counter + 1).filter { it >= 0 }
}

private class TotpPrepared(val key: ByteArray, val macAlgorithm: String)

private fun prepareTotp(seed: String, algorithm: String, digits: Int): TotpPrepared? {
    if (digits !in 6..8) return null
    val key = decodeBase32(seed) ?: return null
    if (key.isEmpty()) return null
    val macAlgorithm = when (algorithm.trim().uppercase().replace("-", "")) {
        "", "SHA1" -> "HmacSHA1"
        "SHA256" -> "HmacSHA256"
        "SHA512" -> "HmacSHA512"
        else -> return null
    }
    return TotpPrepared(key, macAlgorithm)
}

private fun hotpCode(
    key: ByteArray,
    macAlgorithm: String,
    counter: Long,
    digits: Int,
): String {
    val mac = Mac.getInstance(macAlgorithm)
    mac.init(SecretKeySpec(key, macAlgorithm))
    val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array())
    val offset = hash[hash.lastIndex].toInt() and 0x0f
    val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
        ((hash[offset + 1].toInt() and 0xff) shl 16) or
        ((hash[offset + 2].toInt() and 0xff) shl 8) or
        (hash[offset + 3].toInt() and 0xff)
    var modulus = 1
    repeat(digits) { modulus *= 10 }
    return (binary % modulus).toString().padStart(digits, '0')
}

/** RFC 4648 Base32 decode, tolerant of spaces/hyphens/lowercase/missing padding. */
internal fun decodeBase32(raw: String): ByteArray? {
    val cleaned = raw.uppercase().filter { it.isLetterOrDigit() }
    if (cleaned.isEmpty()) return null
    val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    val out = mutableListOf<Byte>()
    var buffer = 0
    var bits = 0
    for (ch in cleaned) {
        val value = alphabet.indexOf(ch)
        if (value < 0) return null
        buffer = (buffer shl 5) or value
        bits += 5
        if (bits >= 8) {
            bits -= 8
            out.add(((buffer shr bits) and 0xff).toByte())
        }
    }
    return out.toByteArray()
}
