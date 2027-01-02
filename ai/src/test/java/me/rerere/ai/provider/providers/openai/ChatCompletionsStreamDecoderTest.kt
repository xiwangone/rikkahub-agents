package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCompletionsStreamDecoderTest {

    private fun decodeText(vararg payloads: String): String {
        val decoder = ChatCompletionsStreamDecoder()
        val chunks = payloads.flatMap { decoder.accept(SseEvent(data = it)).chunks } +
            decoder.accept(SseEvent(data = "[DONE]")).chunks
        return chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
    }

    private fun delta(content: String) =
        """{"id":"chatcmpl-1","choices":[{"delta":{"content":"$content"},"finish_reason":null}]}"""

    @Test
    fun `final message snapshot after deltas is not appended again`() {
        val text = decodeText(
            delta("EMUOK"),
            delta("20270102"),
            """{"id":"chatcmpl-1","choices":[{"message":{"role":"assistant","content":"EMUOK20270102"},"finish_reason":"stop"}]}""",
        )
        assertEquals("EMUOK20270102", text)
    }

    @Test
    fun `cumulative delta snapshot emits only the new suffix`() {
        val text = decodeText(
            delta("Hello"),
            delta("Hello world"),
        )
        assertEquals("Hello world", text)
    }

    @Test
    fun `legitimately repeated delta text is kept`() {
        val text = decodeText(
            delta("EMUOK20270102"),
            delta("EMUOK20270102"),
        )
        assertEquals("EMUOK20270102EMUOK20270102", text)
    }
}
