package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryToolsTest {

    private val records = (1..5).map { AssistantMemory(id = it, content = "record $it " + "x".repeat(120)) }

    private fun tools(): List<Tool> = buildMemoryTools(
        scopeId = "global",
        onCreation = { content, tier -> AssistantMemory(id = 99, content = content, tier = tier) },
        onUpdate = { id, content, tier -> AssistantMemory(id = id, content = content, tier = tier ?: "core") },
        onDelete = {},
        onSearch = { keyword -> records.filter { it.content.contains(keyword) } },
        onListAll = { records },
    )

    private fun exec(tool: Tool, args: String): String = runBlocking {
        (tool.execute(Json.parseToJsonElement(args)).first() as UIMessagePart.Text).text
    }

    @Test
    fun `list honours limit and reports truncation with a hint`() {
        val out = exec(tools().single { it.name == "memory_tool" }, """{"action":"list","limit":2}""")
        assertTrue(out.contains("\"count\":5"))
        assertTrue(out.contains("\"returned\":2"))
        assertTrue(out.contains("\"truncated\":true"))
        assertTrue(out.contains("\"hint\""))
        // Summaries are truncated, full text needs action=get.
        assertTrue(!out.contains("x".repeat(120)))
    }

    @Test
    fun `missing params return envelope with hint instead of throwing`() {
        val tool = tools().single { it.name == "memory_tool" }
        assertTrue(exec(tool, """{}""").contains("missing_action"))
        assertTrue(exec(tool, """{"action":"create"}""").contains("missing_content"))
        assertTrue(exec(tool, """{"action":"edit","content":"y"}""").contains("missing_id"))
        assertTrue(exec(tool, """{"action":"bogus"}""").contains("unknown_action"))
        assertTrue(exec(tool, """{"action":"bogus"}""").contains("\"hint\""))
    }

    @Test
    fun `search honours limit and hints when nothing matches`() {
        val tool = tools().single { it.name == "memory_search" }
        val limited = exec(tool, """{"keyword":"record","limit":1}""")
        assertTrue(limited.contains("\"count\":5"))
        assertTrue(limited.contains("\"returned\":1"))
        val empty = exec(tool, """{"keyword":"no-such-thing"}""")
        assertTrue(empty.contains("\"returned\":0"))
        assertTrue(empty.contains("\"hint\""))
        assertTrue(exec(tool, """{}""").contains("missing_keyword"))
    }
}
