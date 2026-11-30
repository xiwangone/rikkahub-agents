package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatErrorHelperTest {
    @Test
    fun `forConversation isolates errors by conversation while keeping global errors`() {
        val helper = ChatErrorHelper()
        val convA = Uuid.random()
        val convB = Uuid.random()

        helper.addError(RuntimeException("A failed"), conversationId = convA, title = "Send failed")
        helper.addError(RuntimeException("Global warning"), conversationId = null, title = "Notice")

        val inA = helper.errors.value.forConversation(convA)
        val inB = helper.errors.value.forConversation(convB)

        assertEquals(listOf("A failed", "Global warning"), inA.map { it.error.message })
        assertEquals(listOf("Global warning"), inB.map { it.error.message })
    }

    @Test
    fun `deduplication and clearErrorsForConversation stay scoped to target conversation`() {
        val helper = ChatErrorHelper()
        val convA = Uuid.random()
        val convB = Uuid.random()

        helper.addError(RuntimeException("quota"), conversationId = convA, title = "Generation failed")
        helper.addError(RuntimeException("quota"), conversationId = convA, title = "Generation failed")
        helper.addError(RuntimeException("quota"), conversationId = convB, title = "Generation failed")
        helper.addError(RuntimeException("global"), conversationId = null, title = "Global")

        assertEquals(1, helper.errors.value.count { it.conversationId == convA })
        assertEquals(1, helper.errors.value.count { it.conversationId == convB })

        helper.clearErrorsForConversation(convA)

        assertEquals(0, helper.errors.value.forConversation(convA).size)
        assertEquals(listOf("quota"), helper.errors.value.forConversation(convB).map { it.error.message })
    }
}
