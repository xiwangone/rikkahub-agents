package me.rerere.rikkahub.data.network

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpProtocolModeTest {

    @Test
    fun `auto prefers http2 and falls back to http1`() {
        assertEquals(
            listOf(Protocol.HTTP_2, Protocol.HTTP_1_1),
            HttpProtocolMode.AUTO.protocols(),
        )
    }

    @Test
    fun `forced mode is http1 only`() {
        assertEquals(listOf(Protocol.HTTP_1_1), HttpProtocolMode.HTTP_1_1.protocols())
    }

    @Test
    fun `both modes build a client`() {
        // 只给 [h2] 时 OkHttp 构建直接抛错，所以不存在强制 HTTP/2 档；
        // 两档的协议列表都必须能真正构建出客户端。
        HttpProtocolMode.entries.forEach { mode ->
            val client = OkHttpClient.Builder().protocols(mode.protocols()).build()
            assertEquals(mode.protocols(), client.protocols)
        }
    }

    @Test
    fun `storage value round trip and unknown falls back to auto`() {
        assertEquals(HttpProtocolMode.AUTO, HttpProtocolMode.fromStorageValue("auto"))
        assertEquals(HttpProtocolMode.HTTP_1_1, HttpProtocolMode.fromStorageValue("http1_1"))
        assertEquals(HttpProtocolMode.AUTO, HttpProtocolMode.fromStorageValue(null))
        assertEquals(HttpProtocolMode.AUTO, HttpProtocolMode.fromStorageValue(""))
        assertEquals(HttpProtocolMode.AUTO, HttpProtocolMode.fromStorageValue("http3"))
    }

    @Test
    fun `alt svc http3 detection`() {
        assertTrue(altSvcAdvertisesHttp3("h3=\":443\"; ma=86400"))
        assertTrue(altSvcAdvertisesHttp3("h3-29=\":443\", h2=\":443\""))
        assertTrue(altSvcAdvertisesHttp3("H3=\":443\""))
        assertFalse(altSvcAdvertisesHttp3("h2=\":443\""))
        assertFalse(altSvcAdvertisesHttp3("clear"))
        assertFalse(altSvcAdvertisesHttp3(null))
        assertFalse(altSvcAdvertisesHttp3(""))
        assertFalse(altSvcAdvertisesHttp3("h30=\":443\""))
    }

    @Test
    fun `cache dedupes unchanged and reports changes`() {
        var now = 1_000L
        val cache = HttpProtocolObservationCache(clock = { now })
        assertEquals(
            HttpProtocolRecordResult.NEW,
            cache.record("api.example.com", Protocol.HTTP_2, altSvcHttp3 = false),
        )
        now += 1_000
        assertEquals(
            HttpProtocolRecordResult.UNCHANGED,
            cache.record("api.example.com", Protocol.HTTP_2, altSvcHttp3 = false),
        )
        assertEquals(
            HttpProtocolRecordResult.CHANGED,
            cache.record("api.example.com", Protocol.HTTP_1_1, altSvcHttp3 = false),
        )
        assertEquals(
            HttpProtocolRecordResult.CHANGED,
            cache.record("api.example.com", Protocol.HTTP_1_1, altSvcHttp3 = true),
        )
        val snapshot = cache.snapshot()
        assertEquals(1, snapshot.size)
        assertEquals(Protocol.HTTP_1_1, snapshot.single().protocol)
        assertTrue(snapshot.single().altSvcHttp3)
    }

    @Test
    fun `cache expires entries after ttl`() {
        var now = 0L
        val cache = HttpProtocolObservationCache(ttlMs = 10_000, clock = { now })
        cache.record("a.example.com", Protocol.HTTP_2, altSvcHttp3 = false)
        now = 10_001
        assertTrue(cache.snapshot().isEmpty())
        assertEquals(
            HttpProtocolRecordResult.NEW,
            cache.record("a.example.com", Protocol.HTTP_2, altSvcHttp3 = false),
        )
    }

    @Test
    fun `cache is bounded and keeps most recent`() {
        var now = 0L
        val cache = HttpProtocolObservationCache(maxEntries = 2, clock = { ++now })
        cache.record("a.example.com", Protocol.HTTP_2, altSvcHttp3 = false)
        cache.record("b.example.com", Protocol.HTTP_2, altSvcHttp3 = false)
        cache.record("c.example.com", Protocol.HTTP_1_1, altSvcHttp3 = false)
        val hosts = cache.snapshot().map { it.host }
        assertEquals(listOf("c.example.com", "b.example.com"), hosts)
    }

    @Test
    fun `http2 failures accumulate and survive later success`() {
        var now = 0L
        val cache = HttpProtocolObservationCache(clock = { ++now })
        cache.record("api.example.com", Protocol.HTTP_2, altSvcHttp3 = false)
        assertEquals(1, cache.recordHttp2Failure("api.example.com"))
        assertEquals(2, cache.recordHttp2Failure("api.example.com"))
        cache.record("api.example.com", Protocol.HTTP_2, altSvcHttp3 = false)
        assertEquals(2, cache.snapshot().single().http2FailureCount)
    }

    @Test
    fun `http2 failure classification`() {
        assertTrue(isHttp2Failure(IOException("stream was reset: CANCEL")))
        assertTrue(isHttp2Failure(IOException("stream was reset: PROTOCOL_ERROR")))
        assertFalse(isHttp2Failure(IOException("Unable to resolve host")))
        assertFalse(isHttp2Failure(IOException("connect timed out")))
        assertFalse(isHttp2Failure(IOException()))
    }
}
