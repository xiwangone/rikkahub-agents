package me.rerere.rikkahub.data.repository

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.preferences.RemoteBackgroundTaskStore
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.ssh.RemoteBackgroundTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * 远程后台任务淘汰清理回归（Robolectric + 真 DataStore + 记录命令的替身后端）：
 * - 超出上限时 list() 淘汰最旧已退出记录，并发一条 rm -rf 清掉它的远端任务目录；
 * - 未超上限时不发清理命令；
 * - 清理 exec 抛错也不阻断 list() 返回（best-effort）。
 *
 * 替身后端照抄仓内惯例（见 WorkspaceApplyEditsAtomicityTest 的注释）：测试依赖里
 * 没有 mock 框架，`SshWorkspaceBackend` 又是具体类、不可覆盖 `executeCommand`，
 * 所以不 fake 它本身——`RemoteBackgroundTasks` 只用 backend 的 `layout` 与
 * `executeCommand`（见 `WorkspaceBackend` 接口），替身用接口委托实现这两个，
 * 其余方法委托给真实 `LocalWorkspaceBackend`。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class RemoteBackgroundTasksTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `list eviction removes the evicted remote task dir with one rm`() = runBlocking {
        val harness = openHarness("ws-eviction")
        val records = (1..17).map { record(harness.workspaceId, "rbg_%02d".format(it), it * 1000L) }
        records.forEach { harness.store.upsert(it) }
        harness.backend.probeStdout = exitedProbeOutput(records)

        val statuses = harness.tasks.list(harness.backend, harness.workspaceId)

        assertEquals(16, statuses.size)
        assertFalse(statuses.any { it.id == "rbg_01" })
        assertNull(harness.store.get(harness.workspaceId, "rbg_01"))
        val rmCommands = harness.backend.commands.filter { it.startsWith("rm -rf") }
        assertEquals(1, rmCommands.size)
        assertTrue(rmCommands.single().contains(".rikkahub-bg/rbg_01"))
        assertFalse(rmCommands.single().contains("rbg_02"))
    }

    @Test
    fun `list within the cap sends no rm`() = runBlocking {
        val harness = openHarness("ws-nocleanup")
        val records = (1..3).map { record(harness.workspaceId, "rbg_%02d".format(it), it * 1000L) }
        records.forEach { harness.store.upsert(it) }
        harness.backend.probeStdout = exitedProbeOutput(records)

        val statuses = harness.tasks.list(harness.backend, harness.workspaceId)

        assertEquals(3, statuses.size)
        assertTrue(harness.backend.commands.none { it.startsWith("rm -rf") })
    }

    @Test
    fun `list still returns kept statuses when eviction cleanup fails`() = runBlocking {
        val harness = openHarness("ws-cleanup-fails")
        harness.backend.failCommandsStartingWith = "rm -rf"
        val records = (1..17).map { record(harness.workspaceId, "rbg_%02d".format(it), it * 1000L) }
        records.forEach { harness.store.upsert(it) }
        harness.backend.probeStdout = exitedProbeOutput(records)

        val statuses = harness.tasks.list(harness.backend, harness.workspaceId)

        assertEquals(16, statuses.size)
        assertFalse(statuses.any { it.id == "rbg_01" })
        assertNull(harness.store.get(harness.workspaceId, "rbg_01"))
        assertEquals(1, harness.backend.commands.count { it.startsWith("rm -rf") })
    }

    private class Harness(
        val workspaceId: String,
        val tasks: RemoteBackgroundTasks,
        val backend: RecordingBackend,
        val store: RemoteBackgroundTaskStore,
    )

    private fun openHarness(workspaceId: String): Harness {
        val baseDir = tempFolder.newFolder("ws-base")
        val workspaceDir = File(baseDir, "ws").apply { mkdirs() }
        val context: Application = RuntimeEnvironment.getApplication()
        val store = RemoteBackgroundTaskStore(context)
        val delegate = LocalWorkspaceBackend(WorkspaceManager(baseDir), "default")
        val backend = RecordingBackend(delegate, workspaceDir)
        return Harness(workspaceId, RemoteBackgroundTasks(store), backend, store)
    }

    private fun record(workspaceId: String, id: String, startedAt: Long) = RemoteBackgroundTask(
        id = id,
        workspaceId = workspaceId,
        command = "sleep 60",
        cwd = "",
        pid = 999001,
        logPath = "/remote/ws/.rikkahub-bg/$id/log",
        pidPath = "/remote/ws/.rikkahub-bg/$id/pid",
        exitPath = "/remote/ws/.rikkahub-bg/$id/exit",
        startedAtMillis = startedAt,
    )

    /** 状态探活的 canned 输出：全部已退出、退出码 0。 */
    private fun exitedProbeOutput(records: List<RemoteBackgroundTask>): String = buildString {
        for (record in records) {
            appendLine("__RIKKAHUB_BG_TASK_BEGIN__ ${record.id}")
            appendLine("BG_STATUS=EXITED")
            appendLine("BG_EXITCODE=0")
            appendLine("BG_LOGSIZE=0")
            appendLine("__RIKKAHUB_BG_LOG_BEGIN__")
            appendLine("__RIKKAHUB_BG_LOG_END__")
            appendLine("__RIKKAHUB_BG_TASK_END__")
        }
    }

    /**
     * 只记录 `executeCommand` 的替身后端：状态查询返回 canned 探活输出，其余命令
     * 返回空成功；`failCommandsStartingWith` 命中时抛错（模拟 SSH 断了）。
     */
    private class RecordingBackend(
        delegate: WorkspaceBackend,
        workspaceDir: File,
    ) : WorkspaceBackend by delegate {
        override val layout: WorkspaceLayout = WorkspaceLayout(
            workspaceDir = workspaceDir.absolutePath,
            writableRoots = listOf(workspaceDir.absolutePath),
        )

        val commands = mutableListOf<String>()
        var probeStdout: String = ""
        var failCommandsStartingWith: String? = null

        override fun executeCommand(
            command: String,
            cwd: String,
            timeoutMillis: Long,
            stdin: ByteArray?,
            env: Map<String, String>,
        ): WorkspaceCommandResult {
            commands += command
            if (failCommandsStartingWith != null && command.startsWith(failCommandsStartingWith!!)) {
                throw IllegalStateException("fake backend failure for: $command")
            }
            return WorkspaceCommandResult(
                exitCode = 0,
                stdout = if (command.contains("__RIKKAHUB_BG_TASK_BEGIN__")) probeStdout else "",
                stderr = "",
                timedOut = false,
                truncated = false,
            )
        }
    }
}
