package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import org.junit.Assert.assertFalse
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
    fun `plaintext vault exports and permanent deletion never get a persistent grant`() {
        // Chat scope is the user's choice on the approval card; a persistent
        // grant or unattended auto-approval stays out for these tools.
        listOf(
            "vault_export_env", "vault_export_loadcreds", "vault_export_file",
            "vault_credential_permanent_delete",
        ).forEach { name ->
            assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
            org.junit.Assert.assertFalse(name, ToolApprovalDefaults.allowsAlwaysAllow(name))
            org.junit.Assert.assertFalse(name, ToolApprovalDefaults.isAutoApprovable(name))
        }
        // Chat scope is the user's choice: named exports, single-file export
        // and permanent deletion yes; whole-vault dump and no-names export_env no.
        assertTrue(ToolApprovalDefaults.allowsChatScope("vault_export_file"))
        assertTrue(ToolApprovalDefaults.allowsChatScope("vault_credential_permanent_delete"))
        assertTrue(ToolApprovalDefaults.allowsChatScope("vault_export_env", """{"names":["KEY"]}"""))
        org.junit.Assert.assertFalse(ToolApprovalDefaults.allowsChatScope("vault_export_loadcreds"))
        org.junit.Assert.assertFalse(ToolApprovalDefaults.allowsChatScope("vault_export_env", "{}"))
        org.junit.Assert.assertFalse(ToolApprovalDefaults.allowsChatScope("vault_export_env", """{"names":[]}"""))
    }

    @Test
    fun `termux session send requires approval like session start`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("termux_session_send"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("termux_session_send"))
        assertTrue(ToolApprovalDefaults.allowsChatScope("termux_session_send"))
    }

    @Test
    fun `credential exec and acp tools are in the central set, not only NO_ALWAYS_ALLOW`() {
        // Factories set needsApproval { true } and NO_ALWAYS_ALLOW barred blanket
        // grants, but requiresApproval(name) was false, so name-based checks
        // (discovery, headless authorization) disagreed with the factories.
        listOf("acp_subagent", "vault_http_exec", "vault_ssh_exec", "vault_totp_code")
            .forEach { name ->
                assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
                org.junit.Assert.assertFalse(name, ToolApprovalDefaults.allowsAlwaysAllow(name))
                assertTrue(name, ToolApprovalDefaults.requiresHeadlessAuthorization(name))
            }
    }

    @Test
    fun `side-effecting tools without a factory gate are centrally registered`() {
        listOf(
            "update_app_icon", "show_toast", "termux_session_kill", "mcp_test", "test_model",
        ).forEach { name ->
            assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
            assertTrue(name, ToolApprovalDefaults.allowsAlwaysAllow(name))
        }
    }

    @Test
    fun `delete class tools require per-call approval`() {
        listOf(
            "delete_file", "batch_delete", "delete_job", "delete_ssh_host",
            "mcp_delete", "workflow_delete", "workspace_delete_file", "workspace_purge_deleted_file",
            "telegram_delete_commands", "vault_credential_delete",
            "keystore_delete_key", "quick_script_delete",
        ).forEach { name ->
            assertTrue(name, ToolApprovalDefaults.requiresApproval(name))
            assertFalse(name, ToolApprovalDefaults.allowsAlwaysAllow(name))
            assertFalse(name, ToolApprovalDefaults.isAutoApprovable(name))
        }
        assertFalse(ToolApprovalDefaults.allowsChatScope("workspace_purge_deleted_file"))
        // Backspace and plaintext-export cleanup stay exempt by design.
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("keyboard_delete"))
        assertTrue(ToolApprovalDefaults.allowsAlwaysAllow("vault_delete_file_export"))
    }

    @Test
    fun `dry run previews skip approval only for tools that implement them`() {
        fun args(json: String) = Json.parseToJsonElement(json)
        assertFalse(needsApprovalFor("delete_file", args("{\"dry_run\":true}")))
        assertTrue(needsApprovalFor("delete_file", args("{\"dry_run\":false}")))
        assertTrue(needsApprovalFor("delete_file", args("{}")))
        // A string flag does not count, and tools without a preview
        // implementation cannot be bypassed by adding the flag.
        assertTrue(needsApprovalFor("delete_file", args("{\"dry_run\":\"true\"}")))
        assertTrue(needsApprovalFor("write_text_file", args("{\"dry_run\":true}")))
        assertTrue(needsApprovalFor("mcp__srv__delete", args("{\"dry_run\":true}")))
        // Default-preview tools preview when the flag is omitted.
        assertFalse(needsApprovalFor("vault_credential_normalize_names", args("{}")))
        assertTrue(
            needsApprovalFor(
                "vault_credential_normalize_names", args("{\"dry_run\":false}"),
            ),
        )
    }

    @Test
    fun `compose_steps chat scope covers read and write batches`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("compose_steps"))
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("compose_steps"))
        assertFalse(ToolApprovalDefaults.isAutoApprovable("compose_steps"))
        // Name-only: grantable in principle; enforcement is parameter-aware.
        assertTrue(ToolApprovalDefaults.allowsChatScope("compose_steps"))
        assertTrue(
            ToolApprovalDefaults.allowsChatScope(
                "compose_steps",
                """{"steps":[{"tool":"list_files","args":{}}]}""",
            ),
        )
        assertTrue(
            ToolApprovalDefaults.allowsChatScope(
                "compose_steps",
                """{"steps":[{"tool":"write_text_file","args":{}}]}""",
            ),
        )
        assertFalse(
            ToolApprovalDefaults.allowsChatScope("compose_steps", """{"steps":[]}"""),
        )
    }
}
