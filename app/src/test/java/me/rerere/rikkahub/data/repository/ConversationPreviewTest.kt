package me.rerere.rikkahub.data.repository

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The preview column is written by the entity mapping on every save and read
 * back by the light list queries; these tests pin the summary rules and the
 * mapping round trip so a missing field cannot silently blank list rows.
 */
class ConversationPreviewTest {

    private fun conversation(nodes: List<MessageNode>, preview: String = "") = Conversation(
        id = Uuid.random(),
        assistantId = Uuid.random(),
        messageNodes = nodes,
        preview = preview,
    )

    private fun node(message: UIMessage) = MessageNode(messages = listOf(message))

    @Test
    fun summaryStripsMarkdownAndCollapsesWhitespace() {
        assertEquals(
            "Title bold link code item",
            summarizePreviewText("# Title\n\n**bold** [link](https://example.com) `code`\n- item"),
        )
    }

    @Test
    fun summaryCapsAtOneHundredCharacters() {
        assertEquals(100, summarizePreviewText("a".repeat(150)).length)
    }

    @Test
    fun previewUsesNewestTextMessageOnCurrentBranch() {
        val branched = MessageNode(
            messages = listOf(
                UIMessage.assistant("stale branch"),
                UIMessage.assistant("current branch"),
            ),
            selectIndex = 1,
        )
        val conv = conversation(
            listOf(
                node(UIMessage.user("first question")),
                branched,
                node(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Image(url = "file:///tmp/a.png")),
                    )
                ),
                node(UIMessage.system("system note")),
            )
        )
        assertEquals("current branch", computeConversationPreview(conv))
    }

    @Test
    fun previewKeepsStoredSummaryWhenNoTextMessageLoaded() {
        val conv = conversation(emptyList(), preview = "stored summary")
        assertEquals("stored summary", computeConversationPreview(conv))
    }

    @Test
    fun previewClearsWhenLoadedMessagesHoldNoText() {
        val imageOnly = conversation(
            listOf(
                node(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Image(url = "file:///tmp/a.png")),
                    )
                )
            ),
            preview = "stale summary",
        )
        assertEquals("", computeConversationPreview(imageOnly))
        val systemOnly = conversation(
            listOf(node(UIMessage.system("system note"))),
            preview = "stale summary",
        )
        assertEquals("", computeConversationPreview(systemOnly))
    }

    @Test
    fun summaryKeepsLoneUnderscoreAndAsterisk() {
        assertEquals("open my_file.txt now", summarizePreviewText("open my_file.txt now"))
        assertEquals("3 * 4 = 12", summarizePreviewText("3 * 4 = 12"))
        assertEquals("snake_case_name", summarizePreviewText("snake_case_name"))
    }

    @Test
    fun summaryStripsPairedEmphasisOnly() {
        assertEquals("bold and italic and gone", summarizePreviewText("**bold** and _italic_ and ~~gone~~"))
        assertEquals("a_b and c", summarizePreviewText("a_b and *c*"))
    }

    @Test
    fun previewSurvivesEntityRoundTrip() {
        val conv = conversation(listOf(node(UIMessage.user("hello **there**"))))
        val entity = conversationToConversationEntityImpl(conv)
        assertEquals("hello there", entity.preview)
        val back = conversationEntityToConversationImpl(entity, emptyList())
        assertEquals("hello there", back.preview)
    }
    @Test
    fun loadedNodesDropEmptyAndClampSelectIndex() {
        val conv = conversation(listOf(node(UIMessage.user("hello"))))
        val entity = conversationToConversationEntityImpl(conv)
        val kept = UIMessage.assistant("kept")
        val back = conversationEntityToConversationImpl(
            entity,
            listOf(
                MessageNode(messages = emptyList(), selectIndex = 0),
                MessageNode(messages = listOf(kept), selectIndex = 7),
            ),
        )
        assertEquals(listOf(kept.id), back.currentMessages.map { it.id })
        assertEquals(0, back.messageNodes.single().selectIndex)
    }

}
