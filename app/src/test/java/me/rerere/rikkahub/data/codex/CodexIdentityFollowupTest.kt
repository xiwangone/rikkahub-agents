package me.rerere.rikkahub.data.codex

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

/** accountId 是凭据键：空串/数字/auth 非对象一律以既有文案报错，不产出伪造身份。 */
class CodexIdentityFollowupTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun tokenWithPayload(payload: String): String =
        listOf("{}", payload, "signature")
            .joinToString(".") {
                Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray())
            }

    private fun errorMessage(payload: String): String {
        try {
            parseCodexIdentity(tokenWithPayload(payload), json)
        } catch (e: RuntimeException) {
            return e.message ?: ""
        }
        fail("expected parse failure")
        return ""
    }

    @Test
    fun `blank account id is rejected`() {
        val message = errorMessage(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"  "}}"""
        )
        assertEquals("Missing ChatGPT account ID", message)
    }

    @Test
    fun `numeric account id is rejected`() {
        val message = errorMessage(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":123}}"""
        )
        assertEquals("Missing ChatGPT account ID", message)
    }

    @Test
    fun `non object auth is rejected with same message`() {
        val message = errorMessage("""{"https://api.openai.com/auth":"nope"}""")
        assertEquals("Missing ChatGPT account ID", message)
    }

    @Test
    fun `non object claims are rejected as invalid token`() {
        val message = errorMessage("""[1,2,3]""")
        assertEquals("Invalid ID token", message)
    }

    @Test
    fun `numeric optional fields degrade to fallbacks`() {
        val identity = parseCodexIdentity(
            tokenWithPayload(
                """{"sub":42,"email":42,"name":{},"https://api.openai.com/auth":{"chatgpt_account_id":"account-1","chatgpt_user_id":42}}"""
            ),
            json,
        )
        assertEquals("account-1", identity.accountId)
        assertEquals("", identity.userId)
        assertEquals("", identity.email)
        assertEquals("OpenAI", identity.name)
    }
}
