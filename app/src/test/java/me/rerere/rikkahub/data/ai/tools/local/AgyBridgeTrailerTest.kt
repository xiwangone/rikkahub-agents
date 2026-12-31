package me.rerere.rikkahub.data.ai.tools.local

import java.io.ByteArrayInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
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
            "hello\n\n\u0000AGY_EXIT:7:5\nwarn\n".toByteArray(Charsets.UTF_8),
        )
        assertEquals("hello\n", out)
        assertEquals(7, code)
        assertEquals("warn\n", err)
    }

    @Test
    fun `missing trailer reports unknown exit instead of guessing`() {
        val (out, code, _) = drain("plain output".toByteArray(Charsets.UTF_8))
        assertEquals("plain output", out)
        assertEquals(-1, code)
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
