package me.rerere.workspace.sandbox

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 外部云沙箱协议层 mock 测试：无真实 key，只断言请求构造与响应解析。
 * 实连（计费、连通性、模板可用性）未验，见交付说明未验项。
 */
class E2bSandboxProtocolTest {

    private class MockTransport(
        private val handler: (SandboxHttpRequest) -> SandboxHttpResponse,
    ) : SandboxHttpTransport {
        val requests = mutableListOf<SandboxHttpRequest>()

        override fun execute(request: SandboxHttpRequest): SandboxHttpResponse {
            requests += request
            return handler(request)
        }
    }

    private fun jsonResponse(status: Int, body: String): SandboxHttpResponse =
        SandboxHttpResponse(status, body = body.toByteArray(Charsets.UTF_8))

    private fun e2bConfig(
        allowPublicTraffic: Boolean = false,
        endpoint: String? = null,
    ): SandboxConfig = SandboxConfig(
        providerType = SandboxProviderType.E2B,
        endpoint = endpoint,
        template = "base",
        allowPublicTraffic = allowPublicTraffic,
        apiKeyRef = "\$\$E2B_KEY",
    )

    @Test
    fun `e2b create always sends allowPublicTraffic and secure`() {
        val transport = MockTransport {
            jsonResponse(201, """{"sandboxID":"sbx-1","envdAccessToken":"tok-1","domain":"e2b.app"}""")
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "secret-key", transport = transport)
        val session = provider.createSession("ws-1", e2bConfig())
        assertEquals("sbx-1", session.id)
        assertEquals(SandboxSessionState.RUNNING, session.state)

        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://api.e2b.app/sandboxes", request.url)
        assertEquals("secret-key", request.headers["X-API-Key"])
        assertFalse(request.url.contains("secret-key"))
        val body = Json.parseToJsonElement(requireNotNull(request.body).toString(Charsets.UTF_8)).jsonObject
        assertEquals("base", body["templateID"]?.jsonPrimitive?.content)
        assertEquals(true, body["secure"]?.jsonPrimitive?.booleanOrNull)
        // 必传且默认 false：不传时部分平台默认公开端口。
        val network = body["network"]?.jsonObject
        assertEquals(false, network?.get("allowPublicTraffic")?.jsonPrimitive?.booleanOrNull)
        assertEquals(
            "pause",
            body["lifecycle"]?.jsonObject?.get("onTimeout")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `e2b create sends allowPublicTraffic true only when configured`() {
        val transport = MockTransport { request ->
            if (request.method == "GET") {
                jsonResponse(200, """{"state":"running"}""")
            } else {
                jsonResponse(201, """{"sandboxID":"sbx-2","envdAccessToken":"tok"}""")
            }
        }
        val config = e2bConfig(allowPublicTraffic = true)
        val provider = E2bSandboxProvider(config, apiKey = "k", transport = transport)
        provider.createSession("ws-1", config)
        val body = Json.parseToJsonElement(
            requireNotNull(transport.requests.single().body).toString(Charsets.UTF_8),
        ).jsonObject
        assertEquals(
            true,
            body["network"]?.jsonObject?.get("allowPublicTraffic")?.jsonPrimitive?.booleanOrNull,
        )
        // 开启时端口映射才产生公网地址。
        val mapping = provider.declarePortMapping("sbx-2", 8080)
        assertEquals("https://8080-sbx-2.e2b.app", mapping.publicUrl)
    }

    @Test
    fun `port mapping has no public url when public traffic is off`() {
        val transport = MockTransport {
            jsonResponse(201, """{"sandboxID":"sbx-3","envdAccessToken":"tok"}""")
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        provider.createSession("ws-1", e2bConfig())
        val mapping = provider.declarePortMapping("sbx-3", 3000)
        assertNull(mapping.publicUrl)
    }

    @Test
    fun `qwen dialect uses bearer auth legacy path and requires template`() {
        val transport = MockTransport { request ->
            when {
                request.url.endsWith("/v1/sandbox") ->
                    jsonResponse(201, """{"sandboxId":"q-1","envdAccessToken":"qtok"}""")

                else -> jsonResponse(200, """{"state":"running"}""")
            }
        }
        val config = SandboxConfig(
            providerType = SandboxProviderType.QWEN,
            template = "my-template",
            apiKeyRef = "\$\$QWEN_KEY",
        )
        val provider = E2bSandboxProvider(config, apiKey = "qkey", transport = transport)
        val session = provider.createSession("ws-1", config)
        assertEquals("q-1", session.id)
        val request = transport.requests.first()
        assertTrue(request.url.endsWith("/v1/sandbox"))
        assertEquals("Bearer qkey", request.headers["Authorization"])
        assertNull(request.headers["X-API-Key"])
        val body = Json.parseToJsonElement(requireNotNull(request.body).toString(Charsets.UTF_8)).jsonObject
        assertEquals("my-template", body["templateID"]?.jsonPrimitive?.content)
        // 千问同样必传 allowPublicTraffic（不传默认公开的坑）。
        assertEquals(
            false,
            body["network"]?.jsonObject?.get("allowPublicTraffic")?.jsonPrimitive?.booleanOrNull,
        )
        // 千问不支持 lifecycle 声明，不发送。
        assertNull(body["lifecycle"])

        // 模板需用户自建：缺模板建档即拒绝。
        try {
            SandboxConfig(
                providerType = SandboxProviderType.QWEN,
                apiKeyRef = "\$\$QWEN_KEY",
            )
            fail("QWEN config without template must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(requireNotNull(expected.message).contains("template"))
        }
    }

    @Test
    fun `qwen pause 500 is confirmed by state recheck`() {
        var stateCalls = 0
        val transport = MockTransport { request ->
            when {
                request.url.endsWith("/pause") -> jsonResponse(500, "internal error")
                request.method == "GET" -> {
                    stateCalls++
                    jsonResponse(200, """{"state":"paused"}""")
                }

                else -> jsonResponse(200, "{}")
            }
        }
        val config = SandboxConfig(
            providerType = SandboxProviderType.QWEN,
            template = "tpl",
            apiKeyRef = "\$\$QWEN_KEY",
        )
        val provider = E2bSandboxProvider(config, apiKey = "k", transport = transport)
        val paused = provider.pauseSession("q-9")
        assertEquals(SandboxSessionState.PAUSED, paused.state)
        assertEquals(1, stateCalls)
    }

    @Test
    fun `qwen pause 500 with still running state throws`() {
        val transport = MockTransport { request ->
            when {
                request.url.endsWith("/pause") -> jsonResponse(500, "boom")
                request.method == "GET" -> jsonResponse(200, """{"state":"running"}""")
                else -> jsonResponse(200, "{}")
            }
        }
        val config = SandboxConfig(
            providerType = SandboxProviderType.QWEN,
            template = "tpl",
            apiKeyRef = "\$\$QWEN_KEY",
        )
        val provider = E2bSandboxProvider(config, apiKey = "k", transport = transport)
        try {
            provider.pauseSession("q-9")
            fail("pause failure must be explicit")
        } catch (expected: SandboxApiException) {
            assertEquals(500, expected.status)
        }
    }

    @Test
    fun `lost session is explicit and never auto recreated`() {
        val transport = MockTransport { jsonResponse(404, "not found") }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        assertEquals(SandboxSessionState.LOST, provider.sessionState("gone"))
        try {
            provider.execute("gone", "echo hi", ".", 5_000, null, emptyMap())
            fail("lost session must throw SandboxLostException")
        } catch (expected: SandboxLostException) {
            assertEquals("gone", expected.sessionId)
        }
        // 不自动重跑：全程没有创建会话的请求。
        assertTrue(transport.requests.none { it.method == "POST" && it.url.endsWith("/sandboxes") })
        // 终止已丢失会话视为已终止，不抛错（删除工作区可重复调用）。
        provider.terminateSession("gone")
    }

    @Test
    fun `custom endpoint plain http only for loopback and private hosts`() {
        // 公网 http 拒绝（key 明文过公网）。
        try {
            SandboxConfig(
                providerType = SandboxProviderType.CUSTOM,
                endpoint = "http://sandbox.example.com",
                apiKeyRef = "\$\$CUSTOM_KEY",
            )
            fail("public http endpoint must be rejected")
        } catch (expected: SandboxConfigException) {
            assertTrue(requireNotNull(expected.message).contains("https"))
        }
        // 回环/私网 http 放行，公网 https 放行。
        SandboxConfig(
            providerType = SandboxProviderType.CUSTOM,
            endpoint = "http://127.0.0.1:8080",
            apiKeyRef = "\$\$CUSTOM_KEY",
        )
        SandboxConfig(
            providerType = SandboxProviderType.CUSTOM,
            endpoint = "http://192.168.1.10:8080",
            apiKeyRef = "\$\$CUSTOM_KEY",
        )
        SandboxConfig(
            providerType = SandboxProviderType.CUSTOM,
            endpoint = "https://sandbox.example.com",
            apiKeyRef = "\$\$CUSTOM_KEY",
        )
        assertTrue(isLoopbackOrPrivateHost("localhost"))
        assertTrue(isLoopbackOrPrivateHost("172.20.0.5"))
        assertFalse(isLoopbackOrPrivateHost("172.32.0.5"))
        assertFalse(isLoopbackOrPrivateHost("169.254.169.254"))
        assertFalse(isLoopbackOrPrivateHost("8.8.8.8"))
    }

    @Test
    fun `malicious envd domain is rejected before building URL`() {
        val transport = MockTransport { req ->
            if (req.method == "POST" && req.url.endsWith("/sandboxes")) {
                jsonResponse(201, """{"sandboxID":"sbx-1","envdAccessToken":"tok","domain":"evil.com/path#"}""")
            } else {
                jsonResponse(200, """{"state":"running"}""")
            }
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        provider.createSession("ws-1", e2bConfig())
        try {
            provider.readFile("sbx-1", "a.txt")
            fail("malicious domain must throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(requireNotNull(expected.message).contains("Invalid sandbox envd domain"))
        }
    }

    @Test
    fun `api key is redacted from error messages`() {
        val transport = MockTransport {
            jsonResponse(401, "bad key secret-key rejected")
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "secret-key", transport = transport)
        try {
            provider.createSession("ws-1", e2bConfig())
            fail("401 must throw")
        } catch (expected: SandboxApiException) {
            assertFalse(requireNotNull(expected.message).contains("secret-key"))
            assertTrue(requireNotNull(expected.message).contains("***"))
        }
    }

    @Test
    fun `envd execute parses connect frames and sends access token`() {
        val stdoutB64 = Base64.getEncoder().encodeToString("hello\n".toByteArray())
        val frames = encodeConnectEnvelope(
            """{"event":{"start":{"pid":42}}}""".toByteArray(),
        ) + encodeConnectEnvelope(
            """{"event":{"data":{"stdout":"$stdoutB64"}}}""".toByteArray(),
        ) + encodeConnectEnvelope(
            """{"event":{"end":{"exitCode":0}}}""".toByteArray(),
        )
        val transport = MockTransport { request ->
            when {
                request.url.endsWith("/sandboxes") ->
                    jsonResponse(201, """{"sandboxID":"sbx-1","envdAccessToken":"tok-1","domain":"e2b.app"}""")

                request.method == "GET" -> jsonResponse(200, """{"state":"running"}""")
                request.url.contains("/process.Process/Start") ->
                    SandboxHttpResponse(200, body = frames)

                else -> jsonResponse(200, "{}")
            }
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        provider.createSession("ws-1", e2bConfig())
        val result = provider.execute("sbx-1", "echo hello", ".", 5_000, null, mapOf("A" to "B"))
        assertEquals(0, result.exitCode)
        assertEquals("hello\n", result.stdout)

        val envdRequest = transport.requests.last()
        assertEquals("https://49983-sbx-1.e2b.app/process.Process/Start", envdRequest.url)
        assertEquals("tok-1", envdRequest.headers["X-Access-Token"])
        assertEquals("application/connect+json", envdRequest.headers["Content-Type"])
        // 请求体是信封帧：首字节 flag、随后大端长度与载荷一致。
        val body = requireNotNull(envdRequest.body)
        assertEquals(0, body[0].toInt())
        val length = ((body[1].toInt() and 0xFF) shl 24) or
            ((body[2].toInt() and 0xFF) shl 16) or
            ((body[3].toInt() and 0xFF) shl 8) or
            (body[4].toInt() and 0xFF)
        assertEquals(body.size - 5, length)
        val payload = Json.parseToJsonElement(
            body.copyOfRange(5, body.size).toString(Charsets.UTF_8),
        ).jsonObject
        val process = payload["process"]?.jsonObject
        assertEquals("/bin/bash", process?.get("cmd")?.jsonPrimitive?.content)
        assertEquals(
            "B",
            process?.get("envs")?.jsonObject?.get("A")?.jsonPrimitive?.content,
        )
        assertEquals("/home/user", process?.get("cwd")?.jsonPrimitive?.content)
    }

    @Test
    fun `envd file read write use files endpoint with absolute path`() {
        val transport = MockTransport { request ->
            when {
                request.url.endsWith("/sandboxes") ->
                    jsonResponse(201, """{"sandboxID":"sbx-1","envdAccessToken":"tok-1"}""")

                request.method == "GET" && request.url.contains("/files") ->
                    SandboxHttpResponse(200, body = "content".toByteArray())

                request.method == "GET" -> jsonResponse(200, """{"state":"running"}""")
                request.method == "POST" && request.url.contains("/files") ->
                    jsonResponse(200, "{}")

                else -> jsonResponse(200, "{}")
            }
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        provider.createSession("ws-1", e2bConfig())
        provider.writeFile("sbx-1", "notes/a.txt", "content".toByteArray())
        val writeRequest = transport.requests.last { it.url.contains("/files") }
        assertTrue(writeRequest.url.contains("path=%2Fhome%2Fuser%2Fnotes%2Fa.txt"))
        assertEquals("tok-1", writeRequest.headers["X-Access-Token"])
        val read = provider.readFile("sbx-1", "notes/a.txt")
        assertEquals("content", read.toString(Charsets.UTF_8))
        // 越界路径拒绝，不发请求。
        try {
            provider.readFile("sbx-1", "../etc/passwd")
            fail("escaping path must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(requireNotNull(expected.message).contains("escapes"))
        }
    }

    @Test
    fun `paused session auto resumes on execute`() {
        var resumed = false
        val frames = encodeConnectEnvelope(
            """{"event":{"end":{"exitCode":0}}}""".toByteArray(),
        )
        val transport = MockTransport { request ->
            when {
                request.url.endsWith("/connect") -> {
                    resumed = true
                    jsonResponse(200, """{"envdAccessToken":"tok-2"}""")
                }

                request.method == "GET" -> jsonResponse(200, """{"state":"paused"}""")
                request.url.contains("/process.Process/Start") ->
                    SandboxHttpResponse(200, body = frames)

                else -> jsonResponse(200, "{}")
            }
        }
        val provider = E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        val result = provider.execute("sbx-paused", "true", ".", 5_000, null, emptyMap())
        assertEquals(0, result.exitCode)
        assertTrue(resumed)
    }

    @Test
    fun `idle tracker polls due sessions once`() {
        val tracker = SandboxIdleTracker()
        tracker.touch("a", idleTimeoutSeconds = 300, nowMs = 0)
        tracker.touch("b", idleTimeoutSeconds = 0, nowMs = 0)
        assertFalse(tracker.isTracked("b"))
        assertEquals(emptyList<String>(), tracker.pollDue(nowMs = 299_000))
        assertEquals(listOf("a"), tracker.pollDue(nowMs = 300_000))
        // 已移出登记，不重复返回。
        assertEquals(emptyList<String>(), tracker.pollDue(nowMs = 600_000))
        // 活动刷新后重新计时。
        tracker.touch("a", idleTimeoutSeconds = 300, nowMs = 600_000)
        assertEquals(emptyList<String>(), tracker.pollDue(nowMs = 800_000))
        assertEquals(100_000L, tracker.nextDueInMillis(nowMs = 800_000))
    }

    @Test
    fun `stdin is wrapped via base64 pipe`() {
        val wrapped = wrapStdin("cat", "hi".toByteArray())
        assertTrue(wrapped.contains(Base64.getEncoder().encodeToString("hi".toByteArray())))
        assertTrue(wrapped.contains("base64 -d"))
        assertTrue(wrapped.contains("'cat'"))
    }

    @Test
    fun `transport never follows redirects with credentials`() {
        var targetHits = 0
        var targetSawKey = false
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/start") { exchange ->
            exchange.responseHeaders.add("Location", "/target")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            targetHits++
            targetSawKey = exchange.requestHeaders.getFirst("X-API-Key") != null
            val body = "{}".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val transport = UrlConnectionSandboxTransport()
            try {
                transport.execute(
                    SandboxHttpRequest(
                        method = "POST",
                        url = "http://127.0.0.1:${server.address.port}/start",
                        headers = mapOf("X-API-Key" to "secret-key"),
                        body = "{}".toByteArray(),
                    ),
                )
                fail("redirect must be refused explicitly")
            } catch (expected: SandboxApiException) {
                assertEquals(302, expected.status)
            }
            assertEquals(0, targetHits)
            assertFalse(targetSawKey)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `parseProcessResponse boundary values`() {
        // 空响应：明示失败，不伪装成功。
        val empty = parseProcessResponse(ByteArray(0))
        assertEquals(-1, empty.exitCode)
        // 裸 JSON 形态（兼容服务）。
        val bare = parseProcessResponse(
            """{"exitCode":3,"stdout":"out","stderr":"err"}""".toByteArray(),
        )
        assertEquals(3, bare.exitCode)
        assertEquals("out", bare.stdout)
        assertEquals("err", bare.stderr)
        // 非法帧长度：拒绝解析，不静默截断。
        try {
            parseProcessResponse(byteArrayOf(0, 0, 0, 0, 100, 65))
            fail("invalid frame length must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(requireNotNull(expected.message).contains("frame"))
        }
        // end-stream 错误帧进 stderr。
        val endStream = encodeConnectEnvelope(
            """{"error":{"message":"boom"}}""".toByteArray(),
        ).also { it[0] = 0x02 }
        val withError = parseProcessResponse(endStream)
        assertTrue(withError.stderr.contains("boom"))
    }

    @Test
    fun `parseListLine boundary values`() {
        // 字段不足的行丢弃，不造假条目。
        assertNull(parseListLine("only-name", ""))
        assertNull(parseListLine("a\td\t0", ""))
        val dir = parseListLine("docs\td\t0\t1700000000.5\t", "base")
        assertEquals("base/docs", dir?.path)
        assertEquals(true, dir?.isDirectory)
        assertEquals(1700000000500L, dir?.updatedAt)
        val link = parseListLine("link\tl\t12\t1700000000\ttarget", "")
        assertEquals(true, link?.isSymlink)
        assertEquals(12L, link?.sizeBytes)
        // 非数字大小/时间回退 0，不抛错。
        val weird = parseListLine("f\tf\tNaN\tNaN\t", "")
        assertEquals(0L, weird?.sizeBytes)
        assertEquals(0L, weird?.updatedAt)
    }
    @Test
    fun `session state maps terminated and error without claiming running`() {
        fun providerReturning(state: String): E2bSandboxProvider {
            val transport = MockTransport {
                jsonResponse(200, """{"state":"$state"}""")
            }
            return E2bSandboxProvider(e2bConfig(), apiKey = "k", transport = transport)
        }
        assertEquals(
            SandboxSessionState.TERMINATED,
            providerReturning("terminated").sessionState("sbx-t"),
        )
        assertEquals(
            SandboxSessionState.LOST,
            providerReturning("error").sessionState("sbx-e"),
        )
        try {
            providerReturning("mystery").sessionState("sbx-u")
            fail("expected SandboxApiException for unknown state")
        } catch (expected: SandboxApiException) {
            assertTrue(expected.message.orEmpty().contains("mystery"))
        }
    }

}