package me.rerere.rikkahub.data.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.tools.requireWorkspaceParam
import me.rerere.rikkahub.data.ai.transformers.boundWorkspacesIntro
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class BoundWorkspacesTest {

    private val mainId = Uuid.parse("11111111-1111-1111-1111-111111111111")
    private val extraId = Uuid.parse("22222222-2222-2222-2222-222222222222")
    private val otherId = Uuid.parse("33333333-3333-3333-3333-333333333333")

    @Test
    fun boundIds_mainFirst_dedupesAndDropsMainFromExtras() {
        val bound = boundWorkspaceIds(
            mainWorkspaceId = mainId,
            assistantExtraIds = setOf(extraId, mainId),
            conversationExtraIds = setOf(otherId, extraId),
        )
        assertEquals(listOf(mainId, extraId, otherId), bound)
    }

    @Test
    fun boundIds_noMain_extrasOnly() {
        assertEquals(
            listOf(extraId),
            boundWorkspaceIds(null, setOf(extraId)),
        )
    }

    @Test
    fun assistant_oldJsonWithoutExtraField_decodesToEmpty() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<Assistant>("""{"id":"$mainId","name":"a"}""")
        assertEquals(emptySet<Uuid>(), decoded.extraWorkspaceIds)
    }

    @Test
    fun assistantAndConversation_extraIdsRoundTrip() {
        val json = Json { ignoreUnknownKeys = true }
        val assistant = Assistant(id = mainId, extraWorkspaceIds = setOf(extraId))
        val decodedAssistant = json.decodeFromString<Assistant>(json.encodeToString(assistant))
        assertEquals(setOf(extraId), decodedAssistant.extraWorkspaceIds)

        val conversation = Conversation(
            assistantId = mainId,
            messageNodes = emptyList(),
            extraWorkspaceIds = setOf(otherId),
        )
        val decodedConversation =
            json.decodeFromString<Conversation>(json.encodeToString(conversation))
        assertEquals(setOf(otherId), decodedConversation.extraWorkspaceIds)
    }

    private fun schemaWithWorkspace(): InputSchema.Obj = InputSchema.Obj(
        properties = buildJsonObject {
            put("path", buildJsonObject { put("type", "string") })
            put("workspace", buildJsonObject {
                put("type", "string")
                put("description", "Optional target workspace label.")
            })
        },
        required = listOf("path"),
    )

    @Test
    fun requireWorkspaceParam_singleBound_unchanged() {
        val schema = schemaWithWorkspace()
        assertEquals(schema, requireWorkspaceParam(schema, listOf("main#11111111")))
        assertEquals(schema, requireWorkspaceParam(schema, emptyList()))
    }

    @Test
    fun requireWorkspaceParam_multiBound_requiredAndEnum() {
        val labels = listOf("main#11111111", "remote#22222222")
        val result = requireWorkspaceParam(schemaWithWorkspace(), labels) as InputSchema.Obj
        assertEquals(listOf("path", "workspace"), result.required)
        val workspaceProp = result.properties["workspace"] as kotlinx.serialization.json.JsonObject
        val enum = workspaceProp["enum"] as JsonArray
        assertEquals(labels, enum.map { (it as JsonPrimitive).content })
        val description = (workspaceProp["description"] as JsonPrimitive).content
        assertTrue(description.contains("REQUIRED") || description.contains("Required"))
        assertTrue(labels.all { it in description })
    }

    @Test
    fun requireWorkspaceParam_noWorkspaceProperty_unchanged() {
        val schema = InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type", "string") }) },
            required = listOf("id"),
        )
        assertEquals(schema, requireWorkspaceParam(schema, listOf("a#11111111", "b#22222222")))
    }

    private fun entity(id: String, name: String, type: String) = WorkspaceEntity(
        id = id,
        name = name,
        root = "/tmp/$name",
        shellStatus = "READY",
        createdAt = 0,
        updatedAt = 0,
        type = type,
    )

    @Test
    fun boundIntro_listsExtrasWithLabels() {
        val main = entity(mainId.toString(), "main", "LOCAL")
        val remote = entity(extraId.toString(), "remote", "SSH")
        val intro = boundWorkspacesIntro(main, listOf(remote, main))
        assertTrue(intro.contains(main.label()))
        assertTrue(intro.contains(remote.label()))
        assertTrue(intro.contains("REQUIRED"))
        assertEquals("", boundWorkspacesIntro(main, emptyList()))
        assertEquals("", boundWorkspacesIntro(main, listOf(main)))
    }
}
