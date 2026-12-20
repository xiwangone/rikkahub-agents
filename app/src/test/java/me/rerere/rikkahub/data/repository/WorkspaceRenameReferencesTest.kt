package me.rerere.rikkahub.data.repository

import android.app.Application
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.newTestWorkspaceRepository
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * `WorkspaceRepository.renameCredentialReferences` 的批量提交契约：
 * 先算好全量再一次提交，中途失败整批回滚，不留部分已改、部分未改的混杂态。
 * 与 SSH 主机侧同口径（`SshHostRepository.upsertAll`）：单测只钉“一次全量
 * 提交”的调用形状——内存 DAO 用快照模拟 Room 事务语义，真实事务由
 * Room 的 @Transaction 保证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class WorkspaceRenameReferencesTest {

    /** 内存 DAO：记录 upsertAll 调用次数；upsertAll 用快照模拟 Room 事务语义（失败回滚）。 */
    private class CountingWorkspaceDao(entities: List<WorkspaceEntity>) : WorkspaceDAO {
        private val store = entities.toMutableList()
        var upsertAllCalls = 0
        var failOnUpsertId: String? = null
        override fun listFlow(): Flow<List<WorkspaceEntity>> = MutableStateFlow(store.toList())
        override suspend fun getById(id: String): WorkspaceEntity? = store.firstOrNull { it.id == id }
        override suspend fun upsert(workspace: WorkspaceEntity) {
            if (workspace.id == failOnUpsertId) error("synthetic upsert failure for ${workspace.id}")
            store.removeAll { it.id == workspace.id }
            store.add(workspace)
        }
        override suspend fun upsertAll(workspaces: List<WorkspaceEntity>) {
            upsertAllCalls++
            val snapshot = store.toList()
            try {
                super<WorkspaceDAO>.upsertAll(workspaces)
            } catch (e: Throwable) {
                store.clear()
                store.addAll(snapshot)
                throw e
            }
        }
        override suspend fun getAll(): List<WorkspaceEntity> = store.toList()
        override fun getAllSync(): List<WorkspaceEntity> = store.toList()
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setTags(id: String, tags: String, updatedAt: Long) = 0
        override suspend fun deleteById(id: String): Int = if (store.removeAll { it.id == id }) 1 else 0
    }

    private fun sshWorkspace(
        id: String,
        passwordRef: String? = null,
        privateKeyRef: String? = null,
        jumpHost: String? = null,
    ): WorkspaceEntity {
        val settings = SshWorkspaceSettings(
            host = "example.com",
            username = "user",
            remoteDir = "/home/user",
            passwordRef = passwordRef,
            privateKeyRef = privateKeyRef,
            jumpHost = jumpHost,
        )
        return WorkspaceEntity(
            id = id,
            name = id,
            root = id,
            createdAt = 0L,
            updatedAt = 0L,
            type = WorkspaceType.SSH.name,
            sshConfig = JsonInstant.encodeToString(settings),
        )
    }

    private fun localWorkspace(id: String) = WorkspaceEntity(
        id = id,
        name = id,
        root = id,
        createdAt = 0L,
        updatedAt = 0L,
        type = WorkspaceType.LOCAL.name,
        sshConfig = null,
    )

    @Test
    fun `renameCredentialReferences rewrites all workspaces in one batch`() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val dao = CountingWorkspaceDao(
            listOf(
                sshWorkspace("ws-1", passwordRef = "\$\$OLD_NAME"),
                sshWorkspace("ws-2", privateKeyRef = "\$\$OLD_NAME.endpoint"),
                sshWorkspace("ws-3", passwordRef = "\$\$OTHER"),
                localWorkspace("ws-local"),
            ),
        )
        val harness = newTestWorkspaceRepository(
            baseDir = File(context.cacheDir, "ws-rename-refs"),
            dao = dao,
            context = context,
        )
        try {
            val changed = harness.repository.renameCredentialReferences("OLD_NAME", "NEW_NAME")
            assertEquals(2, changed)
            assertEquals(1, dao.upsertAllCalls)
            assertEquals("\$\$NEW_NAME", dao.getAll().first { it.id == "ws-1" }.sshSettings()?.passwordRef)
            assertEquals("\$\$NEW_NAME.endpoint", dao.getAll().first { it.id == "ws-2" }.sshSettings()?.privateKeyRef)
            // 未引用旧名的行原样不动。
            assertEquals("\$\$OTHER", dao.getAll().first { it.id == "ws-3" }.sshSettings()?.passwordRef)
            assertNull(dao.getAll().first { it.id == "ws-local" }.sshConfig)
        } finally {
            runCatching { harness.close() }
        }
    }

    @Test
    fun `renameCredentialReferences failure leaves every workspace unchanged`() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val dao = CountingWorkspaceDao(
            listOf(
                sshWorkspace("ws-1", passwordRef = "\$\$OLD_NAME"),
                sshWorkspace("ws-2", passwordRef = "\$\$OLD_NAME"),
            ),
        )
        dao.failOnUpsertId = "ws-2"
        val harness = newTestWorkspaceRepository(
            baseDir = File(context.cacheDir, "ws-rename-refs-fail"),
            dao = dao,
            context = context,
        )
        try {
            try {
                harness.repository.renameCredentialReferences("OLD_NAME", "NEW_NAME")
                fail("expected renameCredentialReferences to throw when the batch fails")
            } catch (e: IllegalStateException) {
                assertTrue(e.message?.contains("synthetic upsert failure") == true)
            }
            assertEquals(1, dao.upsertAllCalls)
            // 批量提交失败：两台工作区都还是旧引用（逐台 upsert 的旧实现会在此处留 ws-1 已改、ws-2 未改）。
            assertEquals("\$\$OLD_NAME", dao.getAll().first { it.id == "ws-1" }.sshSettings()?.passwordRef)
            assertEquals("\$\$OLD_NAME", dao.getAll().first { it.id == "ws-2" }.sshSettings()?.passwordRef)
        } finally {
            runCatching { harness.close() }
        }
    }

    @Test
    fun `renameJumpHostReferences rewrites only matching ssh workspaces`() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val dao = CountingWorkspaceDao(
            listOf(
                sshWorkspace("ws-1", jumpHost = "bastion-old"),
                sshWorkspace("ws-2", jumpHost = " bastion-old "),
                sshWorkspace("ws-3", jumpHost = "other-host"),
                sshWorkspace("ws-4"),
                localWorkspace("ws-local"),
            ),
        )
        val harness = newTestWorkspaceRepository(
            baseDir = File(context.cacheDir, "ws-rename-jump"),
            dao = dao,
            context = context,
        )
        try {
            val changed = harness.repository.renameJumpHostReferences("bastion-old", "bastion-new")
            assertEquals(2, changed)
            assertEquals(1, dao.upsertAllCalls)
            assertEquals("bastion-new", dao.getAll().first { it.id == "ws-1" }.sshSettings()?.jumpHost)
            assertEquals("bastion-new", dao.getAll().first { it.id == "ws-2" }.sshSettings()?.jumpHost)
            assertEquals("other-host", dao.getAll().first { it.id == "ws-3" }.sshSettings()?.jumpHost)
            assertNull(dao.getAll().first { it.id == "ws-4" }.sshSettings()?.jumpHost)
            assertNull(dao.getAll().first { it.id == "ws-local" }.sshConfig)
            // 同名/空名是无操作，不写库。
            assertEquals(0, harness.repository.renameJumpHostReferences("bastion-new", "bastion-new"))
            assertEquals(0, harness.repository.renameJumpHostReferences("", "bastion-new"))
            assertEquals(1, dao.upsertAllCalls)
        } finally {
            runCatching { harness.close() }
        }
    }
}
