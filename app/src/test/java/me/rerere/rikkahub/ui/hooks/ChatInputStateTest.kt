package me.rerere.rikkahub.ui.hooks

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 草稿持久化回归：编辑态、退出编辑、空草稿的序列化往返。
 * 本仓 ChatInputState 没有 editingReasoning 字段，相关断言按本仓 API 调整。
 */
class ChatInputStateTest {
    /** 进入编辑态：editingMessage 指向一条消息，setContents 存下原内容 */
    private fun editing(original: List<UIMessagePart>): ChatInputState =
        ChatInputState().apply {
            editingMessage = Uuid.random()
            setContents(original)
        }

    @Test
    fun `editing draft round trips through json`() {
        val image = UIMessagePart.Image("file:///old.png")
        val added = UIMessagePart.Image("file:///new.png")
        val state = editing(listOf(UIMessagePart.Reasoning("thought"), UIMessagePart.Text("answer")))
        state.textContent.setTextAndPlaceCursorAtEnd("edited")

        val json = JsonInstant.encodeToString(state.toDraft())
        val restored = ChatInputState().apply { restoreDraft(JsonInstant.decodeFromString<ChatDraft>(json)) }

        assertEquals(state.editingMessage, restored.editingMessage)
        assertEquals(state.getContents(), restored.getContents())

        val withAttachments = editing(listOf(UIMessagePart.Text("answer"), image))
        withAttachments.messageContent = withAttachments.messageContent + added
        val draft = withAttachments.toDraft()
        val restoredAttachments = ChatInputState().apply { restoreDraft(draft) }

        assertFalse(restoredAttachments.shouldDeleteFileOnRemove(image))
        assertTrue(restoredAttachments.shouldDeleteFileOnRemove(added))
        assertEquals(setOf(added.url), draft.ownedFileUrls())
    }

    @Test
    fun `draft of missing message keeps text and new attachments`() {
        val original = UIMessagePart.Image("file:///old.png")
        val added = UIMessagePart.Image("file:///new.png")
        val draft = ChatDraft(
            text = "edited",
            parts = listOf(original, added),
            editingMessageId = Uuid.random(),
            editingParts = listOf(UIMessagePart.Text("answer"), original),
        )

        assertEquals(ChatDraft(text = "edited", parts = listOf(added)), draft.withoutEditing())
    }

    @Test
    fun `cleared input is an empty draft`() {
        val state = ChatInputState()
        state.setMessageText("hello")
        state.clearInput()

        assertTrue(state.toDraft().isEmpty())
    }

    @Test
    fun `exit editing keeps text and new attachments only`() {
        val original = UIMessagePart.Image("file:///old.png")
        val added = UIMessagePart.Image("file:///new.png")
        val state = editing(listOf(UIMessagePart.Text("answer"), original))
        state.messageContent = state.messageContent + added

        state.exitEditing()
        state.setMessageText("suggestion")

        assertFalse(state.isEditing())
        assertEquals(listOf(UIMessagePart.Text("suggestion"), added), state.getContents())
        assertEquals(setOf(added.url), state.toDraft().ownedFileUrls())
    }
}
