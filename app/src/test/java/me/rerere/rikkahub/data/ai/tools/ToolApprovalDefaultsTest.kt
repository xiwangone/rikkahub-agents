package me.rerere.rikkahub.data.ai.tools

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for issue #42: launch_activity had no approval gate while its sibling launch_app
 * did. Asserts the fix without re-testing the whole [ToolApprovalDefaults] set.
 */
class ToolApprovalDefaultsTest {

    @Test
    fun `launch_activity requires approval, same as launch_app`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("launch_activity"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("launch_activity"))
    }

    @Test
    fun `keystore_delete_key and vault key mutators are approval gated`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("keystore_delete_key"))
        org.junit.Assert.assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("keystore_delete_key"))
        assertTrue(ToolApprovalDefaults.requiresApproval("vault_gen_key"))
        assertTrue(ToolApprovalDefaults.requiresApproval("vault_credential_normalize_names"))
        assertTrue(ToolApprovalDefaults.requiresApproval("vault_pgp_sign"))
        assertTrue(ToolApprovalDefaults.requiresApproval("vault_pgp_decrypt"))
    }

    @Test
    fun `sensitive reads require approval`() {
        listOf(
            "get_location",
            "take_screenshot",
            "browser_screenshot",
            "list_installed_apps",
            "list_active_notifications",
            "list_recent_notifications",
            "read_window_tree",
        ).forEach { name ->
            assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
            assertTrue(name, ToolApprovalDefaults.allowsAlwaysAllow(name))
        }
    }

    @Test
    fun `plaintext vault exports and permanent deletion require per-call approval`() {
        // vault_export_file writes recoverable plaintext like env/loadcreds,
        // and permanent deletion is irreversible: no persistent grant, no
        // per-chat grant, no unattended auto-approval for any of them.
        listOf(
            "vault_export_env", "vault_export_loadcreds", "vault_export_file",
            "vault_credential_permanent_delete",
        ).forEach { name ->
            assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
            org.junit.Assert.assertFalse(name, ToolApprovalDefaults.allowsAlwaysAllow(name))
            org.junit.Assert.assertFalse(name, ToolApprovalDefaults.allowsChatScope(name))
            org.junit.Assert.assertFalse(name, ToolApprovalDefaults.isAutoApprovable(name))
        }
    }

    @Test
    fun `termux session send requires approval like session start`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("termux_session_send"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("termux_session_send"))
        assertTrue(ToolApprovalDefaults.allowsChatScope("termux_session_send"))
    }
}
