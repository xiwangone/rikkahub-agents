package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Merge recycle-bin guard and batch-export failure reporting. */
class VaultSyncToolsGuardTest {

    private fun meta(vararg pairs: Pair<String, String>): String =
        CredentialMeta.encode(mapOf(*pairs))

    @Test
    fun `merge into recycle bin target is blocked`() {
        val reason = mergeBlockReason(
            sourceName = "EXAMPLE_A",
            sourceMetaJson = meta(),
            targetName = "EXAMPLE_B",
            targetMetaJson = meta("trashed_at" to "1000"),
        )
        assertTrue(reason!!.contains("EXAMPLE_B"))
        assertTrue(reason.contains("recycle bin"))
    }

    @Test
    fun `merge from recycle bin source is blocked`() {
        val reason = mergeBlockReason(
            sourceName = "EXAMPLE_A",
            sourceMetaJson = meta("trashed_at" to "1000"),
            targetName = "EXAMPLE_B",
            targetMetaJson = meta(),
        )
        assertTrue(reason!!.contains("EXAMPLE_A"))
    }

    @Test
    fun `merge of two usable entries is allowed and missing entries are named`() {
        assertNull(mergeBlockReason("EXAMPLE_A", meta(), "EXAMPLE_B", meta()))
        assertTrue(
            mergeBlockReason("EXAMPLE_A", null, "EXAMPLE_B", meta())!!.contains("EXAMPLE_A"),
        )
        assertTrue(
            mergeBlockReason("EXAMPLE_A", meta(), "EXAMPLE_B", null)!!.contains("EXAMPLE_B"),
        )
    }

    @Test
    fun `undecryptable export note names the skipped entries`() {
        assertEquals("", undecryptableSkippedNote(emptyList()))
        val note = undecryptableSkippedNote(listOf("EXAMPLE_BROKEN"))
        assertTrue(note.contains("EXAMPLE_BROKEN"))
        assertTrue(note.contains("undecryptable"))
    }
}
