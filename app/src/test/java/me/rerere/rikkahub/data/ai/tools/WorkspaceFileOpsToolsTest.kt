package me.rerere.rikkahub.data.ai.tools

import me.rerere.workspace.WorkspaceLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * workspace_delete_file / move / copy 的路径映射与审批默认,
 * 以及 shell 描述的 kind 措辞 (沙箱不称 remote SSH host) 与 preset 说明。
 */
class WorkspaceFileOpsToolsTest {

    private val layout = WorkspaceLayout(
        workspaceDir = "/home/user",
        writableRoots = listOf("/home/user", "/tmp"),
    )

    @Test
    fun `files relative mapping only accepts inside workspace dir`() {
        assertEquals("a/b.txt", workspaceFilesRelative(layout, "/home/user/a/b.txt"))
        assertEquals("a.txt", workspaceFilesRelative(layout, "/home/user/./a.txt"))
        assertNull(workspaceFilesRelative(layout, "/home/user"))
        assertNull(workspaceFilesRelative(layout, "/tmp/a.txt"))
        assertNull(workspaceFilesRelative(layout, "/home/user2/a.txt"))
        assertNull(workspaceFilesRelative(layout, "/home/user/../etc/passwd"))
    }

    @Test
    fun `delete defaults to approval while move and copy follow write tools`() {
        assertTrue(resolveWorkspaceToolApproval("workspace_delete_file", emptyMap()))
        assertFalse(resolveWorkspaceToolApproval("workspace_move_file", emptyMap()))
        assertFalse(resolveWorkspaceToolApproval("workspace_copy_file", emptyMap()))
        // 工作区开关可改默认
        assertFalse(
            resolveWorkspaceToolApproval(
                "workspace_delete_file",
                mapOf("workspace_delete_file" to false),
            ),
        )
    }

    @Test
    fun `recycle IDs are strict UUIDs and recycle paths stay workspace-relative`() {
        val id = "12345678-1234-1234-1234-123456789abc"
        assertEquals(".rikkahub-trash/$id", workspaceTrashRelativePath(id))
        assertTrue(isWorkspaceTrashPath(".rikkahub-trash/$id"))
        assertTrue(isWorkspaceTrashPath(".rikkahub-trash"))
        assertFalse(isWorkspaceTrashPath(".rikkahub-trash-other/$id"))
        try {
            workspaceTrashRelativePath("../outside")
            throw AssertionError("invalid restore ID should be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("UUID"))
        }
    }

    @Test
    fun `purge is always approved while restore follows normal write approval`() {
        assertTrue(resolveWorkspaceToolApproval("workspace_purge_deleted_file", emptyMap()))
        assertFalse(resolveWorkspaceToolApproval("workspace_restore_deleted_file", emptyMap()))
    }

    @Test
    fun `shell description explains presets with an example`() {
        val desc = buildShellToolDescription(layout, defaultCwd = null, supportsBackground = true)
        assertTrue(desc.contains("preset=\"<name>\""))
        assertTrue(desc.contains("preset_args"))
        assertTrue(desc.contains("{\"preset\": \"build\""))
        assertTrue(desc.contains("/home/user/.agents/shell-presets.json"))
    }

    @Test
    fun `sandbox shell description does not call the sandbox a remote SSH host`() {
        val desc = buildShellToolDescription(
            layout,
            defaultCwd = null,
            supportsBackground = false,
            sandboxNote = "This workspace is a sandbox (E2B) with public port access OFF.",
            kind = WorkspaceToolKind.SANDBOX,
        )
        assertTrue(desc.contains("inside a sandbox session"))
        assertFalse(desc.contains("remote host"))
        assertFalse(desc.contains("SSH channel"))
        assertTrue(desc.contains("setsid nohup"))
    }

    @Test
    fun `ssh shell description keeps remote host wording`() {
        val desc = buildShellToolDescription(
            layout,
            defaultCwd = null,
            supportsBackground = false,
            kind = WorkspaceToolKind.SSH,
        )
        assertTrue(desc.contains("remote SSH host"))
        assertTrue(desc.contains("SSH channel"))
    }
}
