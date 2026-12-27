package me.rerere.rikkahub.data.ai.mcp.server

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpAcpApprovalSummaryTest {

    @Test
    fun `acp summary shows destination and command before truncated task`() {
        val summary = requireNotNull(mcpAcpApprovalSummary(
            buildJsonObject {
                put("task", "x".repeat(500))
                put("host_id", "host-a")
                put("host_endpoint", "deploy@192.0.2.10:22")
                put("command", "agy acp")
                put("target_fingerprint", "secret-fingerprint")
                put("cwd_frozen", "/srv/work")
                put("model_frozen", "m1")
                put("approval_prepared", true)
            },
        ))
        val lines = summary.lines()
        assertEquals("host_endpoint: deploy@192.0.2.10:22", lines[0])
        assertEquals("command: agy acp", lines[1])
        assertEquals("cwd: /srv/work", lines[2])
        assertEquals("model: m1", lines[3])
        assertTrue(lines[4].startsWith("task: "))
        assertEquals(200, lines[4].removePrefix("task: ").length)
        assertFalse(summary.contains("host-a"))
        assertFalse(summary.contains("secret-fingerprint"))
    }

    @Test
    fun `acp summary falls back to raw cwd and model and null when empty`() {
        val summary = mcpAcpApprovalSummary(
            buildJsonObject {
                put("cwd", "/tmp/a")
                put("model", "m2")
            },
        )
        assertEquals("cwd: /tmp/a\nmodel: m2", summary)
        assertNull(mcpAcpApprovalSummary(buildJsonObject { }))
    }
}
