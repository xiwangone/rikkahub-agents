package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultOrganizeTest {
    @Test fun approvalTiers() {
        assertEquals(VaultApprovalTier.USE, vaultApprovalTier("organize_preview", false))
        assertEquals(VaultApprovalTier.MUTATE, vaultApprovalTier("organize_apply", false))
        // Permanent deletion moved to its own tool with per-call approval;
        // the legacy trash action only returns a pointer error, no prompt.
        assertEquals(VaultApprovalTier.USE, vaultApprovalTier("permanent_delete", false))
        assertEquals(VaultApprovalTier.EXTERNAL, vaultApprovalTier("organize_preview", true))
    }

    @Test fun organizeFindings() {
        val now = 1_000_000_000_000L
        val entries = listOf(
            VaultOrganizeEntry("GITHUB_TOKEN", "", "Other", mapOf("value_fp" to "abc"), 10, now),
            VaultOrganizeEntry("GITHUB_TOKEN_2", "api-key", "Git", mapOf("value_fp" to "abc", "endpoint" to "https://api.github.com"), 10, now),
            VaultOrganizeEntry("EMPTY_KEY", "api-key", "AI", emptyMap(), 0, null),
            VaultOrganizeEntry("OLD_KEY", "api-key", "AI", mapOf("endpoint" to "https://x"), 5, now - 200L * 86_400_000),
            VaultOrganizeEntry("TRASHED_KEY", "api-key", "AI", mapOf("trashed_at" to "1"), 5, now),
        )
        val kinds = planVaultOrganize(entries, now).map { it.name to it.kind }.toSet()
        assertTrue("GITHUB_TOKEN" to "duplicate_value" in kinds)
        assertTrue("GITHUB_TOKEN" to "unclassified_type" in kinds)
        assertTrue("GITHUB_TOKEN" to "group_suggestion" in kinds)
        assertTrue("EMPTY_KEY" to "placeholder" in kinds)
        assertTrue("OLD_KEY" to "stale_unused" in kinds)
        assertTrue("TRASHED_KEY" to "in_trash" in kinds)
    }

    @Test fun groupSuggestionUnknown() {
        assertEquals(null, suggestVaultGroup("SOME_RANDOM_THING"))
        assertEquals("ECS", suggestVaultGroup("VOLC_ACCESS_KEY"))
        // Spec: a bare SERVER keyword must not pull notification keys into SSH.
        assertEquals("Notification", suggestVaultGroup("SERVERCHAN_SEND_KEY"))
        assertEquals("SSH", suggestVaultGroup("WEB_SERVER_KEY"))
        // MAIL is not a notification keyword: mailbox credential backups stay ungrouped.
        assertEquals(null, suggestVaultGroup("AGENTLY_MAIL_MASTER_KEY"))
        assertEquals(null, suggestVaultGroup("AGENTLY_MAIL_BOOTSTRAP_ENC"))
    }
}
