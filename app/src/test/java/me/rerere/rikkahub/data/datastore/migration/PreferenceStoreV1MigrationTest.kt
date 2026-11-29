package me.rerere.rikkahub.data.datastore.migration

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V1 migration: MCP server `type` values used to be fully qualified class names.
 * They must be rewritten to the short keys the current deserializer expects, and
 * every other field must survive untouched.
 */
class PreferenceStoreV1MigrationTest {
    @Test
    fun `legacy fully qualified transport names are rewritten`() {
        val raw = """
            [
              {"id":"a","type":"me.rerere.rikkahub.data.mcp.McpServerConfig.SseTransportServer"},
              {"id":"b","type":"me.rerere.rikkahub.data.mcp.McpServerConfig.StreamableHTTPServer"}
            ]
        """.trimIndent()

        val out = JsonInstant.parseToJsonElement(migrateMcpServersJson(raw)).jsonArray

        assertEquals(2, out.size)
        assertEquals("sse", out[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("streamable_http", out[1].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `current short names and unknown types are left as they are`() {
        val raw = """[{"id":"a","type":"sse"},{"id":"b","type":"streamable_http"},{"id":"c","type":"unknown_future"}]"""

        val out = JsonInstant.parseToJsonElement(migrateMcpServersJson(raw)).jsonArray

        assertEquals("sse", out[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("streamable_http", out[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("unknown_future", out[2].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `non type fields survive the rewrite`() {
        val raw = """
            [{"id":"a","name":"local tools","enabled":true,"url":"https://example.invalid/sse",
              "type":"me.rerere.rikkahub.data.mcp.McpServerConfig.SseTransportServer",
              "headers":[{"name":"X-Test","value":"1"}]}]
        """.trimIndent()

        val server = JsonInstant.parseToJsonElement(migrateMcpServersJson(raw)).jsonArray.single().jsonObject

        assertEquals("a", server["id"]!!.jsonPrimitive.content)
        assertEquals("local tools", server["name"]!!.jsonPrimitive.content)
        assertEquals(true, server["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("https://example.invalid/sse", server["url"]!!.jsonPrimitive.content)
        assertEquals(1, server["headers"]!!.jsonArray.size)
        assertEquals("X-Test", server["headers"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `empty list stays an empty list`() {
        assertEquals("[]", migrateMcpServersJson("[]"))
    }

    /**
     * A stored value that is not a JSON array can never decode into a server
     * list downstream (the read path is fail-loud and MCP_SERVERS is excluded
     * from quarantine), so the migration resets it to an empty list instead of
     * throwing and crashing startup on every launch. Nothing decodable is lost:
     * a non-array payload holds no server entries.
     */
    @Test
    fun `malformed payload resets to empty list instead of crashing startup`() {
        assertEquals("[]", migrateMcpServersJson("not-json"))
    }

    @Test
    fun `json object instead of array resets to empty list`() {
        assertEquals("[]", migrateMcpServersJson("""{"id":"a"}"""))
    }

    @Test
    fun `string literal payload resets to empty list`() {
        assertEquals("[]", migrateMcpServersJson(""""just a string""""))
    }

    @Test
    fun `number literal payload resets to empty list`() {
        assertEquals("[]", migrateMcpServersJson("123"))
    }

    @Test
    fun `json null payload resets to empty list`() {
        assertEquals("[]", migrateMcpServersJson("null"))
    }

    @Test
    fun `non-object array elements are left untouched`() {
        val raw = """[{"type":"sse","name":"a"}, 42, "x", null]"""
        val out = JsonInstant.parseToJsonElement(migrateMcpServersJson(raw)).jsonArray
        assertEquals(4, out.size)
        assertEquals("sse", out[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("a", out[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals("42", out[1].toString())
        assertEquals("\"x\"", out[2].toString())
        assertTrue(out[3] is JsonNull)
    }

    @Test
    fun `non-string type field does not crash the migration`() {
        val raw = """[{"type":{"nested":true},"name":"a"}]"""
        val out = JsonInstant.parseToJsonElement(migrateMcpServersJson(raw)).jsonArray
        assertEquals(1, out.size)
        assertEquals("a", out[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(true, out[0].jsonObject["type"]!!.jsonObject["nested"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `migration writes version 1`() {
        val migrated = runBlockingMigration { PreferenceStoreV1Migration().migrate(it) }
        assertEquals(1, migrated[me.rerere.rikkahub.data.datastore.SettingsStore.VERSION])
        assertTrue(migrated[me.rerere.rikkahub.data.datastore.SettingsStore.MCP_SERVERS] != null)
    }
}
