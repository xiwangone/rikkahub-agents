package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stream decoding of `redacted_thinking` blocks: the encrypted `data` blob
 * must survive the round-trip in the reasoning part's metadata, so the next
 * request can replay it as a `redacted_thinking` block.
 */
class ClaudeStreamDecoderRedactedTest {
    @Test
    fun `redacted thinking block keeps its data in reasoning metadata`() {
        val decoder = ClaudeStreamDecoder()
        val chunks = listOf(
            SseEvent(
                event = "content_block_start",
                data = """{"type":"content_block_start","index":0,"content_block":{"type":"redacted_thinking","data":"enc-blob"}}""",
            ),
            SseEvent(
                event = "content_block_stop",
                data = """{"type":"content_block_stop","index":0}""",
            ),
            SseEvent(
                event = "content_block_start",
                data = """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            ),
            SseEvent(
                event = "content_block_delta",
                data = """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Hello"}}""",
            ),
            SseEvent(
                event = "content_block_stop",
                data = """{"type":"content_block_stop","index":1}""",
            ),
        ).flatMap { decoder.accept(it).chunks }

        val start = chunks.filterIsInstance<StreamChunk.ReasoningStart>().single()
        assertEquals(
            "enc-blob",
            start.metadata?.get("redacted_data")?.jsonPrimitive?.content,
        )
        val end = chunks.filterIsInstance<StreamChunk.ReasoningEnd>().single()
        assertEquals(
            "enc-blob",
            end.metadata?.get("redacted_data")?.jsonPrimitive?.content,
        )
        // The stream continues normally after the redacted block.
        assertEquals(
            "Hello",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
    }

    @Test
    fun `signed thinking block still carries its signature`() {
        val decoder = ClaudeStreamDecoder()
        val chunks = listOf(
            SseEvent(
                event = "content_block_start",
                data = """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":"sig-1"}}""",
            ),
            SseEvent(
                event = "content_block_delta",
                data = """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Let me think"}}""",
            ),
            SseEvent(
                event = "content_block_stop",
                data = """{"type":"content_block_stop","index":0}""",
            ),
        ).flatMap { decoder.accept(it).chunks }

        val start = chunks.filterIsInstance<StreamChunk.ReasoningStart>().single()
        assertEquals("sig-1", start.metadata?.get("signature")?.jsonPrimitive?.content)
        assertEquals(
            "Let me think",
            chunks.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text },
        )
        assertTrue(chunks.filterIsInstance<StreamChunk.ReasoningEnd>().size == 1)
    }
}
