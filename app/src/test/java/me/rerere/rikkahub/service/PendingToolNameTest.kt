package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class PendingToolNameTest {

    private fun conversationWith(state: ToolApprovalState): Conversation {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "workspace_shell",
                    input = "{}",
                    approvalState = state,
                ),
            ),
        )
        return Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(message.toMessageNode()),
        )
    }

    @Test
    fun `pending tool is found by call id`() {
        val conversation = conversationWith(ToolApprovalState.Pending)
        assertEquals("workspace_shell", pendingToolNameIn(conversation, "call-1"))
        assertNull(pendingToolNameIn(conversation, "call-2"))
    }

    @Test
    fun `decided tool is not pending`() {
        val conversation = conversationWith(ToolApprovalState.Approved())
        assertNull(pendingToolNameIn(conversation, "call-1"))
    }
}
