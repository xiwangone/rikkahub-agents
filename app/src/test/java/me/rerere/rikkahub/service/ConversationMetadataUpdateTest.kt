package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Metadata updates (rename / pin / move) must never replace the in-memory
 * conversation with a light list object: an empty snapshot synced into memory
 * makes attachment cleanup delete the conversation's local files. These tests
 * pin that the update keeps nodes untouched and still persists when the
 * conversation is not in memory.
 */
class ConversationMetadataUpdateTest {

    private fun conversationWithAttachment(): Conversation {
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.Text("see attached"),
                UIMessagePart.Image(url = "file:///data/chat/attachment.png"),
            ),
        )
        return Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "old title",
            messageNodes = listOf(MessageNode(messages = listOf(message))),
        )
    }

    @Test
    fun `rename keeps nodes and attachments in memory`() = runBlocking {
        val original = conversationWithAttachment()
        val state = MutableStateFlow(original)
        var persistedTitle: String? = null

        applyConversationMetadata(
            state = state,
            update = { it.copy(title = "new title") },
        ) { persistedTitle = "new title" }

        assertEquals("new title", state.value.title)
        assertSame(original.messageNodes, state.value.messageNodes)
        assertEquals("new title", persistedTitle)
    }

    @Test
    fun `metadata update persists when conversation is not in memory`() = runBlocking {
        var persisted = false

        applyConversationMetadata(
            state = null,
            update = { it.copy(title = "new title") },
        ) { persisted = true }

        assertTrue(persisted)
    }
}
