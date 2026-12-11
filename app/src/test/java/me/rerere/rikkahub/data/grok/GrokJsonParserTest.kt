package me.rerere.rikkahub.data.grok

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class GrokJsonParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun root(text: String): JsonObject = json.parseToJsonElement(text).jsonObject

    private fun jwt(payload: String): String {
        val encoder = Base64.getUrlEncoder()
        val header = encoder.encodeToString("""{"alg":"none"}""".toByteArray())
        val body = encoder.encodeToString(payload.toByteArray())
        return "$header.$body.sig"
    }

    @Test
    fun `malformed or empty token falls back to default identity`() {
        val fallback = GrokIdentity(userId = "", email = "", name = "Grok")
        assertEquals(fallback, parseGrokIdentity("", json))
        assertEquals(fallback, parseGrokIdentity("not-a-jwt", json))
        assertEquals(fallback, parseGrokIdentity("a.b", json))
        assertEquals(fallback, parseGrokIdentity("a.@@@.c", json))
        assertEquals(fallback, parseGrokIdentity(jwt("not json"), json))
        assertEquals(fallback, parseGrokIdentity(jwt("[1, 2]"), json))
        assertEquals(fallback, parseGrokIdentity(jwt("{}"), json))
    }

    @Test
    fun `valid jwt claims fill identity`() {
        val identity = parseGrokIdentity(
            jwt("""{"sub": "u-1", "email": "ada@example.com", "name": "Ada"}"""),
            json,
        )
        assertEquals(GrokIdentity("u-1", "ada@example.com", "Ada"), identity)
    }

    @Test
    fun `missing claims fall back to email parts`() {
        val identity = parseGrokIdentity(jwt("""{"email": "bob@example.com"}"""), json)
        assertEquals(GrokIdentity("bob@example.com", "bob@example.com", "bob"), identity)
    }

    @Test
    fun `empty or malformed credits config yields empty snapshot`() {
        assertNull(parseGrokCreditsUsage(root("{}")).weekly)
        assertEquals(0.0, parseGrokCreditsUsage(root("{}")).onDemandCap, 0.0)
        assertNull(parseGrokCreditsUsage(root("""{"config": "bad"}""")).weekly)
        assertEquals(0.0, parseGrokCreditsUsage(root("""{"config": []}""")).onDemandCap, 0.0)
    }

    @Test
    fun `malformed period or cap fields degrade independently`() {
        val badPeriod = parseGrokCreditsUsage(
            root(
                """
                {"config": {
                  "currentPeriod": "bad",
                  "creditUsagePercent": 40.0,
                  "onDemandCap": {"val": 25.0}
                }}
                """.trimIndent()
            )
        )
        assertNull(badPeriod.weekly)
        assertEquals(25.0, badPeriod.onDemandCap, 0.0)

        val badCap = parseGrokCreditsUsage(
            root(
                """
                {"config": {
                  "currentPeriod": {
                    "type": "USAGE_PERIOD_TYPE_WEEKLY",
                    "start": "2026-01-01T00:00:00Z",
                    "end": "2026-01-08T00:00:00Z"
                  },
                  "creditUsagePercent": 40.0,
                  "onDemandCap": "bad"
                }}
                """.trimIndent()
            )
        )
        assertEquals(0.0, badCap.onDemandCap, 0.0)
        assertEquals(40.0, badCap.weekly?.usedPercent ?: -1.0, 0.0)
        assertEquals(7L * 24 * 60 * 60 * 1000, badCap.weekly?.periodDurationMs)
    }

    @Test
    fun `non weekly period and invalid dates drop weekly window details`() {
        val monthly = parseGrokCreditsUsage(
            root(
                """
                {"config": {
                  "currentPeriod": {"type": "USAGE_PERIOD_TYPE_MONTHLY"},
                  "onDemandCap": {"val": 10.0}
                }}
                """.trimIndent()
            )
        )
        assertNull(monthly.weekly)
        assertEquals(10.0, monthly.onDemandCap, 0.0)

        val badDates = parseGrokCreditsUsage(
            root(
                """
                {"config": {"currentPeriod": {
                  "type": "USAGE_PERIOD_TYPE_WEEKLY",
                  "start": "bad",
                  "end": "bad"
                }}}
                """.trimIndent()
            )
        )
        // An absent creditUsagePercent means zero usage in this payload shape.
        assertEquals(0.0, badDates.weekly?.usedPercent ?: -1.0, 0.0)
        assertNull(badDates.weekly?.resetsAt)
        assertNull(badDates.weekly?.periodDurationMs)
    }

    @Test
    fun `blank missing or malformed plan name yields null`() {
        assertNull(parseGrokPlanName(root("{}")))
        assertNull(parseGrokPlanName(root("""{"subscription_tier_display": "   "}""")))
        assertNull(parseGrokPlanName(root("""{"subscription_tier_display": null}""")))
        assertNull(parseGrokPlanName(root("""{"subscription_tier_display": {"bad": 1}}""")))
        assertNull(parseGrokPlanName(root("""{"subscription_tier_display": ["bad"]}""")))
        assertEquals(
            "SuperGrok",
            parseGrokPlanName(root("""{"subscription_tier_display": " SuperGrok "}""")),
        )
    }
}
