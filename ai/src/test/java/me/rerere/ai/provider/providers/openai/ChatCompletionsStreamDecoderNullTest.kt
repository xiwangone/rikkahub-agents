package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatCompletionsStreamDecoderNullTest {
    @Test
    fun `explicit null fields from compatible relays do not break decoding`() {
        val decoder = ChatCompletionsStreamDecoder()
        val lines = listOf(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":null,"reasoning_content":"We"},"finish_reason":null}],"usage":null}""",
            "null",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":null,"reasoning_content":" need","reasoning_details":[null]},"finish_reason":null}],"usage":null}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Hi","annotations":[null,{"type":"url_citation","url_citation":null}]},"finish_reason":null}],"usage":null}""",
        )
        val chunks = lines.flatMap { decoder.accept(SseEvent(data = it)).chunks }

        assertEquals(
            "We need",
            chunks.filterIsInstance<StreamChunk.ReasoningDelta>().joinToString("") { it.text },
        )
        assertEquals("Hi", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(1, chunks.filterIsInstance<StreamChunk.Annotations>().single().annotations.size)
    }

    @Test
    fun `unknown annotation type is skipped without losing the chunk`() {
        val decoder = ChatCompletionsStreamDecoder()
        val lines = listOf(
            """{"id":"r1","choices":[{"index":0,"delta":{"content":"Hello","annotations":[{"type":"file_citation","file_citation":{"file_id":"f1"}},{"type":"url_citation","url_citation":{"title":"t","url":"https://example.com"}}]},"finish_reason":null}],"usage":null}""",
            """{"id":"r1","choices":[{"index":0,"delta":{"content":" world","annotations":[{"type":null},{"url":"https://example.com"}]},"finish_reason":null}],"usage":null}""",
        )
        val chunks = lines.flatMap { decoder.accept(SseEvent(data = it)).chunks }

        // Both text deltas survive even though the chunks carry unknown / typeless
        // annotations; only the known url_citation is kept.
        assertEquals(
            "Hello world",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertEquals(1, chunks.filterIsInstance<StreamChunk.Annotations>().single().annotations.size)
    }

    @Test
    fun `done without a finish reason is a normal end but a closed connection is not`() {
        val line =
            SseEvent(data = """{"id":"r1","choices":[{"index":0,"delta":{"content":"Hi"},"finish_reason":null}]}""")

        val done = ChatCompletionsStreamDecoder().run {
            accept(line)
            accept(SseEvent(data = "[DONE]")).chunks
        }
        val closed = ChatCompletionsStreamDecoder().run {
            accept(line)
            onClosed()
        }

        assertEquals("stop", (done.last() as StreamChunk.Finish).finishReason)
        assertEquals(null, (closed.last() as StreamChunk.Finish).finishReason)
    }
}
