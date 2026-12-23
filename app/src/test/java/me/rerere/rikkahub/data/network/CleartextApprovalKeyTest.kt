package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CleartextApprovalKeyTest {

    @Test
    fun `approval key is scoped to host and port`() {
        assertEquals("example.com|8080", cleartextApprovalKey("Example.COM.", 8080))
        assertNotEquals(
            cleartextApprovalKey("example.com", 80),
            cleartextApprovalKey("example.com", 8080),
        )
        // A legacy host-only record never equals a port-scoped key, so
        // it cannot silently cover every port on the host.
        assertNotEquals("example.com", cleartextApprovalKey("example.com", 80))
    }

    @Test
    fun `approval display shows host and port`() {
        assertEquals("example.com:8080", cleartextApprovalDisplay("example.com|8080"))
        assertEquals(
            "[2606:4700:4700::1111]:8080",
            cleartextApprovalDisplay(cleartextApprovalKey("2606:4700:4700::1111", 8080)),
        )
        // Legacy bare-host records display as stored.
        assertEquals("example.com", cleartextApprovalDisplay("example.com"))
    }
}
