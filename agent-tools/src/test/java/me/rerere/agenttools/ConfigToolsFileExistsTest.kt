package me.rerere.agenttools

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.log.AppLogger
import me.rerere.workspace.WorkspaceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ConfigStore.fileExists 的 fail-closed 语义: 列表失败时按存在处理,
 * 调用方抛错拒绝覆盖, 不把读不出来的已有配置误判成不存在.
 * 父目录本身不存在是唯一例外 (首次使用), 仍按不存在处理.
 */
class ConfigToolsFileExistsTest {

    @Before
    fun setUp() {
        // 未注入 sink 时 AppLogger 退回 android.util.Log stub, 单测里先装空 sink.
        AppLogger.install(
            object : AppLogger.Sink {
                override fun d(tag: String, message: String) = Unit
                override fun i(tag: String, message: String) = Unit
                override fun w(tag: String, message: String) = Unit
                override fun w(tag: String, message: String, tr: Throwable?) = Unit
                override fun e(tag: String, message: String) = Unit
                override fun e(tag: String, message: String, tr: Throwable?) = Unit
            },
        )
    }

    /** 可注入读/列失败的内存 [AgentWorkspaceIO] fake. */
    private class FailingIO : AgentWorkspaceIO {
        val files = mutableMapOf<String, String>()
        val failReadPaths = mutableSetOf<String>()
        var listError: Throwable? = null

        override suspend fun writeText(path: String, text: String, overwrite: Boolean) {
            files[path] = text
        }

        override suspend fun readText(path: String): String {
            if (path in failReadPaths) throw IOException("simulated read failure: $path")
            return files[path] ?: error("no such file: $path")
        }

        override suspend fun listFiles(path: String): List<WorkspaceFileEntry> {
            listError?.let { throw it }
            return files.keys.filter { it.startsWith(path) }.map {
                WorkspaceFileEntry(it, it.substringAfterLast('/'), false, 0L, 0L)
            }
        }
    }

    private fun execText(tool: me.rerere.ai.core.Tool, argsJson: String): String = runBlocking {
        val parts = tool.execute(Json.parseToJsonElement(argsJson))
        (parts.first { it is UIMessagePart.Text } as UIMessagePart.Text).text
    }

    private fun setTool(io: FailingIO) =
        createConfigTools(io, emptyMap()).first { it.name == "config_set" }

    @Test
    fun `list failure treats unreadable settings as existing and refuses overwrite`() {
        val io = FailingIO()
        val original = """{"ui.lang":"zh","agent.verbosity":3}"""
        io.files["config/settings.json"] = original
        // 模拟 settings.json 超读上限: 读必抛, 列表也失败, 无法核对存在性.
        io.failReadPaths += "config/settings.json"
        io.listError = IOException("simulated list failure")

        assertThrows(IllegalStateException::class.java) {
            execText(setTool(io), """{"key":"agent.theme","value":"\"dark\""}""")
        }
        assertEquals(original, io.files["config/settings.json"])
        assertTrue("backup must not be written on refused overwrite", "config/settings.json.bak" !in io.files)
        assertTrue("audit must not be written on refused overwrite", "config/audit.jsonl" !in io.files)
    }

    @Test
    fun `missing settings with working list is treated as not existing`() {
        val io = FailingIO()

        execText(setTool(io), """{"key":"agent.theme","value":"\"dark\""}""")

        val saved = Json.parseToJsonElement(io.files.getValue("config/settings.json")).jsonObject
        assertEquals("\"dark\"", saved["agent.theme"].toString())
    }

    @Test
    fun `missing config directory on first use is treated as not existing`() {
        val io = FailingIO()
        // 两个后端列缺失目录都抛这个信号; config/ 尚未创建时不能误拦首次写入.
        io.listError = IllegalArgumentException("Path does not exist: config")

        execText(setTool(io), """{"key":"agent.theme","value":"\"dark\""}""")

        val saved = Json.parseToJsonElement(io.files.getValue("config/settings.json")).jsonObject
        assertEquals("\"dark\"", saved["agent.theme"].toString())
    }

    @Test
    fun `list failure treats unreadable audit as existing and refuses to overwrite it`() {
        val io = FailingIO()
        io.files["config/settings.json"] = """{"ui.lang":"zh"}"""
        val originalAudit = """{"id":"1","action":"set","key":"ui.lang"}""" + "\n"
        io.files["config/audit.jsonl"] = originalAudit
        io.failReadPaths += "config/audit.jsonl"
        io.listError = IOException("simulated list failure")

        assertThrows(IllegalStateException::class.java) {
            execText(setTool(io), """{"key":"agent.theme","value":"\"dark\""}""")
        }
        assertEquals(originalAudit, io.files["config/audit.jsonl"])
    }
}
