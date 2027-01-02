package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalEnhanceTest {

    private val conv = Uuid.parse("00000000-0000-4000-8000-000000000002")

    @After
    fun tearDown() {
        ToolApprovalAllowList.clearChat(conv)
        ExternalWebTaint.clearChat(conv)
        ConfigUndoStore.clearAll()
    }

    @Test
    fun `target-scoped grant does not leak to another target`() {
        ToolApprovalAllowList.grantForChat(conv, "ssh_exec_saved", "sandbox-a")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "sandbox-a"))
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "prod-b"))
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved"))
        val grants = ToolApprovalAllowList.listGrantsForChat(conv)
        assertEquals(1, grants.size)
        assertEquals("sandbox-a", grants[0].target)
        ToolApprovalAllowList.revokeForChat(conv, "ssh_exec_saved", "sandbox-a")
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "sandbox-a"))
    }

    @Test
    fun `untargeted grant only matches calls without a target`() {
        ToolApprovalAllowList.grantForChat(conv, "read_file")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "read_file"))
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "read_file", "anywhere"))
        ToolApprovalAllowList.grantForChat(conv, "ssh_exec_saved")
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "host-a"))
        ToolApprovalAllowList.grantForChat(conv, "ssh_exec_saved", "host-a")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "host-a"))
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "host-b"))
    }

    @Test
    fun `target extraction only for remote and workspace tools`() {
        assertEquals(
            "sandbox-a",
            ApprovalTarget.extract("ssh_exec_saved", """{"name":"sandbox-a","command":"ls"}"""),
        )
        assertEquals(
            "ws-1",
            ApprovalTarget.extract("workspace_delete_file", """{"workspace":"ws-1","path":"a"}"""),
        )
        assertEquals(
            "host-1",
            ApprovalTarget.extract("acp_subagent", """{"host":"host-1","task":"x"}"""),
        )
        assertNull(ApprovalTarget.extract("read_file", """{"name":"sandbox-a"}"""))
        assertNull(ApprovalTarget.extract("ssh_exec_saved", "not json"))
        assertNull(ApprovalTarget.extract("ssh_exec_saved", null))
    }

    @Test
    fun `external web taint marks only web tools`() {
        assertFalse(ExternalWebTaint.isTainted(conv))
        ExternalWebTaint.markIfWebTool(conv, "read_file")
        ExternalWebTaint.markIfWebTool(conv, "browser_done")
        assertFalse(ExternalWebTaint.isTainted(conv))
        ExternalWebTaint.markIfWebTool(conv, "browser_get_text")
        assertTrue(ExternalWebTaint.isTainted(conv))
        ExternalWebTaint.clearChat(conv)
        assertFalse(ExternalWebTaint.isTainted(conv))
        ExternalWebTaint.markIfWebTool(conv, "scrape_web")
        assertTrue(ExternalWebTaint.isTainted(conv))
    }

    @Test
    fun `web taint invalidates pre-taint high-sensitivity grants until re-granted`() {
        ToolApprovalAllowList.grantForChat(conv, "ssh_exec_saved", "prod")
        assertTrue(
            ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "prod", requirePostTaint = true),
        )
        ExternalWebTaint.markIfWebTool(conv, "web_fetch")
        // High-sensitivity (requirePostTaint = true) asks again once after taint.
        assertFalse(
            ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "prod", requirePostTaint = true),
        )
        // Routine tools (requirePostTaint = false) remain unaffected.
        assertTrue(
            ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "prod", requirePostTaint = false),
        )
        // Re-granting after taint restores session-level auto-approval.
        ToolApprovalAllowList.grantForChat(conv, "ssh_exec_saved", "prod")
        assertTrue(
            ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec_saved", "prod", requirePostTaint = true),
        )
        // clearChat clears web taint along with grants.
        ToolApprovalAllowList.clearChat(conv)
        assertFalse(ExternalWebTaint.isTainted(conv))
    }

    @Test
    fun `provider tools extract provider target scope`() {
        assertEquals(
            "prov-1",
            ApprovalTarget.extract("manage_provider", """{"provider_id":"prov-1","action":"update"}"""),
        )
        assertEquals(
            "openai",
            ApprovalTarget.extract("manage_provider_model", """{"provider":"openai","action":"add"}"""),
        )
    }

    @Test
    fun `config undo runs a matching entry only once under concurrent clicks`() = runBlocking {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val executions = java.util.concurrent.atomic.AtomicInteger()
        val entry = ConfigUndoStore.record("concurrent", conv) {
            executions.incrementAndGet()
            started.complete(Unit)
            release.await()
        }
        val first = async { ConfigUndoStore.undo(entry.id, conv) }
        started.await()
        val second = async { ConfigUndoStore.undo(entry.id, conv) }
        assertEquals(ConfigUndoStore.UndoResult.IN_PROGRESS, second.await())
        release.complete(Unit)
        assertEquals(ConfigUndoStore.UndoResult.SUCCESS, first.await())
        assertEquals(1, executions.get())
        assertTrue(ConfigUndoStore.listForConversation(conv).none { it.id == entry.id })
    }

    @Test
    fun `config undo is isolated by conversation`() = runBlocking {
        val other = Uuid.parse("00000000-0000-4000-8000-000000000003")
        var restored = 0
        val entry = ConfigUndoStore.record("conversation A change", conv) { restored++ }
        assertEquals(listOf(entry), ConfigUndoStore.listForConversation(conv))
        assertTrue(ConfigUndoStore.listForConversation(other).isEmpty())
        assertEquals(ConfigUndoStore.UndoResult.NOT_FOUND, ConfigUndoStore.undo(entry.id, other))
        assertEquals(0, restored)
        assertEquals(ConfigUndoStore.UndoResult.SUCCESS, ConfigUndoStore.undo(entry.id, conv))
        assertEquals(1, restored)
        assertTrue(ConfigUndoStore.listForConversation(conv).isEmpty())
    }

    @Test
    fun `stale config undo is rejected and remains available until state matches`() = runBlocking {
        var current = "newer"
        var restored = 0
        val entry = ConfigUndoStore.record(
            label = "provider change",
            conversationId = conv,
            canUndo = { current == "newer" },
        ) {
            if (current != "newer") throw ConfigUndoConflictException()
            current = "older"
            restored++
        }
        current = "edited again"
        assertEquals(ConfigUndoStore.UndoResult.STALE, ConfigUndoStore.undo(entry.id, conv))
        assertEquals(0, restored)
        assertEquals(listOf(entry), ConfigUndoStore.listForConversation(conv))
        current = "newer"
        assertEquals(ConfigUndoStore.UndoResult.SUCCESS, ConfigUndoStore.undo(entry.id, conv))
        assertEquals("older", current)
        assertEquals(1, restored)
        assertTrue(ConfigUndoStore.listForConversation(conv).isEmpty())
    }
    @Test
    fun `config undo store caps entries and undoes once`() = runBlocking {
        var restored = 0
        repeat(ConfigUndoStore.MAX_ENTRIES + 2) { i ->
            ConfigUndoStore.record("change-$i") { restored++ }
        }
        assertEquals(ConfigUndoStore.MAX_ENTRIES, ConfigUndoStore.flow.value.size)
        val newest = ConfigUndoStore.flow.value.first()
        assertEquals(ConfigUndoStore.UndoResult.SUCCESS, ConfigUndoStore.undo(newest.id))
        assertEquals(1, restored)
        assertEquals(ConfigUndoStore.UndoResult.NOT_FOUND, ConfigUndoStore.undo(newest.id))
        assertEquals(ConfigUndoStore.MAX_ENTRIES - 1, ConfigUndoStore.flow.value.size)
    }
}
