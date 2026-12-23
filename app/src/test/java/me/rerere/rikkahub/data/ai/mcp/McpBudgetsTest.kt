package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class McpBudgetsTest {

    @Test
    fun `truncateUtf8 keeps short text untouched`() {
        val bounded = truncateUtf8("hello", 16)
        assertFalse(bounded.truncated)
        assertEquals("hello", bounded.text)
        assertEquals(5L, bounded.originalBytes)
        assertEquals("hello", bounded.withTruncationMarker(16))
    }

    @Test
    fun `truncateUtf8 cuts on code point boundary and marks sizes`() {
        // Each CJK char is 3 UTF-8 bytes; a 7-byte budget fits two.
        val bounded = truncateUtf8("abcdef" + "\u4e2d\u6587\u4e2d\u6587", 9)
        assertTrue(bounded.truncated)
        assertEquals(18L, bounded.originalBytes)
        assertEquals(9L, bounded.shownBytes)
        assertTrue(bounded.withTruncationMarker(9).contains("original_bytes=18"))
        assertTrue(bounded.withTruncationMarker(9).contains("shown_bytes=9"))
    }

    @Test
    fun `truncateUtf8 does not split a surrogate pair`() {
        val bounded = truncateUtf8("a\uD83D\uDE00b", 3)
        assertTrue(bounded.truncated)
        assertEquals("a", bounded.text)
        assertEquals(1L, bounded.shownBytes)
    }

    @Test
    fun `result text is truncated per block and in total with markers`() {
        val budget = McpResultBudget(maxBlocks = 8, maxTextBytes = 10, maxBlockTextBytes = 6)
        val result = sanitizeCallToolResult(
            CallToolResult(
                content = listOf(
                    TextContent("0123456789"),
                    TextContent("0123456789"),
                    TextContent("0123456789"),
                ),
            ),
            budget,
        )
        val texts = result.content.filterIsInstance<TextContent>().map { it.text }
        assertEquals(3, texts.size)
        assertTrue(texts[0].startsWith("012345"))
        assertTrue(texts[0].contains("[truncated: original_bytes=10 shown_bytes=6"))
        // Total budget spent after 6 + 4 bytes; the rest is marker only.
        assertTrue(texts[1].startsWith("0123"))
        assertTrue(texts[2].contains("shown_bytes=0"))
    }

    @Test
    fun `excess result blocks are dropped with an explicit marker`() {
        val budget = McpResultBudget(maxBlocks = 2)
        val result = sanitizeCallToolResult(
            CallToolResult(content = List(5) { TextContent("block $it") }),
            budget,
        )
        assertEquals(3, result.content.size)
        val last = (result.content.last() as TextContent).text
        assertTrue(last.contains("3 content block(s) omitted"))
    }

    @Test
    fun `oversized image is replaced before decoding and isError is preserved`() {
        val budget = McpResultBudget(maxImageBytes = 30, maxTotalImageBytes = 30)
        val result = sanitizeCallToolResult(
            CallToolResult(
                content = listOf(ImageContent(data = "A".repeat(400), mimeType = "image/png")),
                isError = true,
            ),
            budget,
        )
        assertEquals(true, result.isError)
        val text = (result.content.single() as TextContent).text
        assertTrue(text.contains("image content omitted"))
        assertTrue(text.contains("base64_chars=400"))
    }

    @Test
    fun `image within budget passes through untouched`() {
        val image = ImageContent(data = "aGVsbG8=", mimeType = "image/png")
        val result = sanitizeCallToolResult(CallToolResult(content = listOf(image)))
        assertEquals(image, result.content.single())
    }

    @Test
    fun `oversized structured content is replaced by a truncation marker`() {
        val budget = McpResultBudget(maxStructuredContentBytes = 32)
        val result = sanitizeCallToolResult(
            CallToolResult(
                content = emptyList(),
                structuredContent = buildJsonObject { put("payload", "x".repeat(200)) },
            ),
            budget,
        )
        val structured = result.structuredContent ?: error("structured content missing")
        assertEquals(JsonPrimitive(true), structured["truncated"])
        assertTrue(structured.toString().contains("original_bytes"))
    }

    private fun serverTool(
        name: String,
        description: String? = null,
        properties: JsonObject = JsonObject(emptyMap()),
    ) = Tool(
        name = name,
        description = description,
        inputSchema = ToolSchema(properties = properties, required = emptyList()),
    )

    @Test
    fun `tool list budget caps count and drops unusable names`() {
        val budget = McpToolListBudget(maxTools = 2, maxNameChars = 8)
        val sanitized = sanitizeServerTools(
            listOf(
                serverTool("one"),
                serverTool("one"),
                serverTool(""),
                serverTool("a-very-long-tool-name"),
                serverTool("two"),
                serverTool("three"),
            ),
            budget,
        )
        assertEquals(listOf("one", "two"), sanitized.tools.map { it.name })
        assertEquals(4, sanitized.droppedCount)
    }

    @Test
    fun `tool description truncation and schema omission are marked`() {
        val budget = McpToolListBudget(maxDescriptionBytes = 8, maxSchemaBytes = 64)
        val bigSchema = buildJsonObject {
            put("blob", buildJsonObject { put("description", "x".repeat(200)) })
        }
        val sanitized = sanitizeServerTools(
            listOf(serverTool("big", description = "0123456789abcdef", properties = bigSchema)),
            budget,
        )
        val tool = sanitized.tools.single()
        assertEquals(1, sanitized.truncatedDescriptionCount)
        assertEquals(1, sanitized.omittedSchemaCount)
        assertTrue(tool.description?.contains("[truncated:") == true)
        assertTrue(tool.description?.contains("input schema omitted") == true)
        assertEquals(JsonObject(emptyMap()), tool.inputSchema.properties)
    }

    @Test
    fun `mergeTools applies the budget and keeps user switches`() {
        val stored = listOf(McpTool(name = "search", enable = false, needsApproval = false))
        val merged = mergeTools(
            stored,
            listOf(serverTool("search", description = "x".repeat(20_000))),
        )
        assertEquals(1, merged.size)
        assertFalse(merged[0].enable)
        assertFalse(merged[0].needsApproval)
        assertTrue(merged[0].description?.contains("[truncated:") == true)
    }

    @Test
    fun `stored tool over the model budget is bounded with a marker`() {
        val stored = McpTool(name = "legacy", description = "x".repeat(20_000))
        val bounded = stored.withinModelBudget()
        assertTrue(bounded.description?.contains("[truncated:") == true)
        assertTrue((bounded.description?.length ?: 0) < 20_000)
    }

    @Test
    fun `deeply nested schema is truncated at the depth limit instead of overflowing`() {
        var nested: JsonObject = buildJsonObject { put("type", "string") }
        repeat(200) {
            val inner = nested
            nested = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { put("child", inner) })
            }
        }
        val schema = ToolSchema(
            properties = buildJsonObject { put("root", nested) },
            required = emptyList(),
        ).toSchema()
        assertTrue(schema.toString().contains("schema truncated at depth limit"))
    }

    @Test
    fun `call gate queues then reports busy instead of dropping silently`() = runBlocking {
        val gate = McpCallGate(maxConcurrent = 1, maxQueued = 1, queueTimeoutMs = 150)
        val running = async {
            gate.withPermit(onBusy = { "busy" }) {
                delay(600)
                "done"
            }
        }
        delay(50)
        // One waiter may queue; it times out and gets the busy result.
        val queued = async { gate.withPermit(onBusy = { "busy" }) { "ran" } }
        delay(50)
        // Queue is full now: immediate busy, no silent drop.
        val overflow = gate.withPermit(onBusy = { "busy" }) { "ran" }
        assertEquals("busy", overflow)
        assertEquals("busy", queued.await())
        assertEquals("done", running.await())
        // Permit is released afterwards.
        assertEquals("ran", gate.withPermit(onBusy = { "busy" }) { "ran" })
    }

    @Test
    fun `call gate admits up to the concurrency limit`() = runBlocking {
        val gate = McpCallGate(maxConcurrent = 2, maxQueued = 4, queueTimeoutMs = 2_000)
        val concurrent = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val jobs = List(4) {
            async {
                gate.withPermit(onBusy = { "busy" }) {
                    val now = concurrent.incrementAndGet()
                    peak.updateAndGet { old -> maxOf(old, now) }
                    delay(120)
                    concurrent.decrementAndGet()
                    "done"
                }
            }
        }
        assertEquals(List(4) { "done" }, jobs.map { it.await() })
        assertEquals(2, peak.get())
    }
}
