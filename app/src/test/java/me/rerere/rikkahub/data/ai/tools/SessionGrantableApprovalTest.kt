package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审批分级的两条边界：
 *
 * 1. **本会话允许（💬）对可授予会话范围的工具生效** —— 包括 NO_ALWAYS_ALLOW 高危工具
 *    （命名导出 / 单文件导出 / 永久删除可；整库导出与无 names 的 export_env 除外）；
 * 2. **但全局 YOLO / 持久「总是允许」对 NO_ALWAYS_ALLOW 仍然无效** ——
 *    长期或无人值守式的放行不允许覆盖这些工具。
 *
 * 会话级授权的安全边界全在 [ToolApprovalAllowList]：粒度 (conversationId, toolName)、
 * 内存态、/new 清零、可单条撤销。
 */
class SessionGrantableApprovalTest {

    private val conv = Uuid.parse("00000000-0000-4000-8000-000000000001")

    @After
    fun tearDown() {
        ToolApprovalAllowList.clearChat(conv)
    }

    @Test
    fun `chat scope accepts every tool including high-risk ones`() {
        val all = (ToolApprovalDefaults.NO_ALWAYS_ALLOW - ToolApprovalDefaults.NO_CHAT_SCOPE) +
            listOf("workspace_shell", "ssh_exec_saved", "read_file")
        for (tool in all) {
            assertTrue("$tool should accept chat scope", ToolApprovalDefaults.allowsChatScope(tool))
        }
    }

    @Test
    fun `plaintext Vault exports and permanent deletion never get a persistent grant`() {
        for (tool in listOf(
            "vault_export_env", "vault_export_loadcreds", "vault_export_file",
            "vault_credential_permanent_delete",
        )) {
            assertTrue(ToolApprovalDefaults.requiresApproval(tool))
            assertFalse(ToolApprovalDefaults.allowsAlwaysAllow(tool))
            assertFalse(ToolApprovalDefaults.isAutoApprovable(tool))
        }
        // Chat scope: named exports, single-file export and permanent deletion
        // are the user's choice on the card; whole-vault dump and no-names
        // export_env stay per-call.
        assertTrue(ToolApprovalDefaults.allowsChatScope("vault_export_file"))
        assertTrue(ToolApprovalDefaults.allowsChatScope("vault_credential_permanent_delete"))
        assertTrue(ToolApprovalDefaults.allowsChatScope("vault_export_env", """{"names":["A"]}"""))
        assertFalse(ToolApprovalDefaults.allowsChatScope("vault_export_loadcreds"))
        assertFalse(ToolApprovalDefaults.allowsChatScope("vault_export_env", "{}"))
        assertFalse(ToolApprovalDefaults.allowsChatScope("vault_export_env", """{"names":[]}"""))
    }

    @Test
    fun `chat-scope grant is per conversation and revocable`() {
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "vault_ssh_exec"))

        ToolApprovalAllowList.grantForChat(conv, "vault_ssh_exec")
        assertTrue(ToolApprovalAllowList.isAllowedForChat(conv, "vault_ssh_exec"))
        // 只影响被授予的那一个工具
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "eval_javascript"))

        ToolApprovalAllowList.revokeForChat(conv, "vault_ssh_exec")
        assertFalse(ToolApprovalAllowList.isAllowedForChat(conv, "vault_ssh_exec"))
    }

    @Test
    fun `clearing a chat drops all grants`() {
        ToolApprovalAllowList.grantForChat(conv, "vault_ssh_exec")
        ToolApprovalAllowList.grantForChat(conv, "keystore_decrypt")
        assertEquals(2, ToolApprovalAllowList.listForChat(conv).size)

        ToolApprovalAllowList.clearChat(conv)
        assertTrue(ToolApprovalAllowList.listForChat(conv).isEmpty())
    }

    @Test
    fun `high-risk tools never become auto-approvable by blanket paths`() {
        for (tool in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
            assertFalse(
                "$tool must not be auto-approvable by YOLO / headless",
                ToolApprovalDefaults.isAutoApprovable(tool),
            )
            assertFalse(
                "$tool must not offer persistent always-allow",
                ToolApprovalDefaults.allowsAlwaysAllow(tool),
            )
        }
    }
}
