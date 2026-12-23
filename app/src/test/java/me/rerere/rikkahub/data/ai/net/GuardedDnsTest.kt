package me.rerere.rikkahub.data.ai.net

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class GuardedDnsTest {

    private fun fixedDns(vararg ips: String) = Dns { _ ->
        ips.map { InetAddress.getByName(it) }
    }

    @Test
    fun `public address resolves normally`() {
        val dns = GuardedDns(fixedDns("93.184.216.34"), allowPrivate = false)

        val out = dns.lookup("example.com")

        assertEquals(1, out.size)
    }

    @Test
    fun `loopback is blocked`() {
        val dns = GuardedDns(fixedDns("127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("localhost")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `private ranges are blocked`() {
        listOf("10.0.0.5", "192.168.1.10", "172.16.0.3", "169.254.169.254").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `ipv6 loopback and link local are blocked`() {
        listOf("::1", "fe80::1", "fd00::1", "fc00::1").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `a mixed answer set is rejected entirely`() {
        // If any address is unsafe the whole answer is refused, otherwise a hostile
        // resolver just adds one public address to smuggle a private one through.
        val dns = GuardedDns(fixedDns("93.184.216.34", "127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("mixed.example")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `hostIsBlockedLiteral refuses private ip literals and passes public ones`() {
        // Covers the literal-IP hosts OkHttp routes without consulting GuardedDns.
        listOf("127.0.0.1", "192.168.1.1", "169.254.169.254", "::1", "fd00::1").forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }
        listOf("8.8.8.8", "2001:4860:4860::8888", "example.com", "html.duckduckgo.com").forEach { host ->
            assertFalse("$host should be allowed", hostIsBlockedLiteral(host))
        }
    }

    @Test
    fun `parseIpv4Part rejects empty malformed and overflow parts`() {
        assertNull(parseIpv4Part(""))
        assertNull(parseIpv4Part("0x"))
        assertNull(parseIpv4Part("0X"))
        assertNull(parseIpv4Part("0xzz"))
        assertNull(parseIpv4Part("08"))
        assertNull(parseIpv4Part("09"))
        assertNull(parseIpv4Part("018"))
        assertNull(parseIpv4Part("abc"))
        assertNull(parseIpv4Part("12a"))
        assertNull(parseIpv4Part("-1"))
        assertNull(parseIpv4Part("+1"))
        assertNull(parseIpv4Part(" 1"))
        assertNull(parseIpv4Part("1 "))
        assertNull(parseIpv4Part("99999999999999999999"))
        assertNull(parseIpv4Part("0xfffffffffffffffff"))
    }

    @Test
    fun `parseIpv4Part reads decimal octal and hex parts`() {
        assertEquals(0L, parseIpv4Part("0"))
        assertEquals(0L, parseIpv4Part("00"))
        assertEquals(255L, parseIpv4Part("255"))
        assertEquals(127L, parseIpv4Part("0177"))
        assertEquals(127L, parseIpv4Part("0x7f"))
        assertEquals(16L, parseIpv4Part("0X10"))
    }

    @Test
    fun `parseNumericIpv4Literal rejects invalid segment counts and overflow`() {
        assertNull(parseNumericIpv4Literal(""))
        assertNull(parseNumericIpv4Literal("1.2.3.4.5"))
        assertNull(parseNumericIpv4Literal("256.0.0.1"))
        assertNull(parseNumericIpv4Literal("1.2.3.256"))
        assertNull(parseNumericIpv4Literal("1.2.65536"))
        assertNull(parseNumericIpv4Literal("1.16777216"))
        assertNull(parseNumericIpv4Literal("4294967296"))
        assertNull(parseNumericIpv4Literal("::1"))
        assertNull(parseNumericIpv4Literal("1.2.3."))
        assertNull(parseNumericIpv4Literal(".1.2.3"))
        assertNull(parseNumericIpv4Literal("example.com"))
    }

    @Test
    fun `parseNumericIpv4Literal reads inet aton forms`() {
        assertEquals("127.0.0.1", parseNumericIpv4Literal("127.0.0.1")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("127.1")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("2130706433")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("0x7f000001")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("0177.0.0.1")?.hostAddress)
        assertEquals("255.255.255.255", parseNumericIpv4Literal("4294967295")?.hostAddress)
    }

    @Test
    fun `allowPrivate opt in permits private ranges`() {
        val dns = GuardedDns(fixedDns("192.168.1.10"), allowPrivate = true)

        assertEquals(1, dns.lookup("router.local").size)
    }

    @Test
    fun `only an explicitly configured host may resolve to a private address`() {
        val dns = GuardedDns(
            delegate = fixedDns("192.168.1.10"),
            allowedPrivateHosts = setOf("self-host.example"),
        )

        assertEquals(1, dns.lookup("self-host.example").size)
        try {
            dns.lookup("redirect-target.example")
            fail("expected UnknownHostException for a different host")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `configured LAN result host cannot redirect to a different private host`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = Thread {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                while (reader.readLine().orEmpty().isNotEmpty()) {
                    // Consume request headers before sending the redirect.
                }
                val response =
                    "HTTP/1.1 302 Found\r\n" +
                        "Location: http://localhost:$port/redirect-target\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().apply {
                    write(response.toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val request = Request.Builder().url("http://127.0.0.1:$port/result").build()
            try {
                OkHttpClient().withEgressGuard(allowedPrivateHosts = setOf("127.0.0.1"))
                    .newCall(request).execute().use {
                        fail("expected redirect to an unconfigured private host to be blocked")
                    }
            } catch (e: IOException) {
                val causes = generateSequence(e as Throwable?) { it.cause }
                assertTrue(
                    "expected blocked_private_address, got ${e.message}",
                    causes.any { it is UnknownHostException || it.message?.contains("blocked_private_address") == true },
                )
            }
        } finally {
            server.close()
            serverThread.join(3_000)
        }
    }

    @Test
    fun `configured private origin cannot redirect to another port on the same host`() {
        val address = InetAddress.getByName("127.0.0.1")
        val initialServer = ServerSocket(0, 1, address)
        val redirectedServer = ServerSocket(0, 1, address)
        redirectedServer.soTimeout = 2_000
        val redirectedConnectionAccepted = AtomicBoolean(false)
        val initialThread = Thread {
            try {
                initialServer.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (reader.readLine().orEmpty().isNotEmpty()) {
                        // Consume request headers before sending the redirect.
                    }
                    val response =
                        "HTTP/1.1 302 Found\r\n" +
                            "Location: http://127.0.0.1:${redirectedServer.localPort}/private\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.US_ASCII))
                        flush()
                    }
                }
            } catch (_: IOException) {
                // The test closes the server if the client fails before reaching it.
            }
        }.apply {
            isDaemon = true
            start()
        }
        val redirectedThread = Thread {
            try {
                redirectedServer.accept().use { redirectedConnectionAccepted.set(true) }
            } catch (_: SocketTimeoutException) {
                // Expected: the per-hop guard rejects before connecting to the redirect target.
            } catch (_: IOException) {
                // The test closes the listening socket after the guard rejects.
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val initialUrl = "http://127.0.0.1:${initialServer.localPort}/result"
            val baseUrl = initialUrl.toHttpUrl()
            val initialClient = OkHttpClient().withMediaResultEgressGuard(baseUrl, baseUrl)
            val redirectUrl = initialClient.newCall(Request.Builder().url(baseUrl).build()).execute().use { response ->
                assertEquals(302, response.code)
                val location = response.header("Location") ?: error("expected a redirect Location")
                response.request.url.resolve(location) ?: error("expected a valid redirect URL")
            }
            try {
                OkHttpClient().withMediaResultEgressGuard(baseUrl, redirectUrl)
                fail("expected the different private origin to be rejected before connection")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            } catch (e: IOException) {
                val causes = generateSequence(e as Throwable?) { it.cause }
                assertTrue(
                    "expected blocked_private_address, got ${e.message}",
                    causes.any { it is UnknownHostException || it.message?.contains("blocked_private_address") == true },
                )
            }
        } finally {
            initialServer.close()
            redirectedServer.close()
            initialThread.join(3_000)
            redirectedThread.join(3_000)
        }
        assertFalse("redirect target must not receive a TCP connection", redirectedConnectionAccepted.get())
    }

    @Test
    fun `parseIpv4Part rejects invalid signed hex parts`() {
        assertNull(parseIpv4Part("0x-1"))
        assertNull(parseIpv4Part("0x+1"))
        assertNull(parseNumericIpv4Literal("0x-1"))
    }

    @Test
    fun `ipv4-mapped addresses are blocked at connect-time resolution`() {
        // A mapped public address normalizes to its embedded IPv4 form and is
        // judged as that address; a mapped private address stays blocked.
        listOf("::ffff:127.0.0.1", "::ffff:192.168.1.10").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("rebind.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message.orEmpty().contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `fake-ip range 198_18 slash 15 resolves normally`() {
        // Clash/Mihomo TUN fake-ip 模式把公网域名都解析到 198.18.0.0/15，不能拦。
        listOf("198.18.0.5", "198.19.255.1").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            assertEquals(ip, dns.lookup("example.com").single().hostAddress)
        }
    }

    @Test
    fun `fake-ip range literal host is still blocked`() {
        listOf("198.18.0.5", "198.19.255.1").forEach { host ->
            assertTrue("$host literal should be blocked", hostIsBlockedLiteral(host))
        }
    }

    @Test
    fun `redirect to fake-ip range literal is blocked`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val thread = Thread {
            runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    socket.getOutputStream().write(
                        (
                            "HTTP/1.1 302 Found\r\n" +
                                "Location: http://198.18.0.5/target\r\n" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n"
                            ).toByteArray(),
                    )
                }
            }
        }
        thread.isDaemon = true
        thread.start()
        try {
            val client = OkHttpClient().withEgressGuard(
                callTimeoutSeconds = 5,
                allowedPrivateHosts = setOf("127.0.0.1"),
            )
            try {
                client.newCall(
                    Request.Builder().url("http://127.0.0.1:${server.localPort}/start").build(),
                ).execute().use { }
                fail("expected redirect to benchmarking literal to be blocked")
            } catch (e: IOException) {
                // The network interceptor runs after connect: where 198.18.0.5
                // is routable (TUN fake-ip) it throws blocked_private_address
                // before any request is sent; where it is not, the connect
                // itself fails/times out first. Either way no HTTP request
                // reaches the literal target. The literal predicate itself is
                // asserted directly in the test above.
                val message = e.message.orEmpty()
                assertTrue(
                    "unexpected failure: $message",
                    message.contains("blocked_private_address") ||
                        e is java.net.SocketTimeoutException ||
                        e is java.net.ConnectException ||
                        message.contains("timeout", ignoreCase = true),
                )
            }
        } finally {
            server.close()
            thread.join(3_000)
        }
    }

    @Test
    fun `mixed public and private answer set is rejected whole`() {
        val dns = GuardedDns(fixedDns("93.184.216.34", "192.168.1.10"), allowPrivate = false)
        try {
            dns.lookup("rebind.example")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message.orEmpty().contains("blocked_private_address"))
        }
    }

    @Test
    fun `explicit private host covers literals and LAN names only`() {
        assertTrue(isExplicitPrivateHost("192.168.1.10"))
        assertTrue(isExplicitPrivateHost("127.0.0.1"))
        assertTrue(isExplicitPrivateHost("nas.local"))
        assertTrue(isExplicitPrivateHost("localhost"))
        assertFalse(isExplicitPrivateHost("api.example.com"))
        assertFalse(isExplicitPrivateHost("93.184.216.34"))
    }

    @Test
    fun `benchmarking literal is not an explicit private host`() {
        // Only a domain resolving into 198.18.0.0/15 (fake-ip) is
        // allowed; a provider base written as the literal itself must
        // not earn the same-origin private exception, in any numeric
        // spelling.
        for (host in listOf("198.18.0.5", "198.19.255.1", "198.18.0.5.", "0xc6120005")) {
            assertFalse("$host must not be explicit-private", isExplicitPrivateHost(host))
            assertTrue("$host literal should be blocked", hostIsBlockedLiteral(host))
        }
        // Media download from a same-origin benchmarking-literal base
        // is refused before any connection is built.
        val base = "http://198.18.0.5:8080/v1".toHttpUrl()
        try {
            OkHttpClient().withMediaResultEgressGuard(base, base)
            fail("expected UnknownHostException for benchmarking literal base")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    /** A loopback HTTP proxy stand-in: records request lines, replies in order. */
    private class FakeProxy(private val responses: List<String>) {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val requestLines = mutableListOf<String>()
        val requestBodies = mutableListOf<String>()
        val accepted = AtomicBoolean(false)
        val thread = Thread {
            server.soTimeout = 3_000
            try {
                for (response in responses) {
                    server.accept().use { socket ->
                        accepted.set(true)
                        val reader = socket.getInputStream().bufferedReader()
                        val firstLine = reader.readLine().orEmpty()
                        synchronized(requestLines) { requestLines.add(firstLine) }
                        var contentLength = 0
                        while (true) {
                            val line = reader.readLine().orEmpty()
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                            }
                        }
                        val body = CharArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = reader.read(body, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                        synchronized(requestBodies) { requestBodies.add(String(body, 0, read)) }
                        socket.getOutputStream().apply {
                            write(response.toByteArray(Charsets.US_ASCII))
                            flush()
                        }
                    }
                }
            } catch (_: IOException) {
                // Timeout or close: the client never connected, which some
                // tests assert as the expected outcome.
            }
        }.apply {
            isDaemon = true
            start()
        }

        val proxy: Proxy
            get() = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.localPort))

        fun close() {
            server.close()
            thread.join(3_000)
        }
    }

    private fun assertBlockedWith(marker: String, block: () -> Unit) {
        try {
            block()
            fail("expected $marker")
        } catch (e: IOException) {
            val messages = generateSequence(e as Throwable?) { it.cause }
                .mapNotNull { it.message }
                .toList()
            assertTrue(
                "expected $marker, got $messages",
                messages.any { it.contains(marker) },
            )
        }
    }

    @Test
    fun `hostname target on an explicit http proxy route is refused before connecting`() {
        // The proxy would resolve the name itself, where GuardedDns cannot
        // check whether the answer is private.
        val fake = FakeProxy(listOf("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
        try {
            val client = OkHttpClient.Builder().proxy(fake.proxy).build().withEgressGuard()
            assertBlockedWith("blocked_proxy_resolution") {
                client.newCall(Request.Builder().url("http://example.com/").build())
                    .execute().use { }
            }
        } finally {
            fake.close()
        }
        assertFalse("proxy must not receive a connection", fake.accepted.get())
    }

    @Test
    fun `benchmarking literal passes only with explicit opt-in`() {
        assertTrue(hostIsBlockedLiteral("198.18.0.5"))
        assertFalse(hostIsBlockedLiteral("198.18.0.5", allowBenchmarkingLiteral = true))
        // Other blocked ranges stay refused even with the opt-in.
        assertTrue(hostIsBlockedLiteral("192.168.1.10", allowBenchmarkingLiteral = true))
        assertTrue(hostIsBlockedLiteral("127.0.0.1", allowBenchmarkingLiteral = true))
    }

    @Test
    fun `hostname target on proxy route passes with explicit opt-in`() {
        val fake = FakeProxy(listOf("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
        try {
            val client = OkHttpClient.Builder().proxy(fake.proxy).build()
                .withEgressGuard(allowProxyResolution = true)
            client.newCall(Request.Builder().url("http://example.com/").build())
                .execute().use { response -> assertEquals(200, response.code) }
        } finally {
            fake.close()
        }
        assertTrue("proxy should receive the connection", fake.accepted.get())
    }

    @Test
    fun `hostname target on a socks proxy selector route is refused`() {
        val selector = object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = listOf(
                Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 1080)),
            )

            override fun connectFailed(
                uri: URI,
                socketAddress: SocketAddress,
                exception: IOException,
            ) = Unit
        }
        val client = OkHttpClient.Builder().proxySelector(selector).build().withEgressGuard()
        assertBlockedWith("blocked_proxy_resolution") {
            client.newCall(Request.Builder().url("https://example.com/").build())
                .execute().use { }
        }
    }

    @Test
    fun `redirect hop to a hostname on a proxy route is refused`() {
        val fake = FakeProxy(
            listOf(
                "HTTP/1.1 302 Found\r\nLocation: http://example.com/target\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            ),
        )
        try {
            val client = OkHttpClient.Builder().proxy(fake.proxy).build().withEgressGuard()
            assertBlockedWith("blocked_proxy_resolution") {
                client.newCall(Request.Builder().url("http://93.184.216.34/start").build())
                    .execute().use { }
            }
            assertEquals(1, synchronized(fake.requestLines) { fake.requestLines.size })
        } finally {
            fake.close()
        }
    }

    @Test
    fun `public ip literal target still works through a proxy`() {
        // No name resolution is involved, so the literal is dialed as written.
        val fake = FakeProxy(
            listOf("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"),
        )
        try {
            val client = OkHttpClient.Builder().proxy(fake.proxy).build().withEgressGuard()
            client.newCall(Request.Builder().url("http://93.184.216.34/hello").build())
                .execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("ok", response.body.string())
                }
            val line = synchronized(fake.requestLines) { fake.requestLines.single() }
            assertTrue(line.contains("93.184.216.34"))
        } finally {
            fake.close()
        }
    }

    @Test
    fun `private ip literal target on a proxy route is refused before connecting`() {
        val fake = FakeProxy(listOf("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
        try {
            val client = OkHttpClient.Builder().proxy(fake.proxy).build().withEgressGuard()
            assertBlockedWith("blocked_private_address") {
                client.newCall(Request.Builder().url("http://192.168.1.10/admin").build())
                    .execute().use { }
            }
        } finally {
            fake.close()
        }
        assertFalse("proxy must not receive a connection", fake.accepted.get())
    }

    @Test
    fun `explicitly allowed private host still works through a proxy`() {
        val fake = FakeProxy(
            listOf("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"),
        )
        try {
            val client = OkHttpClient.Builder().proxy(fake.proxy).build()
                .withEgressGuard(allowedPrivateHosts = setOf("nas.local"))
            client.newCall(Request.Builder().url("http://nas.local/result").build())
                .execute().use { response -> assertEquals(200, response.code) }
        } finally {
            fake.close()
        }
    }

    @Test
    fun `direct redirect is followed and 302 turns POST into GET`() {
        val fake = FakeProxy(
            listOf(
                "HTTP/1.1 302 Found\r\nLocation: /target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok",
            ),
        )
        try {
            val client = OkHttpClient().withEgressGuard(allowedPrivateHosts = setOf("127.0.0.1"))
            val request = Request.Builder()
                .url("http://127.0.0.1:${fake.server.localPort}/start")
                .post("payload".toRequestBody("text/plain".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body.string())
            }
            val lines = synchronized(fake.requestLines) { fake.requestLines.toList() }
            assertEquals(2, lines.size)
            assertTrue(lines[0].startsWith("POST /start"))
            assertTrue(lines[1].startsWith("GET /target"))
            val bodies = synchronized(fake.requestBodies) { fake.requestBodies.toList() }
            assertEquals(listOf("payload", ""), bodies)
        } finally {
            fake.close()
        }
    }

    @Test
    fun `direct 307 redirect keeps method and body`() {
        val fake = FakeProxy(
            listOf(
                "HTTP/1.1 307 Temporary Redirect\r\nLocation: /target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok",
            ),
        )
        try {
            val client = OkHttpClient().withEgressGuard(allowedPrivateHosts = setOf("127.0.0.1"))
            val request = Request.Builder()
                .url("http://127.0.0.1:${fake.server.localPort}/start")
                .post("payload".toRequestBody("text/plain".toMediaType()))
                .build()
            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
            }
            val lines = synchronized(fake.requestLines) { fake.requestLines.toList() }
            assertTrue(lines[1].startsWith("POST /target"))
            val bodies = synchronized(fake.requestBodies) { fake.requestBodies.toList() }
            assertEquals(listOf("payload", "payload"), bodies)
        } finally {
            fake.close()
        }
    }

    @Test
    fun `media guard gives no private exception to a same-origin public hostname`() {
        val base = "https://api.example.com/v1".toHttpUrl()
        val target = "https://api.example.com/result.png".toHttpUrl()
        val client = OkHttpClient.Builder()
            .dns(fixedDns("192.168.1.10"))
            .build()
            .withMediaResultEgressGuard(base, target)
        try {
            client.dns.lookup("api.example.com")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message.orEmpty().contains("blocked_private_address"))
        }
    }
}
