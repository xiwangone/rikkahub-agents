package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamTruncatedBadgeTest {

    @Test
    fun onlyTruncatedAssistantMessagesShowTheBadge() {
        val truncatedAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            streamTruncated = true,
        )
        val completeAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            streamTruncated = false,
        )
        val truncatedUser = UIMessage(
            role = MessageRole.USER,
            parts = emptyList(),
            streamTruncated = true,
        )

        assertTrue(truncatedAssistant.shouldShowStreamTruncatedBadge())
        assertFalse(completeAssistant.shouldShowStreamTruncatedBadge())
        assertFalse(truncatedUser.shouldShowStreamTruncatedBadge())
    }
}
