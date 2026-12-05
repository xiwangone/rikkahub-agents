package me.rerere.rikkahub.data.ai.mcp.server

import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * MCP 请求体上限回归测试（纯函数，不含 IO 与 Android）。
 *
 * 关键性质：上限值 1 MB；限长读在上限内完整解码，超过上限返回 null
 *（调用方回 413），不把整段读进内存。
 */
class LocalMcpServerBodyLimitTest {

    @Test
    fun maxBodyIsOneMegabyte() {
        assertEquals(1L * 1024 * 1024, MCP_MAX_REQUEST_BODY_BYTES)
    }

    @Test
    fun smallBodyReadsFully() = runTest {
        assertEquals(
            "hello",
            readCappedText(ByteReadChannel("hello".toByteArray()), Charsets.UTF_8, 10),
        )
    }

    @Test
    fun emptyBodyReadsEmpty() = runTest {
        assertEquals(
            "",
            readCappedText(ByteReadChannel(ByteArray(0)), Charsets.UTF_8, 10),
        )
    }

    @Test
    fun bodyAtLimitReadsFully() = runTest {
        val body = "x".repeat(10)
        assertEquals(
            body,
            readCappedText(ByteReadChannel(body.toByteArray()), Charsets.UTF_8, 10),
        )
    }

    @Test
    fun bodyOverLimitReturnsNull() = runTest {
        val body = "x".repeat(11)
        assertNull(readCappedText(ByteReadChannel(body.toByteArray()), Charsets.UTF_8, 10))
    }

    @Test
    fun multibyteBodyDecodesAsUtf8() = runTest {
        val body = "你好"
        assertEquals(
            body,
            readCappedText(
                ByteReadChannel(body.toByteArray(Charsets.UTF_8)),
                Charsets.UTF_8,
                100,
            ),
        )
    }
}
