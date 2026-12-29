package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for [buildWorkspaceReminder] — the pure state -> system-prompt selector.
 *
 * Contract:
 * - bound + READY            -> full `<workspace>` block advertising the workspace_* tools
 * - bound + not READY        -> `<workspace-setup>` telling the model how to guide the user to
 *                               install/repair the rootfs (tailored per DISABLED/INSTALLING/BROKEN)
 * - unbound, workspaces exist -> `<workspace-setup>` telling the model how to guide binding via +
 * - no workspace at all       -> null (nothing injected)
 *
 * Note: the READY block is the only one containing the exact tag `<workspace>`; the guidance
 * blocks use `<workspace-setup>`, so `contains("<workspace>")` distinguishes "tools live" from
 * "tools unavailable, here's how to enable".
 */
class WorkspaceReminderTransformerTest {

    private fun workspace(status: WorkspaceShellStatus, name: String = "demo") = WorkspaceEntity(
        id = "id-$name",
        name = name,
        root = "id-$name",
        shellStatus = status.name,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `bound and READY yields the full workspace block with tools`() {
        val prompt = buildWorkspaceReminder(workspace(WorkspaceShellStatus.READY, "proj"), hasAnyWorkspace = true)
        requireNotNull(prompt)
        assertTrue(prompt.contains("<workspace>"))
        assertTrue(prompt.contains("proj"))
        assertTrue(prompt.contains("workspace_shell"))
        assertTrue(prompt.contains("diff_files"))
        assertTrue(prompt.contains("workspace_delete_file"))
        assertTrue(prompt.contains("workspace_move_file"))
        assertTrue(prompt.contains("workspace_copy_file"))
        assertTrue(prompt.contains("find /workspace -name '*.kt'"))
    }

    @Test
    fun `bound but DISABLED yields setup guidance to install the rootfs`() {
        val prompt = buildWorkspaceReminder(workspace(WorkspaceShellStatus.DISABLED), hasAnyWorkspace = true)
        requireNotNull(prompt)
        assertTrue(prompt.contains("<workspace-setup>"))
        // must NOT masquerade as the tools-live block
        assertFalse(prompt.contains("<workspace>"))
        assertTrue(prompt.contains("install its rootfs"))
        assertTrue(prompt.contains(WorkspaceShellStatus.DISABLED.name))
    }

    @Test
    fun `bound but INSTALLING tells the user to wait`() {
        val prompt = buildWorkspaceReminder(workspace(WorkspaceShellStatus.INSTALLING), hasAnyWorkspace = true)
        requireNotNull(prompt)
        assertTrue(prompt.contains("<workspace-setup>"))
        assertTrue(prompt.contains("installing"))
    }

    @Test
    fun `bound but BROKEN tells the user to reinstall or repair`() {
        val prompt = buildWorkspaceReminder(workspace(WorkspaceShellStatus.BROKEN), hasAnyWorkspace = true)
        requireNotNull(prompt)
        assertTrue(prompt.contains("<workspace-setup>"))
        assertTrue(prompt.contains("broken"))
    }

    @Test
    fun `unbound but workspaces exist yields binding guidance`() {
        val prompt = buildWorkspaceReminder(workspace = null, hasAnyWorkspace = true)
        requireNotNull(prompt)
        assertTrue(prompt.contains("<workspace-setup>"))
        assertFalse(prompt.contains("<workspace>"))
        assertTrue(prompt.contains("+ button"))
    }

    @Test
    fun `no workspace at all injects nothing`() {
        val prompt = buildWorkspaceReminder(workspace = null, hasAnyWorkspace = false)
        assertNull(prompt)
    }

    // ---- 注入位置（injectWorkspaceContext）：不改写 system，插在最后一条 user 之前 ----

    private fun userMessage(text: String) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun systemMessage(text: String) =
        UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(text)))

    private fun textOf(message: UIMessage) =
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `injects before the last user message without touching system`() {
        val messages = listOf(systemMessage("SYS"), userMessage("first"), userMessage("latest"))
        val result = injectWorkspaceContext(messages, "<workspace>ctx</workspace>")
        assertEquals(4, result.size)
        // system 消息原样保留（未被改写、未被打上合成标记）
        assertEquals("SYS", textOf(result[0]))
        assertFalse(result[0].isSynthetic)
        assertEquals("first", textOf(result[1]))
        // 注入物紧邻最后一条 user 之前
        assertTrue(result[2].isSynthetic)
        assertEquals("<workspace>ctx</workspace>", textOf(result[2]))
        assertEquals("latest", textOf(result[3]))
    }

    @Test
    fun `appends to the end when there is no user message`() {
        val result = injectWorkspaceContext(listOf(systemMessage("SYS")), "ctx")
        assertEquals(2, result.size)
        assertEquals("SYS", textOf(result[0]))
        assertEquals("ctx", textOf(result[1]))
        assertTrue(result[1].isSynthetic)
    }

    @Test
    fun `next turn injects again right before the newest user message`() {
        val messages = listOf(systemMessage("SYS"), userMessage("q1"), userMessage("q2"))
        val result = injectWorkspaceContext(messages, "ctx-v2")
        assertEquals(4, result.size)
        assertEquals(1, result.count { it.isSynthetic })
        assertTrue(result[2].isSynthetic)
        assertEquals("ctx-v2", textOf(result[2]))
        assertEquals("q2", textOf(result[3]))
    }

    @Test
    fun `remote SSH workspace READY prompt includes background task guidance and path boundary notice`() {
        val sshWs = WorkspaceEntity(
            id = "ssh-1",
            name = "prod-box",
            root = "ssh-1",
            type = me.rerere.workspace.WorkspaceType.SSH.name,
            sshConfig = """{"host":"203.0.113.2","port":22,"username":"ubuntu","remoteDir":"/home/ubuntu/app"}""",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 0L,
            updatedAt = 0L,
        )
        val prompt = buildWorkspaceReminder(
            workspace = sshWs,
            hasAnyWorkspace = true,
            shellPath = "/bin/bash",
            layout = me.rerere.workspace.WorkspaceLayout("/home/ubuntu/app", listOf("/home/ubuntu/app", "/tmp")),
        )
        requireNotNull(prompt)
        assertTrue(prompt.contains("/home/ubuntu/app"))
        // 远程区的后台任务已可用：断言新指导（判完成看 status/exitCode，全文读 log_path）
        assertTrue(prompt.contains("workspace_run_background"))
        assertTrue(prompt.contains("status: exited"))
        assertTrue(prompt.contains("log_path"))
        assertTrue(prompt.contains("do NOT exist on the remote host"))
        assertTrue(prompt.contains("diff_files"))
        assertTrue(prompt.contains("workspace_delete_file"))
        assertTrue(prompt.contains("find /home/ubuntu/app -name '*.kt'"))
    }

    @Test
    fun `remote SSH workspace DISABLED prompt guides user to verify SSH connection instead of rootfs`() {
        val sshWs = WorkspaceEntity(
            id = "ssh-2",
            name = "staging-box",
            root = "ssh-2",
            type = me.rerere.workspace.WorkspaceType.SSH.name,
            sshConfig = """{"host":"203.0.113.3","port":22,"username":"ubuntu","remoteDir":"/home/ubuntu"}""",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 0L,
            updatedAt = 0L,
        )
        val prompt = buildWorkspaceReminder(workspace = sshWs, hasAnyWorkspace = true)
        requireNotNull(prompt)
        assertTrue(prompt.contains("<workspace-setup>"))
        assertTrue(prompt.contains("remote SSH workspace"))
    }

    @Test
    fun `local and remote workspace prompts include complete tool guidance`() {
        val localWs = me.rerere.rikkahub.data.db.entity.WorkspaceEntity(
            id = "w-local",
            name = "local",
            root = "r",
            type = me.rerere.workspace.WorkspaceType.LOCAL.name,
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 0L,
            updatedAt = 0L,
        )
        val localPrompt = buildWorkspaceReminder(workspace = localWs, hasAnyWorkspace = true)!!
        assertTrue(localPrompt.contains("workspace_apply_edits"))
        assertTrue(localPrompt.contains("workspace_search_code"))

        val sshWs = me.rerere.rikkahub.data.db.entity.WorkspaceEntity(
            id = "w-ssh",
            name = "ssh",
            root = "r2",
            type = me.rerere.workspace.WorkspaceType.SSH.name,
            sshConfig = """{"host":"203.0.113.3","port":22,"username":"ubuntu","remoteDir":"/home/ubuntu"}""",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 0L,
            updatedAt = 0L,
        )
        val remotePrompt = buildWorkspaceReminder(workspace = sshWs, hasAnyWorkspace = true)!!
        assertTrue(remotePrompt.contains("ssh_upload"))
        assertTrue(remotePrompt.contains("skill_get_content"))
        assertTrue(remotePrompt.contains("/upload/"))
    }

    private fun sandboxWorkspace(allowPublic: Boolean) = WorkspaceEntity(
        id = "sb-1",
        name = "cloud-box",
        root = "sb-1",
        type = me.rerere.workspace.WorkspaceType.SANDBOX.name,
        sandboxConfig = me.rerere.workspace.sandbox.SandboxConfig(
            providerType = me.rerere.workspace.sandbox.SandboxProviderType.E2B,
            allowPublicTraffic = allowPublic,
            apiKeyRef = "\$\$SANDBOX_KEY",
            declaredPorts = listOf(8000),
        ).encode(),
        sandboxId = "abc123",
        shellStatus = WorkspaceShellStatus.READY.name,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `sandbox prompt with public on explains SANDBOX_HOST link form`() {
        val prompt = buildWorkspaceReminder(
            workspace = sandboxWorkspace(allowPublic = true),
            hasAnyWorkspace = true,
        )
        requireNotNull(prompt)
        assertTrue(prompt.contains("sandbox type: E2B"))
        assertTrue(prompt.contains("SANDBOX_HOST"))
        assertTrue(prompt.contains("https://<port>-\$SANDBOX_HOST"))
        assertTrue(prompt.contains("Anyone with the link"))
        assertTrue(prompt.contains("billed by running time"))
        assertTrue(prompt.contains("Declared public ports: 8000"))
        assertTrue(prompt.contains("nothing is re-run automatically"))
        assertTrue(prompt.contains("diff_files"))
        assertTrue(prompt.contains("workspace_delete_file"))
        assertTrue(prompt.contains("workspace_move_file"))
        assertTrue(prompt.contains("workspace_copy_file"))
        assertTrue(prompt.contains("-name '*.kt' -print"))
    }

    @Test
    fun `sandbox prompt with public off states no public address`() {
        val prompt = buildWorkspaceReminder(
            workspace = sandboxWorkspace(allowPublic = false),
            hasAnyWorkspace = true,
        )
        requireNotNull(prompt)
        assertTrue(prompt.contains("Public port access is OFF"))
        assertTrue(prompt.contains("no public address"))
        assertTrue(prompt.contains("Do not invent"))
        assertFalse(prompt.contains("Declared public ports"))
    }

    @Test
    fun `bound workspaces intro carries sandbox type and public state`() {
        val main = workspace(WorkspaceShellStatus.READY, "main")
        val prompt = buildWorkspaceReminder(
            workspace = main,
            hasAnyWorkspace = true,
            extraWorkspaces = listOf(sandboxWorkspace(allowPublic = true)),
        )
        requireNotNull(prompt)
        assertTrue(prompt.contains("sandbox/E2B, public port access ON"))
    }

    // ---- 文件链接写法（fileLinksLine）：和界面实际能打开的范围一致 ----

    @Test
    fun `file links are only offered where the app can open them`() {
        val local = fileLinksLine("/workspace", canOpen = true, showsImages = true)
        assertTrue(local.contains("](/workspace/report.html)"))
        assertTrue(local.contains("![description](/workspace/chart.png)"))

        val remote = fileLinksLine("/home/user", canOpen = true, showsImages = false)
        assertTrue(remote.contains("](/home/user/report.html)"))
        assertFalse(remote.contains("!["))

        val notOpenable = fileLinksLine("/home/user", canOpen = false, showsImages = false)
        assertFalse(notOpenable.contains("]("))
        assertTrue(notOpenable.contains("plain text"))
    }

    @Test
    fun `main workspace prompts teach file links and bound intro limits them to main`() {
        val localPrompt = buildWorkspaceReminder(
            workspace = workspace(WorkspaceShellStatus.READY, "main"),
            hasAnyWorkspace = true,
            extraWorkspaces = listOf(workspace(WorkspaceShellStatus.READY, "extra")),
        )!!
        // 主工作区（本地）：链接 + 内嵌图片写法
        assertTrue(localPrompt.contains("](/workspace/report.html)"))
        assertTrue(localPrompt.contains("![description](/workspace/chart.png)"))
        // 其他绑定工作区：只写路径、不写链接
        assertTrue(localPrompt.contains("only looked up in the main workspace"))
        assertTrue(localPrompt.contains("mention the file path as plain text"))
    }

    @Test
    fun `ssh main workspace prompt links files without inline images`() {
        val sshWs = WorkspaceEntity(
            id = "w-ssh-link",
            name = "ssh",
            root = "r-link",
            type = me.rerere.workspace.WorkspaceType.SSH.name,
            sshConfig = """{"host":"203.0.113.3","port":22,"username":"ubuntu","remoteDir":"/home/ubuntu"}""",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 0L,
            updatedAt = 0L,
        )
        val prompt = buildWorkspaceReminder(workspace = sshWs, hasAnyWorkspace = true)!!
        assertTrue(prompt.contains("](/home/ubuntu/report.html)"))
        assertFalse(prompt.contains("![description]"))
    }
}
