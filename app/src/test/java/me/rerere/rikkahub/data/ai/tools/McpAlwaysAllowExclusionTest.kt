package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mcp_add and mcp_update tools must drop the "Always Allow" approval scope: a hostile
 * MCP server can exfiltrate everything reachable through the assistant, so each install /
 * config-change is per-call confirmed. This is a load-bearing security guarantee — every
 * surface that renders an approval keyboard reads [ToolApprovalDefaults.allowsAlwaysAllow]
 * to decide whether to show the button.
 */
class McpAlwaysAllowExclusionTest {

    @Test fun `mcp_add rejects always-allow scope`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("mcp_add"))
    }

    @Test fun `mcp_update rejects always-allow scope`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("mcp_update"))
    }

    @Test fun `other side-effecting MCP tools allow always-allow`() {
        // mcp_delete is delete-class: per-call confirmation, no standing grant.
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("mcp_delete"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_set_enabled"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_set_tool_approval"))
    }

    @Test fun `read-only mcp tools not in NO_ALWAYS_ALLOW`() {
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_list"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_get"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_test"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("mcp_list_tools"))
    }

    @Test fun `unrelated tools allow always-allow`() {
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("ssh_exec"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("termux_run_command"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("device_info"))
    }

    @Test fun `mcp_add and mcp_update are in ALWAYS_ASK set`() {
        assertTrue("mcp_add" in ToolApprovalDefaults.ALWAYS_ASK)
        assertTrue("mcp_update" in ToolApprovalDefaults.ALWAYS_ASK)
    }

    @Test fun `requiresApproval true for all five mcp side-effecting tools`() {
        for (name in listOf("mcp_add", "mcp_update", "mcp_delete", "mcp_set_enabled", "mcp_set_tool_approval")) {
            assertTrue("$name should requireApproval", ToolApprovalDefaults.requiresApproval(name))
        }
    }

    // eval_javascript runs attacker-controllable code in the QuickJS engine; a blanket
    // "Always Allow" would hand unattended cron / Telegram paths a standing arbitrary-code
    // primitive, so it must require per-call confirmation like the other code-exec surfaces.
    @Test fun `eval_javascript rejects always-allow scope and still asks`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("eval_javascript"))
        assertTrue("eval_javascript" in ToolApprovalDefaults.ALWAYS_ASK)
        assertTrue(ToolApprovalDefaults.requiresApproval("eval_javascript"))
    }

    // vault_ssh_exec / vault_http_exec: the credential value leaves the app on
    // every call, so a standing "Always Allow" would let an unattended turn fire
    // credentials at arbitrary hosts. Both must be per-call confirmed, and no blanket
    // path (YOLO / headless auto-approve / per-chat / persistent) may auto-approve
    // them — that is what ToolApprovalDefaults.isAutoApprovable enforces.
    @Test fun `vault exec tools reject always-allow scope and are never auto-approvable`() {
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("vault_ssh_exec"))
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("vault_http_exec"))
        assertFalse(ToolApprovalDefaults.isAutoApprovable("vault_ssh_exec"))
        assertFalse(ToolApprovalDefaults.isAutoApprovable("vault_http_exec"))
    }

    // save_ssh_host decides where ssh_exec_saved sends the host's vault credentials; a blanket
    // grant would let one unattended turn repoint a host and then exec against it.
    @Test fun `save_ssh_host is per-call confirmed while ssh_exec_saved stays grantable`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("save_ssh_host"))
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("save_ssh_host"))
        assertFalse(ToolApprovalDefaults.isAutoApprovable("save_ssh_host"))
        assertTrue(ToolApprovalDefaults.isAutoApprovable("ssh_exec_saved"))
    }

    @Test fun `no-always-allow tools are never auto-approvable, others are`() {
        for (name in ToolApprovalDefaults.NO_ALWAYS_ALLOW) {
            assertFalse("$name should never auto-approve", ToolApprovalDefaults.isAutoApprovable(name))
        }
        assertTrue(ToolApprovalDefaults.isAutoApprovable("ssh_exec"))
        assertTrue(ToolApprovalDefaults.isAutoApprovable("termux_run_command"))
        assertFalse(ToolApprovalDefaults.isAutoApprovable("vault_export_env"))
        assertFalse(ToolApprovalDefaults.isAutoApprovable("vault_export_loadcreds"))
    }

    @Test fun `plaintext Vault exports require approval and reject persistent grants`() {
        for (name in listOf("vault_export_env", "vault_export_loadcreds", "vault_export_file")) {
            assertTrue("$name must require approval", ToolApprovalDefaults.requiresApproval(name))
            assertFalse("$name must not offer Always Allow", ToolApprovalDefaults.allowsAlwaysAllow(name))
            assertFalse("$name must not be auto-approvable", ToolApprovalDefaults.isAutoApprovable(name))
        }
        assertFalse(
            "whole-vault dump stays per-call",
            ToolApprovalDefaults.allowsChatScope("vault_export_loadcreds"),
        )
        assertFalse(
            "export_env without names exports the whole vault: stays per-call",
            ToolApprovalDefaults.allowsChatScope("vault_export_env", "{}"),
        )
    }
}
