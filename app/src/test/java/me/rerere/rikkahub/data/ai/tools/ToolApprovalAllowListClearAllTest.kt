package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolApprovalAllowListClearAllTest {

    @Test
    fun `clearAll drops every chat grant and publishes empty flow`() {
        val conv = Uuid.random()
        ToolApprovalAllowList.grantForChat(conv, "ssh_exec")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec"))
        assertTrue(ToolApprovalAllowList.grantsFlow.value.isNotEmpty())
        ToolApprovalAllowList.clearAll()
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "ssh_exec"))
        assertTrue(ToolApprovalAllowList.grantsFlow.value.isEmpty())
    }
}
