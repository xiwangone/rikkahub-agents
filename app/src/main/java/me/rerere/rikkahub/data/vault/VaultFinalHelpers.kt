package me.rerere.rikkahub.data.vault

import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity

/** Usage statistics, expiry and health classification helpers (pure, no value access). */
object VaultFinalHelpers {
    data class UsageStats(val lastUsedMs: Long, val count: Int, val lastOutcome: String?)

    /** Encode outcome into the audit action without a schema change: action#ok / action#fail:code. */
    fun encodeAction(action: String, outcome: String?): String = when {
        outcome.isNullOrBlank() -> action
        outcome == "ok" -> "$action#ok"
        else -> "$action#fail:" + outcome.removePrefix("fail:").take(48)
    }

    fun parseOutcome(action: String): String? = when {
        action.endsWith("#ok") -> "ok"
        "#fail:" in action -> "fail:" + action.substringAfter("#fail:")
        else -> null
    }

    fun statsByName(rows: List<VaultAuditLogEntity>): Map<String, UsageStats> =
        rows.groupBy { it.credentialName }.mapValues { (_, list) ->
            val latest = list.maxByOrNull { it.lastTsMs ?: it.tsMs }
            UsageStats(
                lastUsedMs = list.maxOf { it.lastTsMs ?: it.tsMs },
                count = list.sumOf { it.count },
                lastOutcome = latest?.let { parseOutcome(it.action) },
            )
        }

    /** Expiry status from meta expires_at (epoch ms or ISO date); null when unset/unparseable. */
    fun expiryStatus(meta: Map<String, String>, nowMs: Long): String? {
        val raw = meta["expires_at"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val ms = raw.toLongOrNull() ?: runCatching {
            java.time.LocalDate.parse(raw).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull() ?: return "expiry_unparseable"
        if (nowMs >= ms) return "expired"
        val days = (ms - nowMs) / 86_400_000L
        return when {
            days <= 30 -> "expires_in_${days}d"
            else -> "expires_ok"
        }
    }

    fun expiryFinding(meta: Map<String, String>, nowMs: Long): String? =
        expiryStatus(meta, nowMs)?.takeIf { it != "expires_ok" }

    fun isBiometricLocked(meta: Map<String, String>): Boolean = isVaultEntryBiometricLocked(meta)

    /** Health classification from metadata only; never needs the secret value. */
    fun healthStatus(type: String, meta: Map<String, String>, valueLength: Int, nowMs: Long): String = when {
        valueLength == 0 -> "placeholder"
        expiryStatus(meta, nowMs) == "expired" -> "expired"
        type.startsWith("oauth2") && meta["token_url"].isNullOrBlank() -> "missing_token_url"
        meta["sign_profile"]?.isNotBlank() == true && meta["access_key_id"].isNullOrBlank() -> "missing_access_key_id"
        else -> "ok"
    }
}
