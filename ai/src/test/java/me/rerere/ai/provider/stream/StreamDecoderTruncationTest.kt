package me.rerere.ai.provider.stream

import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.google.GoogleStreamDecoder
import me.rerere.ai.provider.providers.google.InteractionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A clean EOF without the protocol terminal marker must surface as a truncated
 * Finish on every streaming decoder, and a real terminal marker must not.
 */
class StreamDecoderTruncationTest {

    private fun List<StreamChunk>.finish(): StreamChunk.Finish =
        filterIsInstance<StreamChunk.Finish>().single()

    @Test
    fun `chat completions EOF without done or finish reason is truncated`() {
        val decoder = ChatCompletionsStreamDecoder()
        decoder.accept(SseEvent(data = """{"id":"r1","choices":[{"delta":{"content":"partial"},"finish_reason":null}]}"""))
        val finish = decoder.onClosed().finish()
        assertTrue(finish.truncated)
        assertEquals(null, finish.finishReason)
    }

    @Test
    fun `chat completions done sentinel and finish reason are not truncated`() {
        val doneDecoder = ChatCompletionsStreamDecoder()
        doneDecoder.accept(SseEvent(data = """{"id":"r1","choices":[{"delta":{"content":"hi"},"finish_reason":null}]}"""))
        val doneFinish = doneDecoder.accept(SseEvent(data = "[DONE]")).chunks.finish()
        assertFalse(doneFinish.truncated)
        assertEquals("stop", doneFinish.finishReason)

        val reasonDecoder = ChatCompletionsStreamDecoder()
        reasonDecoder.accept(SseEvent(data = """{"id":"r1","choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}"""))
        val reasonFinish = reasonDecoder.onClosed().finish()
        assertFalse(reasonFinish.truncated)
        assertEquals("stop", reasonFinish.finishReason)
    }

    @Test
    fun `claude EOF without message stop or stop reason is truncated`() {
        val decoder = ClaudeStreamDecoder()
        decoder.accept(SseEvent(
            event = "content_block_start",
            data = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t1","name":"work","input":{}}}""",
        ))
        decoder.accept(SseEvent(
            event = "content_block_delta",
            data = """{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"path\":"}}""",
        ))
        assertTrue(decoder.onClosed().finish().truncated)
    }

    @Test
    fun `claude message stop and stop reason are not truncated`() {
        val stopDecoder = ClaudeStreamDecoder()
        stopDecoder.accept(SseEvent(
            event = "message_delta",
            data = """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
        ))
        val stopFinish = stopDecoder.accept(SseEvent(
            event = "message_stop",
            data = """{"type":"message_stop"}""",
        )).chunks.finish()
        assertFalse(stopFinish.truncated)
        assertEquals("end_turn", stopFinish.finishReason)

        val reasonDecoder = ClaudeStreamDecoder()
        reasonDecoder.accept(SseEvent(
            event = "message_delta",
            data = """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
        ))
        assertFalse(reasonDecoder.onClosed().finish().truncated)
    }

    @Test
    fun `google EOF or done without finish reason is truncated`() {
        val eofDecoder = GoogleStreamDecoder(responseId = "resp-1", model = "model-1")
        eofDecoder.accept(SseEvent(
            data = """{"candidates":[{"content":{"parts":[{"text":"partial"}]}}]}""",
        ))
        assertTrue(eofDecoder.onClosed().finish().truncated)

        val doneDecoder = GoogleStreamDecoder(responseId = "resp-1", model = "model-1")
        doneDecoder.accept(SseEvent(
            data = """{"candidates":[{"content":{"parts":[{"text":"partial"}]}}]}""",
        ))
        assertTrue(doneDecoder.accept(SseEvent(data = "[DONE]")).chunks.finish().truncated)
    }

    @Test
    fun `google finish reason is not truncated`() {
        val decoder = GoogleStreamDecoder(responseId = "resp-1", model = "model-1")
        decoder.accept(SseEvent(
            data = """{"candidates":[{"content":{"parts":[{"text":"hi"}]},"finishReason":"STOP"}]}""",
        ))
        val finish = decoder.onClosed().finish()
        assertFalse(finish.truncated)
        assertEquals("STOP", finish.finishReason)
    }

    @Test
    fun `response api EOF or done without completed event is truncated`() {
        val eofDecoder = ResponseApiStreamDecoder()
        eofDecoder.accept(SseEvent(
            data = """{"type":"response.output_text.delta","item_id":"i1","delta":"partial"}""",
        ))
        assertTrue(eofDecoder.onClosed().finish().truncated)

        val doneDecoder = ResponseApiStreamDecoder()
        assertTrue(doneDecoder.accept(SseEvent(data = "[DONE]")).chunks.finish().truncated)
    }

    @Test
    fun `response api completed event is not truncated`() {
        val decoder = ResponseApiStreamDecoder()
        val result = decoder.accept(SseEvent(
            event = "response.completed",
            data = """{"type":"response.completed","response":{"id":"resp-1","model":"model-1","status":"completed"}}""",
        ))
        assertTrue(result.completed)
        assertFalse(result.chunks.finish().truncated)
    }

    @Test
    fun `interactions EOF without completed event is truncated`() {
        val decoder = InteractionsStreamDecoder(fallbackModel = "model-1")
        decoder.accept(SseEvent(
            data = """{"event_type":"step.start","index":0,"step":{"type":"function_call","id":"t1","name":"work"}}""",
        ))
        assertTrue(decoder.onClosed().finish().truncated)
    }

    @Test
    fun `interactions completed event is not truncated`() {
        val decoder = InteractionsStreamDecoder(fallbackModel = "model-1")
        val result = decoder.accept(SseEvent(
            data = """{"event_type":"interaction.completed","interaction":{"id":"int-1","model":"model-1","status":"completed"}}""",
        ))
        assertTrue(result.completed)
        assertFalse(result.chunks.finish().truncated)
    }
}
