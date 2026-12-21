package me.rerere.rikkahub.data.db.fts

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageFtsTextExtractionTest {

    @Test
    fun `keeps newline join semantics for text parts`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("first"),
                UIMessagePart.Text(""),
                UIMessagePart.Text("third"),
            ),
        )

        assertEquals("first\n\nthird", message.extractFtsText())
    }

    @Test
    fun `caps extracted text at the index limit`() {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("a".repeat(5_000)),
                UIMessagePart.Text("b".repeat(10_000)),
                UIMessagePart.Text("c".repeat(10_000)),
            ),
        )

        val extracted = message.extractFtsText()

        assertEquals(MESSAGE_FTS_MAX_TEXT_CHARS, extracted.length)
        assertEquals("a".repeat(5_000) + "\n" + "b".repeat(4_999), extracted)
    }
}
