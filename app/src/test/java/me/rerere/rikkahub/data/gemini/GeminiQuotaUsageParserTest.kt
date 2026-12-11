package me.rerere.rikkahub.data.gemini

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GeminiQuotaUsageParserTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val nowMillis = 1_700_000_000_000L

    private fun root(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    @Test
    fun `invalid or empty models yield null`() {
        assertNull(parseGeminiQuotaUsage(root("{}"), nowMillis))
        assertNull(parseGeminiQuotaUsage(root("""{"models": {}}"""), nowMillis))
        assertNull(parseGeminiQuotaUsage(root("""{"models": "bad"}"""), nowMillis))
        assertNull(parseGeminiQuotaUsage(root("""{"models": []}"""), nowMillis))
        assertNull(parseGeminiQuotaUsage(root("""{"models": null}"""), nowMillis))
    }

    @Test
    fun `malformed model entries and missing fraction are dropped`() {
        val parsed = parseGeminiQuotaUsage(
            root(
                """
                {"models": {
                  "a": "bad",
                  "b": {"quotaInfo": {"resetTime": "2023-11-16T22:13:20Z"}},
                  "c": {"quotaInfo": {"remainingFraction": "bad"}},
                  "d": {"quotaInfo": "bad"}
                }}
                """.trimIndent()
            ),
            nowMillis,
        )
        assertNull(parsed)
    }

    @Test
    fun `overflow fractions clamp into zero to one`() {
        val parsed = parseGeminiQuotaUsage(
            root(
                """
                {"models": {"a": {
                  "dailyQuotaInfo": {"remainingFraction": 1.5},
                  "weeklyQuotaInfo": {"remainingFraction": -0.25}
                }}}
                """.trimIndent()
            ),
            nowMillis,
        )
        assertEquals(1.0, parsed?.daily?.remainingFraction ?: -1.0, 0.0)
        assertEquals(0.0, parsed?.weekly?.remainingFraction ?: -1.0, 0.0)
        assertEquals(nowMillis, parsed?.updatedAt)
        assertNull(parsed?.daily?.resetsAt)
    }

    @Test
    fun `unlabelled quota resetting more than a day out counts as weekly`() {
        val parsed = parseGeminiQuotaUsage(
            root(
                """
                {"models": {"a": {"quotaInfos": [
                  {"remainingFraction": 0.4, "resetTime": "2023-11-16T22:13:20Z"},
                  {"remainingFraction": 0.9, "windowLabel": "daily", "resetTime": "bad"}
                ]}}}
                """.trimIndent()
            ),
            nowMillis,
        )
        assertEquals(0.4, parsed?.weekly?.remainingFraction ?: -1.0, 0.0)
        assertEquals(1_700_172_800L, parsed?.weekly?.resetsAt)
        assertEquals(0.9, parsed?.daily?.remainingFraction ?: -1.0, 0.0)
        assertNull(parsed?.daily?.resetsAt)
    }

    @Test
    fun `scarcer model wins within a window`() {
        val parsed = parseGeminiQuotaUsage(
            root(
                """
                {"models": {
                  "a": {"dailyQuotaInfo": {"remainingFraction": 0.8}},
                  "b": {"dailyQuotaInfo": {"remainingFraction": 0.3}}
                }}
                """.trimIndent()
            ),
            nowMillis,
        )
        assertEquals(0.3, parsed?.daily?.remainingFraction ?: -1.0, 0.0)
        assertNull(parsed?.weekly)
    }
}
