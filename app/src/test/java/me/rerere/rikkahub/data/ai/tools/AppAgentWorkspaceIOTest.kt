package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [AppAgentWorkspaceIO] 写/读/列同区回归: writeText/readText 只寻址文件区,
 * listFiles 必须列同一区, 否则 offload/config 写下的文件永远列不到,
 * 用列表判存在也会恒判不存在.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AppAgentWorkspaceIOTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun listFilesSeesFilesWrittenByWriteText() = runBlocking {
        val context: Application = RuntimeEnvironment.getApplication()
        val harness = newTestWorkspaceRepository(
            tempFolder.newFolder("ws-base"),
            listBackedWorkspaceDao(listOf(LOCAL_ENTITY)),
            context,
        )
        try {
            val io = AppAgentWorkspaceIO(LOCAL_ID, harness.repository)
            io.writeText("offloads/note.md", "offload body", false)
            io.writeText("config/settings.json", """{"ui.lang":"zh"}""", false)

            val offloads = io.listFiles("offloads/")
            assertTrue(
                "listFiles must see the file writeText wrote, got: $offloads",
                offloads.any { it.path == "offloads/note.md" },
            )
            val config = io.listFiles("config")
            assertTrue(
                "listFiles must see config/settings.json, got: $config",
                config.any { it.path == "config/settings.json" },
            )
            assertEquals("offload body", io.readText("offloads/note.md"))
        } finally {
            harness.close()
        }
    }

    private companion object {
        const val LOCAL_ID = "local-id"
        val LOCAL_ENTITY = WorkspaceEntity(
            id = LOCAL_ID,
            name = "Local",
            root = "default",
            createdAt = 1,
            updatedAt = 1,
        )
    }
}
