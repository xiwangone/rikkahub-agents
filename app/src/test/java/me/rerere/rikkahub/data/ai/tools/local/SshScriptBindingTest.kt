package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshScriptBindingTest {

    private fun args(vararg pairs: Pair<String, String>) =
        JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })

    @Test
    fun `frozen host identity must match the resolved entry`() {
        assertNull(sshHostIdentityMismatch(args("name" to "prod"), "host-a"))
        assertNull(
            sshHostIdentityMismatch(
                args("name" to "prod", "host_id" to "host-a", "bound_host_id" to "host-a"),
                "host-a",
            ),
        )
        // Name recreated as a different entry, or fields naming another host.
        assertEquals(
            "host-a",
            sshHostIdentityMismatch(args("name" to "prod", "host_id" to "host-a"), "host-b"),
        )
        assertEquals(
            "host-b",
            sshHostIdentityMismatch(
                args("host_id" to "host-a", "bound_host_id" to "host-b"),
                "host-a",
            ),
        )
    }

    @Test
    fun `bound call stays on the bound candidate`() {
        val candidates = listOf("host-a", "host-b", "host-c")
        assertEquals(
            candidates,
            sshCandidatesWithinBound(candidates, null) { it },
        )
        assertEquals(
            listOf("host-a"),
            sshCandidatesWithinBound(candidates, "host-a") { it },
        )
    }

    @Test
    fun `script digest freezes the approved bytes`() {
        val approved = "echo v1\n".toByteArray()
        val updated = "echo v2\n".toByteArray()
        val digest = quickScriptDigest(approved)
        assertTrue(quickScriptDigestMatches(digest, approved))
        assertFalse(quickScriptDigestMatches(digest, updated))
        assertTrue(quickScriptDigestMatches(null, updated))
        assertTrue(quickScriptDigestMatches("", updated))
    }
}
