package me.rerere.ai.util

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestErrorPropagationTest {
    @Test
    fun `stringSafe reads a synthetic response body`() {
        val body = object : ResponseBody() {
            private val content = Buffer().writeUtf8("upstream unavailable")

            override fun contentType() = "text/plain".toMediaType()
            override fun contentLength() = content.size
            override fun source() = content
        }

        assertEquals("upstream unavailable", body.stringSafe())
    }

    @Test
    fun `non JSON SSE response keeps status retry header and response metadata`() {
        val request = Request.Builder().url("https://example.invalid/stream").build()
        val body = object : ResponseBody() {
            private val content = Buffer().writeUtf8("gateway overloaded")

            override fun contentType() = "text/plain".toMediaType()
            override fun contentLength() = content.size
            override fun source() = content
        }
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_2)
            .code(503)
            .message("Service Unavailable")
            .header("Retry-After", "12")
            .header("X-Request-Id", "synthetic-request-42")
            .body(body)
            .build()

        val rawBody = response.body?.stringSafe()
        val error = response.sseErrorAsHttpException(rawBody)
        val metadata = error.cause as? SseHttpResponseMetadataException

        assertEquals("gateway overloaded", rawBody)
        assertEquals(503, error.statusCode)
        assertEquals(12_000L, error.retryAfterMs)
        assertTrue(error.message.orEmpty().contains("gateway overloaded"))
        assertNotNull(metadata)
        assertEquals(503, metadata?.statusCode)
        assertEquals("synthetic-request-42", metadata?.headers["X-Request-Id"])
        assertEquals(Protocol.HTTP_2, metadata?.protocol)
        assertEquals("https://example.invalid/stream", metadata?.requestUrl)
    }
}
