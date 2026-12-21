package me.rerere.rikkahub.data.ai.mcp.server

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMcpHardlineGuardTest {

    private fun tool(name: String, withCommandArg: Boolean = true) = Tool(
        name = name,
        description = "synthetic",
        parameters = {
            if (withCommandArg) {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("command", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("command"),
                )
            } else {
                null
            }
        },
        execute = { emptyList() },
    )

    @Test
    fun `listing keeps guarded command tools and hides unguarded ones`() {
        val tools = listOf(
            tool("termux_run_command"),
            tool("ssh_exec"),
            tool("workspace_shell"),
            tool("synthetic_unchecked_shell"),
            tool("synthetic_read_only", withCommandArg = false),
        )
        val listed = LocalMcpHardlineGuard.toolsForListing(tools).map { it.name }
        assertTrue(listed.containsAll(listOf("termux_run_command", "ssh_exec", "workspace_shell")))
        assertTrue("synthetic_read_only" in listed)
        assertFalse("synthetic_unchecked_shell" in listed)
    }

    @Test
    fun `blocked command and unguarded command tool are refused`() {
        assertNotNull(
            LocalMcpHardlineGuard.refusalReason(
                tool("ssh_exec"),
                buildJsonObject { put("command", "rm -rf /") },
            ),
        )
        assertEquals(
            "command tool has no hardline guard",
            LocalMcpHardlineGuard.refusalReason(
                tool("synthetic_unchecked_shell"),
                buildJsonObject { put("command", "echo ok") },
            ),
        )
    }

    @Test
    fun `ordinary command and non command tool pass the floor`() {
        assertNull(
            LocalMcpHardlineGuard.refusalReason(
                tool("ssh_exec"),
                buildJsonObject { put("command", "echo ok") },
            ),
        )
        assertNull(
            LocalMcpHardlineGuard.refusalReason(
                tool("synthetic_read_only", withCommandArg = false),
                buildJsonObject { put("command", "rm -rf /") },
            ),
        )
    }
}
