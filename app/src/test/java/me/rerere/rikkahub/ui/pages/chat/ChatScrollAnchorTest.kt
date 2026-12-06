package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 [ChatScrollAnchorState] 的锚点状态机（纯逻辑，不依赖组合）。
 *
 * 锚点决定发送后列表滚到哪：置顶模式记下要置顶的用户消息节点，
 * 跟随模式只滚到底部、不记锚点。键盘跟随滚动在置顶进行中要让路，
 * 否则收起键盘的动画会打断滚到锚点的动画。
 */
class ChatScrollAnchorTest {

    private fun userMessage(text: String) =
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun assistantMessage(text: String) =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    private fun checkpointMessage(text: String) =
        UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(text)),
            isContextCheckpoint = true,
        )

    @Test
    fun `new user message after send becomes the anchor`() {
        val state = ChatScrollAnchorState()
        val before = listOf(userMessage("第一条").toMessageNode())
        state.anchorNextUserMessage(before)

        // 还没出现新消息时不置顶
        state.onMessagesChanged(before)
        assertNull(state.nodeId)
        assertEquals(0, state.scrollRequest)

        // 新用户消息出现后置顶到它
        val sent = userMessage("第二条")
        val sentNode = sent.toMessageNode()
        val after = before + listOf(sentNode)
        state.onMessagesChanged(after)
        assertEquals(sentNode.id, state.nodeId)
        assertEquals(1, state.scrollRequest)
    }

    @Test
    fun `assistant reply alone does not anchor`() {
        val state = ChatScrollAnchorState()
        val before = listOf(userMessage("第一条").toMessageNode())
        state.anchorNextUserMessage(before)

        val after = before + listOf(assistantMessage("回复").toMessageNode())
        state.onMessagesChanged(after)
        assertNull(state.nodeId)
        assertEquals(0, state.scrollRequest)
    }

    @Test
    fun `context checkpoint user message is not anchorable`() {
        val state = ChatScrollAnchorState()
        val before = listOf(userMessage("第一条").toMessageNode())
        state.anchorNextUserMessage(before)

        // 只有检查点消息新增时不置顶（它不是用户新发的内容）
        val after = before + listOf(checkpointMessage("摘要").toMessageNode())
        state.onMessagesChanged(after)
        assertNull(state.nodeId)
    }

    @Test
    fun `regenerate anchors to the user message of that turn`() {
        val state = ChatScrollAnchorState()
        val user1 = userMessage("第一轮")
        val reply1 = assistantMessage("回复一")
        val user2 = userMessage("第二轮")
        val user2Node = user2.toMessageNode()
        val reply2 = assistantMessage("回复二")
        val nodes = listOf(
            user1.toMessageNode(),
            reply1.toMessageNode(),
            user2Node,
            reply2.toMessageNode(),
        )

        state.anchorTurnOf(nodes, reply2.id)
        assertEquals(user2Node.id, state.nodeId)
        assertEquals(1, state.scrollRequest)
    }

    @Test
    fun `regenerate with unknown message id does nothing`() {
        val state = ChatScrollAnchorState()
        val nodes = listOf(userMessage("第一条").toMessageNode())
        state.anchorTurnOf(nodes, kotlin.uuid.Uuid.random())
        assertNull(state.nodeId)
        assertEquals(0, state.scrollRequest)
    }

    @Test
    fun `follow reply mode never records an anchor`() {
        val state = ChatScrollAnchorState(followReply = true)
        val before = listOf(userMessage("第一条").toMessageNode())
        state.anchorNextUserMessage(before)

        val sent = userMessage("第二条")
        val after = before + listOf(sent.toMessageNode())
        state.onMessagesChanged(after)
        // 只滚到底部，不记锚点；但仍发一次滚动请求
        assertNull(state.nodeId)
        assertEquals(1, state.scrollRequest)

        // 重新生成也不置顶
        state.anchorTurnOf(after, sent.id)
        assertNull(state.nodeId)
        assertEquals(1, state.scrollRequest)
    }

    @Test
    fun `ime scroll is allowed when nothing is anchored`() {
        val state = ChatScrollAnchorState()
        assertTrue(state.allowsImeScroll(100))
        assertTrue(state.allowsImeScroll(-100))
    }

    @Test
    fun `ime scroll is blocked while anchor scroll is pending`() {
        val state = ChatScrollAnchorState()
        val before = listOf(userMessage("第一条").toMessageNode())
        state.anchorNextUserMessage(before)
        val sent = userMessage("第二条")
        state.onMessagesChanged(before + listOf(sent.toMessageNode()))

        assertTrue(state.scrollPending)
        assertFalse(state.allowsImeScroll(100))
        assertFalse(state.allowsImeScroll(-100))
    }

    @Test
    fun `ime scroll is blocked only when pinned and keyboard is hiding`() {
        val state = ChatScrollAnchorState()
        state.pinned = true
        // 弹出键盘（高度增加）照常往上滚
        assertTrue(state.allowsImeScroll(100))
        // 收起键盘（高度减少）不往回滚，避免把锚点挤下去
        assertFalse(state.allowsImeScroll(-100))
    }
}
