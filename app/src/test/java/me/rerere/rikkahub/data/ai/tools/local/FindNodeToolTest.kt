package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FindNodeToolTest {

    @Test
    fun `find_node rejects bad by value`() {
        val tool = findNodeTool()
        val result = execTool(tool, """{"by":"class","value":"FooView"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `find_node rejects missing value`() {
        val tool = findNodeTool()
        val result = execTool(tool, """{"by":"text"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `find_node hits service-not-active when offline`() {
        val tool = findNodeTool()
        val result = execTool(tool, """{"by":"text","value":"OK"}""")
        assertTrue(
            "expected service-not-active envelope, got: $result",
            result.contains("AccessibilityService not active")
        )
    }

    @Test
    fun `parseSelector returns an empty triple for malformed non-object input`() {
        val empty = Triple<String?, String?, String?>(null, null, null)
        assertEquals(empty, parseSelector(Json.parseToJsonElement("\"text\"")))
        assertEquals(empty, parseSelector(Json.parseToJsonElement("[]")))
        assertEquals(empty, parseSelector(Json.parseToJsonElement("null")))
        assertEquals(empty, parseSelector(Json.parseToJsonElement("42")))
        assertEquals(
            empty,
            parseSelector(Json.parseToJsonElement("""{"by":{},"value":[],"package_name":null}""")),
        )
        assertEquals(empty, parseSelector(Json.parseToJsonElement("{}")))
    }

    @Test
    fun `parseSelector reads by value and package name`() {
        assertEquals(
            Triple("text", "OK", "com.example.app"),
            parseSelector(
                Json.parseToJsonElement(
                    """{"by":"text","value":"OK","package_name":"com.example.app"}""",
                ),
            ),
        )
        assertEquals(
            Triple<String?, String?, String?>("text", "OK", null),
            parseSelector(Json.parseToJsonElement("""{"by":"text","value":"OK"}""")),
        )
    }

    @Test
    fun `click_node rejects negative nth`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{"by":"text","value":"OK","nth":-1}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node rejects bad by`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{"by":"id","value":"x"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node rejects a missing selector`() {
        val tool = clickNodeTool()
        // node_id is no longer part of click_node's schema: an unknown key leaves the required
        // (by, value) selector missing, which must surface as an error envelope.
        val result = execTool(tool, """{"node_id":"garbage"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node with neither node_id nor selector errors`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node with a valid selector but offline service returns not-active`() {
        // click_node takes a (by, value) selector; node ids are no longer part of its schema.
        val tool = clickNodeTool()
        val result = execTool(tool, """{"by":"text","value":"OK"}""")
        assertTrue(
            "expected service-not-active envelope, got: $result",
            result.contains("AccessibilityService not active")
        )
    }

    @Test
    fun `set_text rejects malformed node_id`() {
        val tool = setTextTool()
        val result = execTool(tool, """{"node_id":"1:0","text":"hi"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }
}
