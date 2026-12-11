package me.rerere.rikkahub.data.gemini

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 档位/项目 id 形状畸形按读不到降级，不在回落逻辑前先抛裸转型异常。 */
class GeminiTierFollowupTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun load(text: String): JsonObject =
        json.parseToJsonElement(text) as JsonObject

    @Test
    fun `non object current tier falls through to default allowed tier`() {
        val tier = selectGeminiTier(
            load(
                """{"currentTier":"legacy","allowedTiers":[{"id":"free","isDefault":true}]}"""
            )
        )
        assertEquals("free", (tier?.get("id") as? kotlinx.serialization.json.JsonPrimitive)?.content)
    }

    @Test
    fun `non object allowed tier entries are skipped`() {
        val tier = selectGeminiTier(
            load(
                """{"allowedTiers":[123,"x",{"id":"free","isDefault":true}]}"""
            )
        )
        assertEquals("free", (tier?.get("id") as? kotlinx.serialization.json.JsonPrimitive)?.content)
    }

    @Test
    fun `non array allowed tiers degrade to null`() {
        assertNull(selectGeminiTier(load("""{"allowedTiers":{}}""")))
        assertNull(selectGeminiTier(load("""{"currentTier":null}""")))
    }

    @Test
    fun `non scalar isDefault does not throw`() {
        assertNull(
            selectGeminiTier(load("""{"allowedTiers":[{"id":"free","isDefault":{}}]}"""))
        )
    }

    @Test
    fun `project id object with non scalar id degrades to null`() {
        val element = json.parseToJsonElement("""{"id":{}}""")
        assertNull(readProjectId(element))
    }

    @Test
    fun `project id bare string still reads`() {
        val element = json.parseToJsonElement(""""project-1"""")
        assertEquals("project-1", readProjectId(element))
    }
}
