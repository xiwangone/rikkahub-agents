package me.rerere.rikkahub.data.vault

import okhttp3.HttpUrl.Companion.toHttpUrl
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
    fun `exact secrets sent on the call are masked longest first`() {
        val payload = "YWJ4OmZpeHR1cmUtcGFzc3dvcmQtMTIz"
        val echoed = "echo: Basic $payload and bare $payload"
        val masked = maskExactSecrets(echoed, listOf(payload, "Basic $payload"))
        assertEquals("echo: *** and bare ***", masked)
        assertEquals("unchanged", maskExactSecrets("unchanged", listOf("", "  ")))
    }

    @Test
    fun `signing hashes the final rendered body and content type`() {
        // 模板渲染后的正文才是线上正文：payload hash 必须按它计算，
        // 不能按调用方原文（含占位符）计算。
        val renderedBody = "{\"token\":\"rendered-field-value\"}"
        val prepared = prepareVaultRequest(
            VaultRequestInput(
                httpUrl = "https://acc.r2.cloudflarestorage.com/bucket".toHttpUrl(),
                cloudAkConfig = CloudAkConfig(CloudAkProfile.AWS_SIGV4, "AKIDEXAMPLE", "auto", "s3", null),
                oauth2Config = null,
                credName = "fixture",
                secret = "fixture-secret",
                method = "POST",
                url = "https://acc.r2.cloudflarestorage.com/bucket",
                body = renderedBody,
                scheme = "Bearer",
                headerName = "Authorization",
                extraHeaders = emptyMap(),
                contentType = "application/json",
            ),
        )
        assertEquals(
            CloudAkCrypto.sha256Hex(renderedBody),
            prepared.signed?.headers?.get("X-Amz-Content-Sha256"),
        )
        assertEquals("application/json", prepared.signed?.headers?.get("Content-Type"))
    }

    @Test
    fun `basic header is registered for response masking`() {
        val payload = "YWJ4OmZpeHR1cmUtcGFzc3dvcmQtMTIz"
        val prepared = prepareVaultRequest(
            VaultRequestInput(
                httpUrl = "https://api.example.com/".toHttpUrl(),
                cloudAkConfig = null,
                oauth2Config = null,
                credName = "fixture",
                secret = "fixture-password-123",
                method = "GET",
                url = "https://api.example.com/",
                body = "",
                scheme = "Bearer",
                headerName = "Authorization",
                extraHeaders = emptyMap(),
                basicHeader = "Basic $payload",
            ),
        )
        assertEquals(listOf("Basic $payload", payload), prepared.exactSecretsToMask)
        assertEquals("Basic $payload", prepared.builder.build().header("Authorization"))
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
