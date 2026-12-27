package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the snapshot normalization used when grant/revoke sync the
 * synchronous approval snapshot from the DataStore edit result, so a
 * request arriving right after a permanent grant never re-prompts
 * against a stale or un-normalized set.
 */
class CleartextSnapshotSyncTest {

    @Test
    fun `stored keys are trimmed lowercased and blanks dropped`() {
        assertEquals(
            setOf("example.com|8080", "[::1]|80"),
            cleartextSnapshotFrom(setOf(" Example.COM|8080 ", "[::1]|80", "", "  ")),
        )
    }

    @Test
    fun `null stored set reads as no approvals`() {
        assertEquals(emptySet<String>(), cleartextSnapshotFrom(null))
    }

    @Test
    fun `revoked key disappears from the synced snapshot`() {
        val afterGrant = cleartextSnapshotFrom(setOf("example.com|8080"))
        val afterRevoke = cleartextSnapshotFrom(afterGrant - "example.com|8080")
        assertEquals(setOf("example.com|8080"), afterGrant)
        assertEquals(emptySet<String>(), afterRevoke)
    }
}
