package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString

/**
 * Credential health check: metadata-only trial (placeholder, expiry, missing
 * posture fields, endpoint reachability is reported from meta presence).
 * Returns status per credential, never values. Outcome is audit-logged.
 */
fun vaultCredentialHealthTool(repository: CredentialVaultRepository): Tool = Tool(
    name = "vault_credential_health",
    description =
        "Check credential health without exposing values: placeholder, expired or expiring " +
            "(meta expires_at), missing token_url/access_key_id for the bound posture, biometric-lock flag. " +
            "Optional name checks one credential; omit to check all. Returns status lines only.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Optional credential name") })
            },
        )
    },
    execute = { params ->
        val name = params.jsonObjectOrNull?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
        val all = repository.getAll().filter { !CredentialMeta.decode(it.metaJson).containsKey("trashed_at") }
        val targets = if (name == null) all else all.filter { it.name.equals(name, ignoreCase = true) }
        if (targets.isEmpty()) {
            listOf(UIMessagePart.Text("{\"error\":{\"code\":\"not_found\",\"stage\":\"health\",\"hint\":\"no matching credential; list names first\"}}"))
        } else {
            val now = System.currentTimeMillis()
            val lines = targets.map { e ->
                val meta = CredentialMeta.decode(e.metaJson)
                val status = VaultFinalHelpers.healthStatus(e.type, meta, e.valueLength, now)
                val expiry = VaultFinalHelpers.expiryStatus(meta, now)?.let { " $it" } ?: ""
                val lock = if (VaultFinalHelpers.isBiometricLocked(meta)) " biometric_lock" else ""
                repository.logAccess(e.name, "ai-tool", "health_check", if (status == "ok") "ok" else "fail:$status")
                "${e.name}: $status$expiry$lock"
            }
            listOf(UIMessagePart.Text(lines.joinToString("\n")))
        }
    },
)
