package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationForkTest {

    private fun checkpoint(summary: String) =
        UIMessage.user(summary).copy(isContextCheckpoint = true)

    private fun conversationOf(messages: List<UIMessage>) =
        Conversation.ofId(Uuid.random(), messages = messages.map { it.toMessageNode() })

    private fun Conversation.forkTexts(
        messages: List<UIMessage>,
        index: Int,
        fromLastCheckpoint: Boolean,
    ): List<String> {
        val range = forkNodeRange(messages[index].id, fromLastCheckpoint)!!
        return messageNodes.subList(range.first, range.last + 1)
            .map { it.currentMessage.toText() }
    }

    @Test
    fun `fork from the last checkpoint drops only what was compressed before the message`() {
        val messages = listOf(
            UIMessage.user("q1"),
            checkpoint("s1"),
            UIMessage.user("q2"),
            checkpoint("s2"),
            UIMessage.user("q3"),
            UIMessage.user("q4"),
        )
        val source = conversationOf(messages)

        assertEquals(listOf("s2", "q3"), source.forkTexts(messages, 4, fromLastCheckpoint = true))
        // 分支点之后的检查点不算
        assertEquals(listOf("s1", "q2"), source.forkTexts(messages, 2, fromLastCheckpoint = true))
        // 分支点在检查点本身时带上该检查点
        assertEquals(listOf("s2"), source.forkTexts(messages, 3, fromLastCheckpoint = true))
        assertEquals(listOf("q1"), source.forkTexts(messages, 0, fromLastCheckpoint = true))
        assertEquals(
            listOf("q1", "s1", "q2", "s2", "q3"),
            source.forkTexts(messages, 4, fromLastCheckpoint = false),
        )
    }

    @Test
    fun `fork from checkpoint without any checkpoint keeps from the start`() {
        val messages = listOf(UIMessage.user("q1"), UIMessage.user("q2"))
        val source = conversationOf(messages)

        assertEquals(listOf("q1", "q2"), source.forkTexts(messages, 1, fromLastCheckpoint = true))
        assertFalse(source.canForkFromCheckpoint(messages[1].id))
    }

    @Test
    fun `forking from a checkpoint is offered only when it leaves something out`() {
        val question = UIMessage.user("q1")
        val checkpoint = checkpoint("s1")
        val later = UIMessage.user("q2")
        val source = conversationOf(listOf(question, checkpoint, later))

        assertTrue(source.canForkFromCheckpoint(later.id))
        assertTrue(source.canForkFromCheckpoint(checkpoint.id))
        assertFalse(source.canForkFromCheckpoint(question.id))
        assertFalse(source.canForkFromCheckpoint(Uuid.random()))

        // 检查点已经是第一条时没有可省略的消息，不再弹窗
        val trimmed = conversationOf(listOf(checkpoint, later))
        assertFalse(trimmed.canForkFromCheckpoint(later.id))
    }

    @Test
    fun `fork range at a missing message gives nothing`() {
        val source = conversationOf(listOf(UIMessage.user("hi")))

        assertNull(source.forkNodeRange(Uuid.random(), fromLastCheckpoint = true))
        assertNull(source.forkNodeRange(Uuid.random(), fromLastCheckpoint = false))
    }
}
