package me.rerere.rikkahub.browser

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserMiniChatTest {

    @Test
    fun `generating when stage status present even without a job`() {
        assertTrue(isMiniChatGenerating(processingStatus = "Retrying", generationJobActive = false))
    }

    @Test
    fun `generating when job active even without stage status`() {
        // Normal streaming generation: processingStatus stays null the whole turn,
        // the running generation job is what marks it as generating.
        assertTrue(isMiniChatGenerating(processingStatus = null, generationJobActive = true))
    }

    @Test
    fun `not generating when neither stage status nor job`() {
        assertFalse(isMiniChatGenerating(processingStatus = null, generationJobActive = false))
    }

    @Test
    fun `extracts text of the last assistant message`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("first"))),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("second"))),
        )

        assertEquals("second", extractLatestAssistantText(messages))
    }

    @Test
    fun `streaming update of the same message is picked up`() {
        // Streaming grows the text of the last assistant message while the message
        // count and last id stay the same: the extraction must see the new text.
        val before = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hel"))),
        )
        val after = listOf(
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hello world"))),
        )

        assertEquals("hel", extractLatestAssistantText(before))
        assertEquals("hello world", extractLatestAssistantText(after))
    }

    @Test
    fun `returns null when there is no assistant text`() {
        assertNull(extractLatestAssistantText(emptyList()))
        assertNull(
            extractLatestAssistantText(
                listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))),
            ),
        )
        assertNull(
            extractLatestAssistantText(
                listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("   ")))),
            ),
        )
    }

    @Test
    fun `joins multiple text parts with newlines`() {
        val messages = listOf(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("one"), UIMessagePart.Text("two")),
            ),
        )

        assertEquals("one\ntwo", extractLatestAssistantText(messages))
    }
}
