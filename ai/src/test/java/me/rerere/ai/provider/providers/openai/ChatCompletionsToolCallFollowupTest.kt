package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 工具调用分片畸形跳过单个，空名不产出幽灵调用，对象 arguments 编码保真。 */
class ChatCompletionsToolCallFollowupTest {

    private fun tools(json: String): List<UIMessagePart.Tool> =
        parseMessage(Json.parseToJsonElement(json) as JsonObject)
            .parts.filterIsInstance<UIMessagePart.Tool>()

    @Test
    fun `non object tool call entry is skipped`() {
        val parsed = tools(
            """{"role":"assistant","content":"","tool_calls":[123,{"id":"c1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}"""
        )
        assertEquals(1, parsed.size)
        assertEquals("lookup", parsed[0].toolName)
    }

    @Test
    fun `numeric or missing name is skipped`() {
        val parsed = tools(
            """{"role":"assistant","content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":123,"arguments":"{}"}},{"id":"c2","type":"function","function":{"arguments":"{}"}}]}"""
        )
        assertTrue(parsed.isEmpty())
    }

    @Test
    fun `object arguments are encoded not dropped`() {
        val parsed = tools(
            """{"role":"assistant","content":"","tool_calls":[{"id":"c1","type":"function","function":{"name":"lookup","arguments":{"q":"x"}}}]}"""
        )
        assertEquals(1, parsed.size)
        assertEquals("""{"q":"x"}""", parsed[0].input)
    }

    @Test
    fun `non scalar type and id do not throw`() {
        val parsed = tools(
            """{"role":"assistant","content":"","tool_calls":[{"id":{},"type":[],"function":{"name":"lookup","arguments":"{}"}}]}"""
        )
        assertEquals(1, parsed.size)
        assertEquals("", parsed[0].toolCallId)
    }
}
