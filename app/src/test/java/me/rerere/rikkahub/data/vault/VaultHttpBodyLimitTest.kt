package me.rerere.rikkahub.data.vault

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * vault_http_exec 响应体处理：流式限读 + 先遮罩后截断。
 * 先截断会把跨截断点的秘密切成两半，精确替换认不出，半截会原样进输出。
 */
class VaultHttpBodyLimitTest {

    private fun responseOf(body: String): Response = Response.Builder()
        .request(Request.Builder().url("https://api.example.com/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("text/plain; charset=utf-8".toMediaType()))
        .build()

    @Test
    fun `bounded read caps at the byte limit and reports truncation`() {
        val big = "x".repeat(MAX_RESPONSE_READ_BYTES + 5000)
        val (text, truncated) = readBoundedBody(responseOf(big))
        assertEquals(MAX_RESPONSE_READ_BYTES, text.length)
        assertTrue(truncated)
    }

    @Test
    fun `small body is read whole without truncation flag`() {
        val (text, truncated) = readBoundedBody(responseOf("hello"))
        assertEquals("hello", text)
        assertFalse(truncated)
    }

    @Test
    fun `secret crossing the display limit is masked before truncation`() {
        val secret = "fixture-secret-value-1234567890"
        // 秘密横跨 8192 展示上限：先截断的话前半截会原样露出。
        val body = "a".repeat(8180) + secret + "b".repeat(100)
        val masked = SecretMasker.mask(body, listOf(SecretRule(secret, exact = true)))
        val shown = truncateMaskedBody(masked, streamTruncated = false)
        assertFalse(shown.contains(secret.take(12)))
        assertTrue(shown.contains("***"))
        assertTrue(shown.endsWith("[truncated]"))
    }

    @Test
    fun `header names are validated as tokens`() {
        assertTrue(isValidHeaderName("Authorization"))
        assertTrue(isValidHeaderName("X-Api-Key"))
        assertFalse(isValidHeaderName(""))
        assertFalse(isValidHeaderName("X Api Key"))
        assertFalse(isValidHeaderName("X-Api-Key\r\nInjected: 1"))
        assertFalse(isValidHeaderName("X:Key"))
    }
}
