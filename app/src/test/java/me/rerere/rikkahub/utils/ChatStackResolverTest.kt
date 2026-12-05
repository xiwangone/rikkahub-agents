package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatStackResolverTest {

    private val deepLinkId = "11111111-1111-4111-8111-111111111111"
    private val defaultId = "22222222-2222-4222-8222-222222222222"
    private val sameId = "33333333-3333-4333-8333-333333333333"

    @Test
    fun `deep link present and differs from default pushes deep link on top`() {
        val result = resolveInitialChatStack(
            deepLinkConversationId = deepLinkId,
            createNewOnStart = true,
            lastConversationId = null,
            newId = { defaultId },
        )
        assertEquals(listOf(defaultId, deepLinkId), result)
    }

    @Test
    fun `deep link present but equal to default does not duplicate`() {
        val result = resolveInitialChatStack(
            deepLinkConversationId = sameId,
            createNewOnStart = false,
            lastConversationId = sameId,
            newId = { "unused" },
        )
        assertEquals(listOf(sameId), result)
    }

    @Test
    fun `malformed deep link id is dropped instead of crashing Uuid parse`() {
        // C8: the id comes from an external intent extra; an arbitrary string
        // used to reach Uuid.parse when the chat entry composed (and the same
        // intent is re-delivered on recreation, so the crash repeated).
        val result = resolveInitialChatStack(
            deepLinkConversationId = "not-a-uuid",
            createNewOnStart = true,
            lastConversationId = null,
            newId = { defaultId },
        )
        assertEquals(listOf(defaultId), result)
    }

    @Test
    fun `no deep link and createNew true starts a fresh conversation`() {
        val result = resolveInitialChatStack(
            deepLinkConversationId = null,
            createNewOnStart = true,
            lastConversationId = "last-id",
            newId = { "new-id" },
        )
        assertEquals(listOf("new-id"), result)
    }

    @Test
    fun `no deep link and createNew false resumes last conversation`() {
        val result = resolveInitialChatStack(
            deepLinkConversationId = null,
            createNewOnStart = false,
            lastConversationId = "last-id",
            newId = { "new-id" },
        )
        assertEquals(listOf("last-id"), result)
    }

    @Test
    fun `no deep link, createNew false and no last conversation falls back to a new one`() {
        val result = resolveInitialChatStack(
            deepLinkConversationId = null,
            createNewOnStart = false,
            lastConversationId = null,
            newId = { "new-id" },
        )
        assertEquals(listOf("new-id"), result)
    }
}
