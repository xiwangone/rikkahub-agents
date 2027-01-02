package me.rerere.rikkahub.data.ai.tools.local

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyBridgeTrailerTest {
    private fun drain(bytes: ByteArray): Triple<String, Int?, String> {
        val stderr = BoundedOutputStream(64 * 1024)
        val stream = AgyBridgeTrailerStream(ByteArrayInputStream(bytes), stderr)
        val out = stream.readBytes().toString(Charsets.UTF_8)
        return Triple(out, stream.exitCode, stderr.snapshot())
    }

    @Test
    fun `trailer carries exit code and stderr off the stream`() {
        val (out, code, err) = drain(
            "hello\n\u0000AGY_EXIT:7:5\nwarn\n".toByteArray(Charsets.UTF_8),
        )
        assertEquals("hello\n", out)
        assertEquals(7, code)
        assertEquals("warn\n", err)
    }

    @Test
    fun `interactive JSON-RPC line flushes immediately without closing stream`() {
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val stderr = BoundedOutputStream(64 * 1024)
        val stream = AgyBridgeTrailerStream(pipeIn, stderr)
        val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
        val jsonLine = """{"jsonrpc":"2.0","id":1,"result":{}}"""
        pipeOut.write("$jsonLine\n".toByteArray(Charsets.UTF_8))
        pipeOut.flush()
        // Must return immediately while the pipe is still open (no holdback deadlock).
        assertEquals(jsonLine, reader.readLine())
        // Now send the trailer split across two writes to verify prefix holdback.
        pipeOut.write("tail\n\u0000AGY_".toByteArray(Charsets.UTF_8))
        pipeOut.flush()
        assertEquals("tail", reader.readLine())
        pipeOut.write("EXIT:0:2\nok".toByteArray(Charsets.UTF_8))
        pipeOut.close()
        assertEquals(null, reader.readLine())
        assertEquals(0, stream.exitCode)
        assertEquals("ok", stderr.snapshot())
    }

    @Test
    fun `bridge handshake requires exact OK and a terminated bounded line`() {
        val accepted = readAgyHandshakeLine(ByteArrayInputStream("OK\n".toByteArray()))
        assertTrue(agyBridgeHandshakeAccepted(accepted))
        assertFalse(agyBridgeHandshakeAccepted("OK extra"))
        assertEquals(null, readAgyHandshakeLine(ByteArrayInputStream("OK".toByteArray())))
        var rejectedLongLine = false
        try {
            readAgyHandshakeLine(ByteArrayInputStream("OKx\n".toByteArray()), maxBytes = 2)
        } catch (_: java.io.IOException) {
            rejectedLongLine = true
        }
        assertTrue(rejectedLongLine)
    }

    @Test
    fun `remote diagnostics redact credential values in messages and causes`() {
        val error = AgyRemoteException(
            "authorization=Bearer remote-secret-value",
            IllegalStateException("API_TOKEN=hidden-cause-value"),
        )
        assertFalse(error.message.orEmpty().contains("remote-secret-value"))
        assertFalse(error.cause?.message.orEmpty().contains("hidden-cause-value"))
        assertFalse(redactAgyRemoteDiagnostic("API_TOKEN=tool-stderr-secret").contains("tool-stderr-secret"))
    }

    @Test
    fun `missing trailer reports unknown exit instead of guessing`() {
        val (out, code, _) = drain("plain output".toByteArray(Charsets.UTF_8))
        assertEquals("plain output", out)
        assertEquals(-1, code)
    }

    @Test
    fun `direct host check allows private and tailnet but rejects cloud metadata and public`() {
        assertTrue(agyDirectHostIsPrivate("127.0.0.1"))
        assertTrue(agyDirectHostIsPrivate("192.168.1.10"))
        assertTrue(agyDirectHostIsPrivate("100.64.5.1"))
        assertTrue(agyDirectHostIsPrivate("fd00::1"))
        assertFalse(agyDirectHostIsPrivate("169.254.169.254"))
        assertFalse(agyDirectHostIsPrivate("8.8.8.8"))
    }

    @Test
    fun `acpEffectiveCommand wraps process-per-session on POSIX`() {
        val wrapped = acpEffectiveCommand("agy acp --process-per-session", windows = false)
        assertTrue(wrapped.startsWith("if command -v agy"))
        assertTrue(wrapped.contains("exec agy acp --process-per-session;"))
        val wrappedTurbo = acpEffectiveCommand(
            "agy acp --process-per-session $ACP_TURBO_FLAG",
            windows = false,
        )
        assertTrue(wrappedTurbo.contains("exec agy acp --process-per-session $ACP_TURBO_FLAG;"))
    }

    @Test
    fun `mcp token check requires bearer scheme and head rejects duplicate headers`() {
        assertTrue(agyMcpTokenMatches("Bearer secret123", "secret123"))
        assertTrue(agyMcpTokenMatches("bearer secret123", "secret123"))
        assertFalse(agyMcpTokenMatches("secret123", "secret123"))
        assertFalse(agyMcpTokenMatches("Basic secret123", "secret123"))
        val dupRaw = (
            "POST /mcp HTTP/1.1\r\n" +
                "Authorization: Bearer tok\r\n" +
                "Authorization: Bearer tok\r\n" +
                "Content-Length: 2\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val head = agyMcpReadRequestHead(ByteArrayInputStream(dupRaw), "tok")
        assertNotNull(head)
        assertTrue(head?.malformed == true)
        assertFalse(head?.authorized == true)
    }

    @Test
    fun `permission detail keeps the full command`() {
        val longCommand = "echo " + "x".repeat(500) + " && rm -rf /tmp/example"
        val params = Json.parseToJsonElement(
            """{"toolCall":{"kind":"execute","rawInput":{"command":"$longCommand"}}}""",
        ).jsonObject
        val detail = acpPermissionDetail(params)
        assertTrue(detail.contains(longCommand))
        assertTrue(acpPermissionSummary(params, null).length <= 160)
    }
}
