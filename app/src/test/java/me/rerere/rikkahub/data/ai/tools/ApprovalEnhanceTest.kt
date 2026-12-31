package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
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
    fun `untargeted grant keeps legacy behaviour`() {
        ToolApprovalAllowList.grantForChat(conv, "read_file")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "read_file"))
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "read_file", "anywhere"))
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
        assertFalse(ExternalWebTaint.isTainted(conv))
        ExternalWebTaint.markIfWebTool(conv, "scrape_web")
        assertTrue(ExternalWebTaint.isTainted(conv))
    }

    @Test
    fun `config undo store caps entries and undoes once`() = runBlocking {
        var restored = 0
        repeat(ConfigUndoStore.MAX_ENTRIES + 2) { i ->
            ConfigUndoStore.record("change-$i") { restored++ }
        }
        assertEquals(ConfigUndoStore.MAX_ENTRIES, ConfigUndoStore.flow.value.size)
        val newest = ConfigUndoStore.flow.value.first()
        assertTrue(ConfigUndoStore.undo(newest.id))
        assertEquals(1, restored)
        assertFalse(ConfigUndoStore.undo(newest.id))
        assertEquals(ConfigUndoStore.MAX_ENTRIES - 1, ConfigUndoStore.flow.value.size)
    }
}
