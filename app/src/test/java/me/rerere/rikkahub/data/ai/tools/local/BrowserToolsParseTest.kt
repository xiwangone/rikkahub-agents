package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Argument and result parsing for the browser tools, fed with model-supplied shapes. */
class BrowserToolsParseTest {

    @Test
    fun `parseFullArg returns false for malformed non-object input`() {
        assertFalse(parseFullArg(JsonNull))
        assertFalse(parseFullArg(JsonPrimitive(true)))
        assertFalse(parseFullArg(JsonPrimitive("full")))
        assertFalse(parseFullArg(buildJsonArray { }))
        assertFalse(parseFullArg(Json.parseToJsonElement("\"full\"")))
    }

    @Test
    fun `parseFullArg reads the full flag and defaults to false`() {
        assertTrue(parseFullArg(buildJsonObject { put("full", true) }))
        assertFalse(parseFullArg(buildJsonObject { put("full", false) }))
        assertFalse(parseFullArg(buildJsonObject { }))
        assertFalse(parseFullArg(buildJsonObject { put("full", "yes") }))
        assertFalse(parseFullArg(buildJsonObject { put("full", 1) }))
        assertFalse(parseFullArg(buildJsonObject { put("full", buildJsonObject { }) }))
    }

    @Test
    fun `parseJsResult returns an error envelope for malformed input`() {
        assertEquals("js_no_result", errorOf(parseJsResult(null)))
        assertEquals("js_parse_failed", errorOf(parseJsResult("")))
        assertEquals("js_parse_failed", errorOf(parseJsResult("not json")))
        assertEquals("js_parse_failed", errorOf(parseJsResult("\"not json\"")))
        assertEquals("js_parse_failed", errorOf(parseJsResult("\"[1,2]\"")))
        assertEquals("js_parse_failed", errorOf(parseJsResult("123")))
        assertEquals("js_parse_failed", errorOf(parseJsResult("null")))
    }

    @Test
    fun `parseJsResult unwraps a quoted json object`() {
        val quoted = parseJsResult("\"{\\\"ok\\\":true}\"")
        assertEquals("true", quoted["ok"]?.jsonPrimitive?.contentOrNull)
        val direct = parseJsResult("{\"ok\":true}")
        assertEquals("true", direct["ok"]?.jsonPrimitive?.contentOrNull)
    }

    private fun errorOf(result: JsonObject): String? =
        result["data"]?.jsonObject?.get("error")?.jsonPrimitive?.contentOrNull
}
