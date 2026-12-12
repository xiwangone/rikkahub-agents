package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ResolveNewConversationAssistantTest {
    private val first = Assistant(id = Uuid.random(), name = "first")
    private val second = Assistant(id = Uuid.random(), name = "second")
    private val assistants = listOf(first, second)

    @Test
    fun explicitAssistantWinsOverCurrent() {
        assertEquals(
            second,
            resolveNewConversationAssistant(assistants, first.id, second.id),
        )
    }

    @Test
    fun noRequestUsesCurrentAssistant() {
        assertEquals(
            second,
            resolveNewConversationAssistant(assistants, second.id, null),
        )
    }

    @Test
    fun staleRequestFallsBackToCurrentAssistant() {
        assertEquals(
            first,
            resolveNewConversationAssistant(assistants, first.id, Uuid.random()),
        )
    }

    @Test
    fun staleCurrentFallsBackToFirstAssistant() {
        assertEquals(
            first,
            resolveNewConversationAssistant(assistants, Uuid.random(), null),
        )
    }
}
