package me.rerere.rikkahub.data.vault

import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultFinalTest {
    @Test fun outcomeEncodeParse() {
        assertEquals("http_exec#ok", VaultFinalHelpers.encodeAction("http_exec", "ok"))
        assertEquals("fail:expired", VaultFinalHelpers.parseOutcome("health_check#fail:expired"))
        assertNull(VaultFinalHelpers.parseOutcome("http_exec"))
    }

    @Test fun statsAggregate() {
        val rows = listOf(
            VaultAuditLogEntity(credentialName = "A", caller = "ai-tool", action = "http_exec#ok", tsMs = 100, count = 2),
            VaultAuditLogEntity(credentialName = "A", caller = "ai-tool", action = "http_exec#fail:401", tsMs = 200, count = 1),
        )
        val s = VaultFinalHelpers.statsByName(rows).getValue("A")
        assertEquals(3, s.count); assertEquals(200L, s.lastUsedMs); assertEquals("fail:401", s.lastOutcome)
    }

    @Test fun expiryAndHealth() {
        val now = 1_700_000_000_000L
        assertEquals("expired", VaultFinalHelpers.expiryStatus(mapOf("expires_at" to "1000"), now))
        assertTrue(VaultFinalHelpers.expiryStatus(mapOf("expires_at" to (now + 5 * 86_400_000L).toString()), now)!!.startsWith("expires_in_"))
        assertEquals("placeholder", VaultFinalHelpers.healthStatus("api-key", emptyMap(), 0, now))
        assertEquals("missing_token_url", VaultFinalHelpers.healthStatus("oauth2-client-credentials", emptyMap(), 10, now))
        assertEquals("ok", VaultFinalHelpers.healthStatus("api-key", emptyMap(), 10, now))
        assertTrue(VaultFinalHelpers.isBiometricLocked(mapOf("biometric_lock" to "true")))
    }
}
