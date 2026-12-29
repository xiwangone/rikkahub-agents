package me.rerere.workspace.sandbox

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 云沙箱交互终端单测：shell 重连语义用假 PTY，envd PTY 协议与
 * 活动续期用假传输断言请求构造。真实服务连通性未验。
 */
class SandboxTerminalTest {

    private class FakePty(
        override val pid: Int,
        private val chunks: List<ByteArray> = emptyList(),
        private val exitCode: Int? = null,
        private val blockUntilKilled: Boolean = false,
    ) : SandboxPty {
        val writes = CopyOnWriteArrayList<ByteArray>()
        val resizes = CopyOnWriteArrayList<Pair<Int, Int>>()
        private val killedLatch = java.util.concurrent.CountDownLatch(1)

        @Volatile
        var killed = false

        @Volatile
        var disconnected = false

        override fun readOutput(onOutput: (ByteArray) -> Unit): Int {
            chunks.forEach(onOutput)
            if (blockUntilKilled) {
                killedLatch.await()
                throw IOException("killed")
            }
            // exitCode 为 null 表示连接断开（暂停/断网），shell 还在。
            return exitCode ?: throw IOException("connection closed")
        }

        override fun write(bytes: ByteArray) {
            writes += bytes
        }

        override fun resize(columns: Int, rows: Int) {
            resizes += columns to rows
        }

        override fun kill() {
            killed = true
            killedLatch.countDown()
        }

        override fun disconnect() {
            disconnected = true
        }
    }

