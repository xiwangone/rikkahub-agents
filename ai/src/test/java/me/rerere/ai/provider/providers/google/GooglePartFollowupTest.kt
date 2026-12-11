package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 畸形分片降级：JsonNull 不读作字面 "null"，非标量不抛，数字 name 不产出伪造工具。 */
class GooglePartFollowupTest {

    private fun part(json: String): UIMessagePart? =
        parseMessagePart(Json.parseToJsonElement(json) as JsonObject)

    @Test
    fun `null text degrades to empty text not literal null`() {
        val parsed = part("""{"text":null}""") as UIMessagePart.Text
        assertEquals("", parsed.text)
    }

    @Test
    fun `numeric text degrades to empty text`() {
        val parsed = part("""{"text":123}""") as UIMessagePart.Text
        assertEquals("", parsed.text)
    }

    @Test
    fun `non scalar thought and signature do not throw`() {
        val parsed = part("""{"text":"hi","thought":[],"thoughtSignature":{}}""")
            as UIMessagePart.Text
        assertEquals("hi", parsed.text)
        assertNull(parsed.metadata)
    }

    @Test
    fun `numeric function call name is skipped`() {
        assertNull(part("""{"functionCall":{"name":123,"args":{}}}"""))
    }

    @Test
    fun `numeric function call id falls back to generated id`() {
        val parsed = part("""{"functionCall":{"name":"lookup","id":123,"args":{}}}""")
            as UIMessagePart.Tool
        assertEquals("lookup", parsed.toolName)
        assertTrue(parsed.toolCallId.isNotBlank())
        assertTrue(parsed.toolCallId != "123")
    }

    @Test
    fun `inline data without data is skipped`() {
        assertNull(part("""{"inlineData":{"mimeType":"image/png","data":null}}"""))
    }

    @Test
    fun `null thought signature part yields plain empty text`() {
        val parsed = part("""{"thoughtSignature":null}""") as UIMessagePart.Text
        assertEquals("", parsed.text)
        assertNull(parsed.metadata)
    }
}
