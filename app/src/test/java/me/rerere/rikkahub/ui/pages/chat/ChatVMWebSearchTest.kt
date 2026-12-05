package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * C9 regression: the web-search switch read the global current assistant while
 * the toggle wrote the conversation's own assistant. Opening another
 * assistant's conversation from search showed one value and behaved as the
 * other. The switch must follow the conversation's assistant.
 */
class ChatVMWebSearchTest {

    private val assistantA = Assistant(id = Uuid.parse("11111111-1111-4111-8111-111111111111"), enableWebSearch = false)
    private val assistantB = Assistant(id = Uuid.parse("22222222-2222-4222-8222-222222222222"), enableWebSearch = true)

    private fun settings(current: Assistant) =
        Settings(assistantId = current.id, assistants = listOf(assistantA, assistantB))

    private fun conversation(assistantId: Uuid) =
        Conversation(assistantId = assistantId, messageNodes = emptyList())

    @Test
    fun `switch follows the conversation assistant, not the current one`() {
        // Current assistant A has search off; the open conversation belongs to B.
        assertTrue(webSearchEnabledFor(settings(assistantA), conversation(assistantB.id)))
        // And the reverse: current B on, conversation of A off.
        assertFalse(webSearchEnabledFor(settings(assistantB), conversation(assistantA.id)))
    }

    @Test
    fun `switch follows the current assistant for its own conversation`() {
        assertFalse(webSearchEnabledFor(settings(assistantA), conversation(assistantA.id)))
        assertTrue(webSearchEnabledFor(settings(assistantB), conversation(assistantB.id)))
    }

    @Test
    fun `unknown conversation assistant falls back to the current one`() {
        assertTrue(
            webSearchEnabledFor(
                settings(assistantB),
                conversation(Uuid.parse("33333333-3333-4333-8333-333333333333")),
            ),
        )
    }
}
