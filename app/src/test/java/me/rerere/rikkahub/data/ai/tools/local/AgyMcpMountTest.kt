package me.rerere.rikkahub.data.ai.tools.local

import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyMcpMountTest {
    private class FakeTools : AgyMcpTools {
        override suspend fun memorySearch(query: String, limit: Int): String =
            "memory:$query:$limit"

        override suspend fun vaultList(query: String): String = "vault-list:$query"

        override suspend fun vaultDescribe(name: String): String = "vault-describe:$name"
    }

    private fun request(json: String): JsonObject =
        Json.parseToJsonElement(json).jsonObject

    @Test
    fun initializeAndToolsList() = runBlocking {
        val init = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}"""),
            FakeTools(),
        )
        val result = init?.get("result")?.jsonObject
        assertEquals("yao", result?.get("serverInfo")?.jsonObject?.get("name")?.jsonPrimitive?.content)
        val list = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}"""),
            FakeTools(),
        )
        val tools = list?.get("result")?.jsonObject?.get("tools")?.jsonArray
        assertEquals(3, tools?.size)
        val names = tools?.map { it.jsonObject["name"]?.jsonPrimitive?.content }
        assertEquals(listOf("memory_search", "vault_list", "vault_describe"), names)
    }

    @Test
    fun toolsCallRoutesAndCapsLimit() = runBlocking {
        val call = agyMcpHandle(
            request(
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"memory_search","arguments":{"query":"eos","limit":999}}}""",
            ),
            FakeTools(),
        )
        val text = call?.get("result")?.jsonObject?.get("content")?.jsonArray
            ?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
        assertEquals("memory:eos:20", text)
    }

    @Test
    fun unknownToolAndNotification() = runBlocking {
        val unknown = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"vault_value"}}"""),
            FakeTools(),
        )
        assertTrue(unknown?.containsKey("error") == true)
        val notification = agyMcpHandle(
            request("""{"jsonrpc":"2.0","method":"notifications/initialized"}"""),
            FakeTools(),
        )
        assertNull(notification)
    }

    @Test
    fun rejectsMalformedJsonRpcAndToolArgumentShapes() = runBlocking {
        val wrongVersion = agyMcpHandle(
            request("""{"jsonrpc":"1.0","id":1,"method":"tools/list"}"""),
            FakeTools(),
        )
        assertTrue(wrongVersion?.containsKey("error") == true)
        val badParams = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":[]}"""),
            FakeTools(),
        )
        assertTrue(badParams?.containsKey("error") == true)
        val badArguments = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"memory_search","arguments":[]}}"""),
            FakeTools(),
        )
        assertTrue(badArguments?.containsKey("error") == true)
        val badQuery = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"memory_search","arguments":{"query":7}}}"""),
            FakeTools(),
        )
        assertTrue(badQuery?.containsKey("error") == true)
        val badLimit = agyMcpHandle(
            request("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"memory_search","arguments":{"query":"x","limit":"10"}}}"""),
            FakeTools(),
        )
        assertTrue(badLimit?.containsKey("error") == true)
    }

    @Test
    fun serversEntryCarriesBearerHeader() {
        val entry = agyMcpServersEntry("http://127.0.0.1:1234/mcp", "tok")
        assertEquals("http", entry["type"]?.jsonPrimitive?.content)
        val header = (entry["headers"] as JsonArray).first().jsonObject
        assertEquals("Bearer tok", header["value"]?.jsonPrimitive?.content)
        val params = acpSessionNewParams("cwd", JsonArray(listOf(entry)))
        assertEquals(1, (params["mcpServers"] as JsonArray).size)
        val bare = acpSessionNewParams("cwd")
        assertEquals(0, (bare["mcpServers"] as JsonArray).size)
    }

    @Test
    fun tokenMatchesConstantTimeShape() {
        assertTrue(agyMcpTokenMatches("Bearer abc", "abc"))
        assertFalse(agyMcpTokenMatches("Bearer abd", "abc"))
        assertFalse(agyMcpTokenMatches("", "abc"))
    }

    @Test
    fun nonAsciiBodyReadByByteCount() {
        // CJK query: UTF-8 byte count exceeds char count, so a char-count
        // read against Content-Length would block for bytes that never come.
        val query = "\u4e2d\u6587\u8bb0\u5fc6\u67e5\u8be2"
        val body = """{"jsonrpc":"2.0","id":5,"method":"tools/call",""" +
            """"params":{"name":"memory_search","arguments":{"query":"$query"}}}"""
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        assertTrue(bodyBytes.size > body.length)
        val head = "POST /mcp HTTP/1.1\r\nAuthorization: Bearer tok\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n\r\n"
        val input = ByteArrayInputStream(head.toByteArray(Charsets.UTF_8) + bodyBytes)
        val parsedHead = agyMcpReadRequestHead(input, "tok")
        assertEquals("POST /mcp HTTP/1.1", parsedHead?.requestLine)
        assertEquals(bodyBytes.size, parsedHead?.contentLength)
        assertTrue(parsedHead?.authorized == true)
        val read = agyMcpReadBodyBytes(input, parsedHead?.contentLength ?: 0)
        assertEquals(body, read.toString(Charsets.UTF_8))
        assertEquals(0, input.available())
    }

    @Test
    fun asciiBodyAndShortEofRead() {
        val body = """{"jsonrpc":"2.0","id":6,"method":"ping"}"""
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val head = "POST /mcp HTTP/1.1\nContent-Length: ${bodyBytes.size}\n\n"
        val input = ByteArrayInputStream(head.toByteArray(Charsets.UTF_8) + bodyBytes)
        val parsedHead = agyMcpReadRequestHead(input, "tok")
        assertEquals(bodyBytes.size, parsedHead?.contentLength)
        assertFalse(parsedHead?.authorized == true)
        assertEquals(
            body,
            agyMcpReadBodyBytes(input, bodyBytes.size).toString(Charsets.UTF_8),
        )
        val short = agyMcpReadBodyBytes(ByteArrayInputStream(bodyBytes), bodyBytes.size + 10)
        assertEquals(bodyBytes.size, short.size)
    }

    @Test
    fun trashedDetectionFromMeta() {
        assertTrue(agyMcpIsTrashed("""{"trashed_at":"123"}"""))
        assertFalse(agyMcpIsTrashed("""{"endpoint":"https://example.com"}"""))
        assertFalse(agyMcpIsTrashed(""))
    }

    @Test
    fun httpServerRejectsAdversarialRequestsAndUnwindsOnClose() {
        val server = AgyMcpHttpServer(FakeTools())
        server.start()
        try {
            fun rawRequest(payload: String): String {
                java.net.Socket("127.0.0.1", server.port).use { sock ->
                    sock.soTimeout = 3_000
                    sock.getOutputStream().write(payload.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                    return sock.getInputStream().readBytes().toString(Charsets.UTF_8)
                }
            }
            val tok = server.token
            assertTrue(rawRequest("GET /mcp HTTP/1.1\r\nAuthorization: Bearer $tok\r\n\r\n").startsWith("HTTP/1.1 405"))
            assertTrue(rawRequest("POST /wrong HTTP/1.1\r\nAuthorization: Bearer $tok\r\nContent-Length: 2\r\n\r\n{}").startsWith("HTTP/1.1 404"))
            assertTrue(rawRequest("POST /mcp HTTP/1.1\r\nContent-Length: 2\r\n\r\n{}").startsWith("HTTP/1.1 401"))
            assertTrue(rawRequest("POST /mcp HTTP/1.1\r\nAuthorization: $tok\r\nContent-Length: 2\r\n\r\n{}").startsWith("HTTP/1.1 401"))
            assertTrue(
                rawRequest("POST /mcp HTTP/1.1\r\nAuthorization: Bearer bad\r\nAuthorization: Bearer $tok\r\nContent-Length: 2\r\n\r\n{}")
                    .startsWith("HTTP/1.1 401"),
            )
            val dupCl = rawRequest("POST /mcp HTTP/1.1\r\nAuthorization: Bearer $tok\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\n{}")
            assertTrue(dupCl.startsWith("HTTP/1.1 401") || dupCl.startsWith("HTTP/1.1 400"))
            assertTrue(rawRequest("POST /mcp HTTP/1.1\r\nAuthorization: Bearer $tok\r\nContent-Length: 9999999\r\n\r\n").startsWith("HTTP/1.1 413"))

            // Hold all 8 concurrency slots, then confirm excess connections get 503 immediately.
            val held = (1..8).map {
                java.net.Socket("127.0.0.1", server.port).also { s ->
                    s.soTimeout = 3_000
                    s.getOutputStream().write("POST /mcp HTTP/1.1\r\n".toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
            try {
                Thread.sleep(150)
                val busy = rawRequest("POST /mcp HTTP/1.1\r\nAuthorization: Bearer $tok\r\nContent-Length: 2\r\n\r\n{}")
                assertTrue("Expected 503, got: $busy", busy.startsWith("HTTP/1.1 503"))
                // Closing the server must unwind blocked client sockets immediately (not 30s).
                val t0 = System.nanoTime()
                server.close()
                val eofRead = runCatching { held.first().getInputStream().read() }.getOrDefault(-1)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000
                assertTrue("Expected EOF or reset on close, got $eofRead", eofRead == -1)
                assertTrue("Expected immediate unwind, took ${elapsedMs}ms", elapsedMs < 2_500)
            } finally {
                held.forEach { runCatching { it.close() } }
            }
        } finally {
            server.close()
        }
    }
}
