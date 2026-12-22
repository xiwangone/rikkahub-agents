package me.rerere.rikkahub.data.repository

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationArchiveTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun legacyJsonWithoutIsArchivedDeserializesAsFalse() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val legacyJson = """
            {
              "id": "$convId",
              "assistantId": "$assistantId",
              "title": "Legacy chat",
              "messageNodes": [],
              "isPinned": false,
              "createAt": "2026-01-01T00:00:00Z",
              "updateAt": "2026-01-01T00:00:00Z"
            }
        """.trimIndent()

        val decoded = json.decodeFromString<Conversation>(legacyJson)
        assertEquals(convId, decoded.id)
        assertEquals("Legacy chat", decoded.title)
        assertFalse(decoded.isArchived)
    }

    @Test
    fun jsonRoundTripPreservesArchivedFlag() {
        val archived = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Archived thread",
            messageNodes = emptyList(),
            isArchived = true,
        )
        val encoded = json.encodeToString(archived)
        assertTrue(encoded.contains("\"isArchived\":true"))

        val decoded = json.decodeFromString<Conversation>(encoded)
        assertTrue(decoded.isArchived)
        assertEquals(archived.id, decoded.id)
    }

    @Test
    fun entityMappingRoundTripPreservesIsArchived() {
        val archived = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "Archived DB row",
            messageNodes = emptyList(),
            isArchived = true,
        )
        val entity = conversationToConversationEntityImpl(archived)
        assertTrue(entity.isArchived)

        val restored = conversationEntityToConversationImpl(entity, emptyList())
        assertTrue(restored.isArchived)

        val active = archived.copy(isArchived = false)
        val activeEntity = conversationToConversationEntityImpl(active)
        assertFalse(activeEntity.isArchived)
        assertFalse(conversationEntityToConversationImpl(activeEntity, emptyList()).isArchived)
    }

    @Test
    fun lightConversationEntityDefaultsToNotArchived() {
        val light = LightConversationEntity(
            id = Uuid.random().toString(),
            assistantId = Uuid.random().toString(),
            title = "Test",
            isPinned = false,
            createAt = 1L,
            updateAt = 2L,
        )
        assertFalse(light.isArchived)
    }
}
