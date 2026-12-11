package me.rerere.rikkahub.data.gemini

import java.lang.reflect.InvocationTargetException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Malformed field shapes in Gemini responses degrade to the existing fallback or fail with the
 * existing explicit message, instead of a bare cast throwing before the fallback is reached or a
 * number or boolean being read as its text form. Extracted parsers are called directly; the
 * file-private provider helpers keep the reflection pattern of the neighbouring tests.
 */
class GeminiMalformedFieldsTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val geminiProviderKt = Class.forName("me.rerere.rikkahub.data.gemini.GeminiProviderKt")

    private fun token(body: String, refreshTokenError: String? = "missing refresh") =
        parseGeminiTokenResponse(body, json, "missing access", refreshTokenError)

    private fun tokenError(body: String, refreshTokenError: String? = "missing refresh"): String {
        try {
            token(body, refreshTokenError)
            fail("expected token parsing to fail")
        } catch (e: IllegalStateException) {
            return e.message.orEmpty()
        }
        return ""
    }

    private fun obj(text: String): JsonObject = json.parseToJsonElement(text) as JsonObject

    private fun mapModels(body: String): List<Model> {
        val method = geminiProviderKt.getDeclaredMethod(
            "mapAvailableModels",
            String::class.java,
            Json::class.java,
        )
        method.isAccessible = true
        return (method.invoke(null, body, json) as List<*>).filterIsInstance<Model>()
    }

    private fun mapModelsError(body: String): String {
        try {
            mapModels(body)
            fail("expected model mapping to fail")
        } catch (e: InvocationTargetException) {
            return e.cause?.message.orEmpty()
        }
        return ""
    }

    private fun parseError(body: String): String? {
        val method = geminiProviderKt.getDeclaredMethod(
            "parseErrorMessage",
            String::class.java,
            Json::class.java,
        )
        method.isAccessible = true
        return method.invoke(null, body, json) as String?
    }

    private fun invokeRequestHelper(name: String, request: JsonObject): JsonObject {
        val method = geminiProviderKt.getDeclaredMethod(name, JsonObject::class.java)
        method.isAccessible = true
        return method.invoke(null, request) as JsonObject
    }

    // --- token response ---------------------------------------------------------------

    @Test
    fun `a malformed token response body is rejected`() {
        // Direct call: non-object and non-JSON bodies must not parse as a token set.
        for (body in listOf("[]", "123", "null", "\"text\"", "not json", "")) {
            try {
                parseGeminiTokenResponse(body, json, "missing access", "missing refresh")
                fail("expected malformed body to be rejected: $body")
            } catch (e: IllegalStateException) {
                assertEquals("Token response was malformed", e.message)
            }
        }
    }

    @Test
    fun `a well formed token response parses as before`() {
        val parsed = token(
            """{"access_token":"a","refresh_token":"r","expires_in":1800}"""
        )
        assertEquals("a", parsed.accessToken)
        assertEquals("r", parsed.refreshToken)
        assertEquals(1800L, parsed.expiresInSeconds)
    }

    @Test
    fun `a numeric string expires_in is still accepted`() {
        val parsed = token(
            """{"access_token":"a","refresh_token":"r","expires_in":"1800"}"""
        )
        assertEquals(1800L, parsed.expiresInSeconds)
    }

    @Test
    fun `a non scalar expires_in falls back to one hour`() {
        assertEquals(
            3600L,
            token("""{"access_token":"a","refresh_token":"r","expires_in":{}}""").expiresInSeconds,
        )
        assertEquals(
            3600L,
            token("""{"access_token":"a","refresh_token":"r","expires_in":[1800]}""").expiresInSeconds,
        )
        assertEquals(
            3600L,
            token("""{"access_token":"a","refresh_token":"r","expires_in":true}""").expiresInSeconds,
        )
        assertEquals(
            3600L,
            token("""{"access_token":"a","refresh_token":"r","expires_in":null}""").expiresInSeconds,
        )
    }

    @Test
    fun `a non positive expires_in falls back and a huge one clamps`() {
        assertEquals(
            3600L,
            token("""{"access_token":"a","refresh_token":"r","expires_in":-5}""").expiresInSeconds,
        )
        assertEquals(
            3600L,
            token("""{"access_token":"a","refresh_token":"r","expires_in":0}""").expiresInSeconds,
        )
        assertEquals(
            365L * 24 * 60 * 60,
            token(
                """{"access_token":"a","refresh_token":"r","expires_in":999999999999}"""
            ).expiresInSeconds,
        )
    }

    @Test
    fun `a non string access token reports the missing token message`() {
        assertEquals(
            "missing access",
            tokenError("""{"access_token":{},"refresh_token":"r"}"""),
        )
        assertEquals(
            "missing access",
            tokenError("""{"access_token":123,"refresh_token":"r"}"""),
        )
        assertEquals(
            "missing access",
            tokenError("""{"access_token":"  ","refresh_token":"r"}"""),
        )
        assertEquals(
            "missing access",
            tokenError("""{"access_token":null,"refresh_token":"r"}"""),
        )
    }

    @Test
    fun `a non string required refresh token reports the missing refresh message`() {
        assertEquals(
            "missing refresh",
            tokenError("""{"access_token":"a","refresh_token":["r"]}"""),
        )
        assertEquals(
            "missing refresh",
            tokenError("""{"access_token":"a","refresh_token":true}"""),
        )
    }

    @Test
    fun `a non string optional refresh token degrades to absent`() {
        assertNull(
            token("""{"access_token":"a","refresh_token":{}}""", refreshTokenError = null)
                .refreshToken
        )
        assertNull(
            token("""{"access_token":"a","refresh_token":""}""", refreshTokenError = null)
                .refreshToken
        )
    }

    @Test
    fun `a malformed token top level reports a malformed response`() {
        assertEquals("Token response was malformed", tokenError("""["a"]"""))
        assertEquals("Token response was malformed", tokenError("""not json"""))
        assertEquals("Token response was malformed", tokenError(""""a""""))
    }

    // --- identity ---------------------------------------------------------------------

    @Test
    fun `a well formed identity parses as before`() {
        val identity = parseGeminiIdentity("""{"email":"e@example.com","name":"E"}""", json)
        assertEquals("e@example.com", identity.email)
        assertEquals("E", identity.name)
    }

    @Test
    fun `non string identity fields degrade to empty without losing the other field`() {
        val identity = parseGeminiIdentity("""{"email":{},"name":"E"}""", json)
        assertEquals("", identity.email)
        assertEquals("E", identity.name)
        val numeric = parseGeminiIdentity("""{"email":123,"name":true}""", json)
        assertEquals("", numeric.email)
        assertEquals("", numeric.name)
    }

    @Test
    fun `a malformed identity top level degrades to an empty identity`() {
        assertEquals(GeminiIdentity(), parseGeminiIdentity("""["e"]""", json))
        assertEquals(GeminiIdentity(), parseGeminiIdentity("""not json""", json))
    }

    // --- streamed chunk error and block reason -----------------------------------------

    @Test
    fun `an absent or null streamed error reports no error`() {
        assertNull(parseGeminiStreamErrorMessage(obj("""{"response":{}}""")))
        assertNull(parseGeminiStreamErrorMessage(obj("""{"error":null}""")))
    }

    @Test
    fun `a streamed error object contributes its string message`() {
        assertEquals(
            "boom",
            parseGeminiStreamErrorMessage(obj("""{"error":{"message":"boom"}}""")),
        )
        assertEquals(
            "unknown",
            parseGeminiStreamErrorMessage(obj("""{"error":{"message":123}}""")),
        )
        assertEquals(
            "unknown",
            parseGeminiStreamErrorMessage(obj("""{"error":{"message":{}}}""")),
        )
    }

    @Test
    fun `a bare string streamed error is the message and other shapes still report`() {
        assertEquals("boom", parseGeminiStreamErrorMessage(obj("""{"error":"boom"}""")))
        assertEquals("unknown", parseGeminiStreamErrorMessage(obj("""{"error":123}""")))
        assertEquals("unknown", parseGeminiStreamErrorMessage(obj("""{"error":["boom"]}""")))
        assertEquals("unknown", parseGeminiStreamErrorMessage(obj("""{"error":"  "}""")))
    }

    @Test
    fun `a block reason reads only a string under an object prompt feedback`() {
        assertEquals(
            "SAFETY",
            geminiBlockReason(obj("""{"promptFeedback":{"blockReason":"SAFETY"}}""")),
        )
        assertNull(geminiBlockReason(obj("""{"promptFeedback":"SAFETY"}""")))
        assertNull(geminiBlockReason(obj("""{"promptFeedback":{"blockReason":{}}}""")))
        assertNull(geminiBlockReason(obj("""{"promptFeedback":{"blockReason":123}}""")))
        assertNull(geminiBlockReason(obj("""{}""")))
    }

    // --- refresh failure and error classification string guards -------------------------

    @Test
    fun `a non string refresh error code is not an authentication failure`() {
        assertFalse(
            isGeminiRefreshAuthenticationFailure(400, """{"error":{"code":"invalid_grant"}}""", json)
        )
        assertFalse(isGeminiRefreshAuthenticationFailure(400, """{"error":123}""", json))
        assertFalse(isGeminiRefreshAuthenticationFailure(400, """["invalid_grant"]""", json))
        assertTrue(
            isGeminiRefreshAuthenticationFailure(400, """{"error":"invalid_grant"}""", json)
        )
    }

    @Test
    fun `a quoted error code does not classify as a status`() {
        val classification = classifyGeminiError(
            null,
            """{"error":{"code":"429","status":"RESOURCE_EXHAUSTED"}}""",
            json,
        )
        assertNull(classification.status)
        assertFalse(classification.retryable)
    }

    @Test
    fun `non string classification fields degrade instead of reading as text`() {
        val classification = classifyGeminiError(
            429,
            """
            {"error":{"code":429,"status":123,"message":456,"details":[
              {"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":12}
            ]}}
            """.trimIndent(),
            json,
        )
        assertEquals(429, classification.status)
        assertNull(classification.reason)
        assertNull(classification.retryDelayMs)
        assertTrue(classification.retryable)
    }

    // --- project id, tier, quota ---------------------------------------------------------

    @Test
    fun `a numeric project id degrades to absent`() {
        assertNull(readProjectId(json.parseToJsonElement("""123""")))
        assertNull(readProjectId(json.parseToJsonElement("""{"id":123}""")))
        assertNull(readProjectId(json.parseToJsonElement("""true""")))
    }

    @Test
    fun `a quoted isDefault does not select a tier`() {
        assertNull(
            selectGeminiTier(obj("""{"allowedTiers":[{"id":"free","isDefault":"true"}]}"""))
        )
    }

    @Test
    fun `non string quota labels and reset time still yield the fraction`() {
        val parsed = parseGeminiQuotaUsage(
            obj(
                """
                {"models":{"a":{"quotaInfo":{
                  "remainingFraction":0.5,"resetTime":123,"windowLabel":7
                }}}}
                """.trimIndent()
            ),
            nowMillis = 1_700_000_000_000L,
        )
        assertEquals(0.5, parsed?.daily?.remainingFraction ?: -1.0, 0.0)
        assertNull(parsed?.daily?.resetsAt)
    }

    // --- available models ----------------------------------------------------------------

    @Test
    fun `malformed model fields degrade to defaults instead of dropping the list`() {
        val models = mapModels(
            """
            {"models":{"m":{
              "isInternal":{},"supportsImages":"true","supportsThinking":[],
              "displayName":123
            }}}
            """.trimIndent()
        )
        val model = models.single()
        assertEquals("m", model.displayName)
        assertEquals(listOf(Modality.TEXT), model.inputModalities)
        assertEquals(listOf(ModelAbility.TOOL), model.abilities)
    }

    @Test
    fun `a quoted isInternal does not filter a model out`() {
        val models = mapModels("""{"models":{"m":{"isInternal":"true"}}}""")
        assertEquals(listOf("m"), models.map { it.modelId })
    }

    @Test
    fun `a null models member still yields an empty list`() {
        assertTrue(mapModels("""{"models":null}""").isEmpty())
    }

    @Test
    fun `a malformed models top level reports a malformed response`() {
        assertEquals(
            "fetchAvailableModels returned a malformed response",
            mapModelsError("""["m"]"""),
        )
        assertEquals(
            "fetchAvailableModels returned a malformed response",
            mapModelsError("""{"models":["m"]}"""),
        )
        assertEquals(
            "fetchAvailableModels returned a malformed response",
            mapModelsError("""not json"""),
        )
    }

    // --- error message rendering -----------------------------------------------------------

    @Test
    fun `a bare string error renders as the message`() {
        assertEquals("boom", parseError("""{"error":"boom"}"""))
    }

    @Test
    fun `a non string error message degrades to no message`() {
        assertNull(parseError("""{"error":{"code":400,"message":123}}"""))
        assertNull(parseError("""{"error":{"code":400,"message":{}}}"""))
        assertNull(parseError("""["error"]"""))
    }

    @Test
    fun `a quoted error code renders without the code prefix`() {
        assertEquals(
            "invalid argument",
            parseError("""{"error":{"code":"400","message":"invalid argument"}}"""),
        )
    }

    @Test
    fun `non string error detail fields are skipped and numeric scalars still render`() {
        val message = parseError(
            """
            {"error":{"code":400,"message":"invalid argument","status":123,"details":[
              {"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[
                {"field":123,"description":"bad field"}
              ]},
              {"@type":456,"retryAfterSeconds":30}
            ]}}
            """.trimIndent()
        )
        assertTrue(message?.contains("description=bad field") == true)
        assertFalse(message?.contains("field=123") == true)
        assertFalse(message?.contains("status=123") == true)
        assertTrue(message?.contains("retryAfterSeconds=30") == true)
    }

    // --- thinking budget request shaping -----------------------------------------------------

    @Test
    fun `a non numeric thinking budget leaves the request untouched`() {
        val objectBudget = obj(
            """{"generationConfig":{"thinkingConfig":{"thinkingBudget":{}}}}"""
        )
        assertEquals(
            objectBudget,
            invokeRequestHelper("raiseThinkingBudgetToClaudeFloor", objectBudget),
        )
        assertEquals(
            objectBudget,
            invokeRequestHelper("raiseMaxTokensAboveThinkingBudget", objectBudget),
        )
        val stringBudget = obj(
            """{"generationConfig":{"thinkingConfig":{"thinkingBudget":"100"}}}"""
        )
        assertEquals(
            stringBudget,
            invokeRequestHelper("raiseThinkingBudgetToClaudeFloor", stringBudget),
        )
    }

    @Test
    fun `a non numeric max output tokens is raised above the budget`() {
        val request = obj(
            """
            {"generationConfig":{
              "thinkingConfig":{"thinkingBudget":8000},"maxOutputTokens":{}
            }}
            """.trimIndent()
        )
        val raised = invokeRequestHelper("raiseMaxTokensAboveThinkingBudget", request)
        val maxTokens = (raised["generationConfig"] as JsonObject)["maxOutputTokens"]
        assertEquals(8000 + 8192, maxTokens.geminiIntOrNull())
    }
}
