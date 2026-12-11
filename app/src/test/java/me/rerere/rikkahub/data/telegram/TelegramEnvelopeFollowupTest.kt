package me.rerere.rikkahub.data.telegram

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Test

/** 畸形信封统一收敛为 TelegramApiException，429 的 retry_after 不被形状偏差拖崩。 */
class TelegramEnvelopeFollowupTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun failure(raw: String): TelegramApiException {
        try {
            parseTelegramEnvelope(raw, "getMe", json)
        } catch (e: TelegramApiException) {
            return e
        }
        fail("expected TelegramApiException")
        throw AssertionError("unreachable")
    }

    @Test
    fun `ok envelope returns result`() {
        val result = parseTelegramEnvelope("""{"ok":true,"result":42}""", "getMe", json)
        assertEquals(JsonPrimitive(42), result)
    }

    @Test
    fun `malformed body is rejected`() {
        assertThrows(TelegramApiException::class.java) {
            parseTelegramEnvelope("not json", "getMe", json)
        }
        assertThrows(TelegramApiException::class.java) {
            parseTelegramEnvelope("""{"ok":"yes"}""", "getMe", json)
        }
    }

    @Test
    fun `non json body is malformed response`() {
        val e = failure("not json")
        assertEquals(-1, e.errorCode)
        assertEquals("malformed response for getMe", e.description)
    }

    @Test
    fun `top level array is malformed response`() {
        assertEquals(-1, failure("""[1,2]""").errorCode)
    }

    @Test
    fun `non boolean ok falls into error path`() {
        val e = failure("""{"ok":"yes","error_code":401,"description":"unauthorized"}""")
        assertEquals(401, e.errorCode)
        assertEquals("unauthorized", e.description)
    }

    @Test
    fun `malformed parameters do not hide retry error`() {
        val e = failure(
            """{"ok":false,"error_code":429,"description":"slow down","parameters":"nope"}"""
        )
        assertEquals(429, e.errorCode)
        assertNull(e.retryAfterSec)
    }

    @Test
    fun `retry after is read from well formed parameters`() {
        val e = failure(
            """{"ok":false,"error_code":429,"description":"slow down","parameters":{"retry_after":7}}"""
        )
        assertEquals(7, e.retryAfterSec)
    }

    @Test
    fun `non scalar error fields degrade`() {
        val e = failure("""{"ok":false,"error_code":{},"description":[]}""")
        assertEquals(-1, e.errorCode)
        assertEquals("unknown", e.description)
    }
}