    private fun collectOutput(shell: SandboxShell): () -> String {
        val text = StringBuffer()
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-collect").apply { isDaemon = true }
        }.execute {
            val buffer = ByteArray(1024)
            while (true) {
                val count = shell.inputStream.read(buffer)
                if (count < 0) break
                text.append(String(buffer, 0, count))
            }
        }
        return text::toString
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for: $description")
            Thread.sleep(10)
        }
    }

    @Test
    fun `disconnected terminal reconnects to the same shell on key press`() {
        val first = FakePty(pid = 7, chunks = listOf("hi".toByteArray()))
        val second = FakePty(pid = 7, exitCode = 3)
        val reconnectPids = CopyOnWriteArrayList<Int>()
        val shell = SandboxShell(
            initialPty = first,
            reconnect = { pid ->
                reconnectPids += pid
                second
            },
            onActivity = {},
            columns = 80,
            rows = 24,
        )
        val output = collectOutput(shell)
        waitUntil("disconnect notice") { "Press any key to reconnect" in output() }
        assertTrue(output().startsWith("hi"))
        // 没有按键时不重连（不唤醒沙箱）。
        Thread.sleep(100)
        assertEquals(0, reconnectPids.size)

        shell.outputStream.write("x".toByteArray())

        assertEquals(3, shell.waitFor())
        assertNull(shell.lostReason)
        assertEquals(listOf(7), reconnectPids)
        // 用来重连的按键不发给 shell。
        assertEquals(0, second.writes.size)
        // 重连后尺寸抖动一格再恢复，触发全屏程序重绘。
        assertEquals(listOf(80 to 23, 80 to 24), second.resizes)
    }

    @Test
    fun `terminal ends when the sandbox no longer exists on reconnect`() {
        val shell = SandboxShell(
            initialPty = FakePty(pid = 7),
            reconnect = { throw SandboxLostException("sbx-1") },
            onActivity = {},
            columns = 80,
            rows = 24,
        )
        val output = collectOutput(shell)
        waitUntil("disconnect notice") { "Press any key to reconnect" in output() }

        shell.outputStream.write("x".toByteArray())

        assertNull(shell.waitFor())
        assertEquals("The sandbox no longer exists", shell.lostReason)
        assertTrue(shell.connectionLost)
    }

    @Test
    fun `terminal ends when the shell is no longer running on reconnect`() {
        val shell = SandboxShell(
            initialPty = FakePty(pid = 7),
            reconnect = { throw EnvdNotFoundException("no such process") },
            onActivity = {},
            columns = 80,
            rows = 24,
        )
        val output = collectOutput(shell)
        waitUntil("disconnect notice") { "Press any key to reconnect" in output() }

        shell.outputStream.write("x".toByteArray())

        assertNull(shell.waitFor())
        assertEquals("The shell is no longer running", shell.lostReason)
    }

    @Test
    fun `activity callback is throttled across output and input`() {
        var now = 1_000_000L
        var activities = 0
        val pty = FakePty(
            pid = 7,
            chunks = listOf("a".toByteArray(), "b".toByteArray(), "c".toByteArray()),
            exitCode = null,
        )
        // readOutput 抛错前先把三块输出都发完；之后保持断开状态等待按键。
        val shell = SandboxShell(
            initialPty = pty,
            reconnect = { FakePty(pid = 7, exitCode = 0) },
            onActivity = { activities++ },
            columns = 80,
            rows = 24,
            clock = { now },
        )
        val output = collectOutput(shell)
        waitUntil("disconnect notice") { "Press any key to reconnect" in output() }
        // 同一时刻的三块输出只报一次活动。
        assertEquals(1, activities)

        now += 6_000
        shell.outputStream.write("x".toByteArray())
        waitUntil("reconnect activity") { activities == 2 }
        assertEquals(0, shell.waitFor())
    }

    @Test
    fun `close kills the shell and ends the terminal without a lost reason`() {
        val pty = FakePty(pid = 7, chunks = listOf("hi".toByteArray()), blockUntilKilled = true)
        val shell = SandboxShell(
            initialPty = pty,
            reconnect = { fail("must not reconnect"); FakePty(pid = 7) },
            onActivity = {},
            columns = 80,
            rows = 24,
        )
        collectOutput(shell)
        shell.close()
        assertTrue(pty.killed)
        assertNull(shell.lostReason)
    }

    // ---------- envd PTY 协议（假传输） ----------

    private class FakeStreamTransport(
        private val handler: (SandboxHttpRequest) -> SandboxStreamResponse,
    ) : SandboxStreamTransport {
        val requests = CopyOnWriteArrayList<SandboxHttpRequest>()

        override fun open(request: SandboxHttpRequest): SandboxStreamResponse {
            requests += request
            return handler(request)
        }
    }

    private fun frame(flags: Int, json: String): ByteArray {
        val payload = json.toByteArray(Charsets.UTF_8)
        return byteArrayOf(
            flags.toByte(),
            (payload.size ushr 24).toByte(),
            (payload.size ushr 16).toByte(),
            (payload.size ushr 8).toByte(),
            payload.size.toByte(),
        ) + payload
    }

    private fun e2bConfig(): SandboxConfig = SandboxConfig(
        providerType = SandboxProviderType.E2B,
        template = "base",
        apiKeyRef = "\$\$E2B_KEY",
    )

    @Test
    fun `openShell starts a pty and sends input resize and signal as unary rpc`() {
        val unary = CopyOnWriteArrayList<SandboxHttpRequest>()
        val transport = SandboxHttpTransport { request ->
            unary += request
            when {
                request.url == "https://api.e2b.app/sandboxes" ->
                    SandboxHttpResponse(
                        201,
                        body = """{"sandboxID":"sbx-1","envdAccessToken":"tok-1","domain":"e2b.app"}"""
                            .toByteArray(),
                    )

                request.url.endsWith("/sandboxes/sbx-1") ->
                    SandboxHttpResponse(200, body = """{"state":"running"}""".toByteArray())

                else -> SandboxHttpResponse(200, body = "{}".toByteArray())
            }
        }
        val streamIn = FakeStreamInput()
        val streams = FakeStreamTransport {
            streamIn.offer(frame(0, """{"event":{"start":{"pid":7}}}"""))
            val hi = Base64.getEncoder().encodeToString("hi".toByteArray())
            streamIn.offer(frame(0, """{"event":{"data":{"pty":"$hi"}}}"""))
            SandboxStreamResponse(200, streamIn) { streamIn.closeStream() }
        }
        val provider = E2bSandboxProvider(
            e2bConfig(),
            apiKey = "secret-key",
            transport = transport,
            streamTransport = streams,
        )
        provider.createSession("ws-1", e2bConfig())
        val shell = provider.openShell("sbx-1", columns = 80, rows = 24)
        val output = collectOutput(shell)
        waitUntil("pty output") { output().startsWith("hi") }

        val start = streams.requests.single()
        assertTrue(start.url.endsWith("/process.Process/Start"))
        assertEquals("tok-1", start.headers["X-Access-Token"])
        assertEquals("1", start.headers["Connect-Protocol-Version"])
        // 请求体是 Connect 信封：跳过 5 字节帧头解析 JSON。
        val startJson = Json.parseToJsonElement(
            requireNotNull(start.body).copyOfRange(5, start.body.size).toString(Charsets.UTF_8),
        ).jsonObject
        val size = startJson["pty"]?.jsonObject?.get("size")?.jsonObject
        assertEquals("80", size?.get("cols")?.jsonPrimitive?.content)
        assertEquals("24", size?.get("rows")?.jsonPrimitive?.content)
        val envs = startJson["process"]?.jsonObject?.get("envs")?.jsonObject
        assertEquals("xterm-256color", envs?.get("TERM")?.jsonPrimitive?.content)

        shell.outputStream.write("ls\n".toByteArray())
        waitUntil("SendInput rpc") { unary.any { it.url.endsWith("/SendInput") } }
        val sendInput = unary.first { it.url.endsWith("/SendInput") }
        val sendJson = Json.parseToJsonElement(
            requireNotNull(sendInput.body).toString(Charsets.UTF_8),
        ).jsonObject
        assertEquals("7", sendJson["process"]?.jsonObject?.get("pid")?.jsonPrimitive?.content)
        assertEquals(
            Base64.getEncoder().encodeToString("ls\n".toByteArray()),
            sendJson["input"]?.jsonObject?.get("pty")?.jsonPrimitive?.content,
        )

        shell.resize(100, 30)
        waitUntil("Update rpc") { unary.any { it.url.endsWith("/Update") } }

        shell.close()
        waitUntil("SendSignal rpc") { unary.any { it.url.endsWith("/SendSignal") } }
    }

    /** 队列假流：offer 喂帧，closeStream 后读到 EOF；不依赖写线程存活。 */
    private class FakeStreamInput : InputStream() {
        private val chunks = LinkedBlockingQueue<ByteArray>()
        private var current: ByteArray = ByteArray(0)
        private var offset: Int = 0

        fun offer(bytes: ByteArray) = chunks.put(bytes)

        fun closeStream() = chunks.put(ByteArray(0))

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            while (offset >= current.size) {
                current = chunks.take()
                offset = 0
                if (current.isEmpty()) return -1
            }
            val count = minOf(len, current.size - offset)
            current.copyInto(buffer, off, offset, offset + count)
            offset += count
            return count
        }
    }

    @Test
    fun `keepAlive renews a running sandbox but never wakes a paused one`() {
        var now = 1_000_000L
        var paused = false
        val requests = CopyOnWriteArrayList<SandboxHttpRequest>()
        val transport = SandboxHttpTransport { request ->
            requests += request
            when {
                request.url == "https://api.e2b.app/sandboxes" ->
                    SandboxHttpResponse(
                        201,
                        body = """{"sandboxID":"sbx-1","envdAccessToken":"tok-1"}""".toByteArray(),
                    )

                request.method == "GET" ->
                    SandboxHttpResponse(
                        200,
                        body = """{"state":"${if (paused) "paused" else "running"}"}""".toByteArray(),
                    )

                else -> SandboxHttpResponse(200, body = "{}".toByteArray())
            }
        }
        val provider = E2bSandboxProvider(
            e2bConfig(),
            apiKey = "k",
            transport = transport,
            clock = { now },
        )
        provider.createSession("ws-1", e2bConfig())
        fun connectCount() = requests.count { it.url.endsWith("/sandboxes/sbx-1/connect") }

        // 剩余时间充足时不续期。
        provider.keepAlive("sbx-1")
        Thread.sleep(100)
        assertEquals(0, connectCount())

        // 剩余不足闲置阈值一半（默认 300 秒）时后台续期一次。
        now += 200_000
        provider.keepAlive("sbx-1")
        waitUntil("renewal connect") { connectCount() == 1 }

        // 已暂停时即使到期也不唤醒。
        paused = true
        now += 200_000
        provider.keepAlive("sbx-1")
        Thread.sleep(200)
        assertEquals(1, connectCount())
    }

    @Test
    fun `envd frame reader distinguishes not_found end stream errors`() {
        val notFound = frame(2, """{"error":{"code":"not_found","message":"no process"}}""")
        try {
            readEnvdMessage(ByteArrayInputStream(notFound))
            fail("expected EnvdNotFoundException")
        } catch (e: EnvdNotFoundException) {
            assertEquals("no process", e.message)
        }

        val exit = frame(0, """{"event":{"end":{"exited":true}}}""") + frame(2, "{}")
        assertEquals(0, readUntilExit(ByteArrayInputStream(exit)) {})

        // 流在退出事件前结束：按断开处理，不冒充正常退出。
        try {
            readUntilExit(ByteArrayInputStream(frame(2, "{}"))) {}
            fail("expected IOException")
        } catch (_: IOException) {
            Unit
        }
    }
}
