package me.rerere.rikkahub.data.ai.mcp

import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Call
import okhttp3.CertificatePinner
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

class McpRedirectGuardTest {

    private fun decision(
        from: String,
        to: String,
        headless: Boolean = false,
        allowDowngrade: Boolean = false,
    ) = mcpRedirectDecision(from.toHttpUrl(), to.toHttpUrl(), headless, allowDowngrade)

    @Test
    fun `same origin redirect passes and keeps headers`() {
        val d = decision("https://mcp.example.com/mcp", "https://mcp.example.com/mcp/")
        assertTrue(d.allowed)
        assertFalse(d.stripCredentialHeaders)
    }

    @Test
    fun `cross host https redirect is rechecked and strips credential headers`() {
        val d = decision("https://example.com/mcp", "https://mcp.example.net/mcp")
        assertTrue(d.allowed)
        assertTrue(d.stripCredentialHeaders)
    }

    @Test
    fun `cross host redirect to a LAN server stays reachable interactively`() {
        val d = decision("https://example.com/mcp", "http://192.168.1.20:8080/mcp")
        // https -> http is a downgrade, refused without the switch...
        assertFalse(d.allowed)
        // ...but a plain http LAN endpoint redirecting within http is fine.
        val lan = decision("http://nas.local:8080/mcp", "http://192.168.1.20:8080/mcp")
        assertTrue(lan.allowed)
        assertTrue(lan.stripCredentialHeaders)
    }

    @Test
    fun `headless redirect to loopback is refused, interactive is allowed`() {
        val blocked = decision(
            "https://example.com/mcp",
            "https://127.0.0.1:9090/mcp",
            headless = true,
        )
        assertFalse(blocked.allowed)
        assertTrue(blocked.reason?.contains("loopback") == true)
        val allowed = decision(
            "https://example.com/mcp",
            "https://127.0.0.1:9090/mcp",
            headless = false,
        )
        assertTrue(allowed.allowed)
        // Same-origin loopback (the configured server itself) still passes.
        val sameOrigin = decision(
            "http://127.0.0.1:9090/mcp",
            "http://127.0.0.1:9090/mcp/",
            headless = true,
        )
        assertTrue(sameOrigin.allowed)
    }

    @Test
    fun `https downgrade needs the explicit switch`() {
        val blocked = decision("https://mcp.example.com/mcp", "http://mcp.example.com/mcp")
        assertFalse(blocked.allowed)
        val allowed = decision(
            "https://mcp.example.com/mcp",
            "http://mcp.example.com/mcp",
            allowDowngrade = true,
        )
        assertTrue(allowed.allowed)
        assertTrue(allowed.stripCredentialHeaders)
    }

    @Test
    fun `http to https upgrade on the same host keeps credential headers`() {
        val d = decision("http://mcp.example.com/mcp", "https://mcp.example.com/mcp")
        assertTrue(d.allowed)
        assertFalse(d.stripCredentialHeaders)
    }

    @Test
    fun `credential header names are matched by segment`() {
        assertTrue(mcpIsCredentialHeaderName("Authorization"))
        assertTrue(mcpIsCredentialHeaderName("X-Api-Key"))
        assertTrue(mcpIsCredentialHeaderName("authToken"))
        assertTrue(mcpIsCredentialHeaderName("Cookie"))
        assertTrue(mcpIsCredentialHeaderName("Mcp-Session-Id"))
        assertFalse(mcpIsCredentialHeaderName("Content-Type"))
        assertFalse(mcpIsCredentialHeaderName("Accept"))
    }

    /** Minimal chain that replays queued responses and records requests. */
    private class FakeChain(
        private val initial: Request,
        private val responses: ArrayDeque<Response>,
    ) : Interceptor.Chain {
        val seen = mutableListOf<Request>()
        override fun request(): Request = initial
        override fun proceed(request: Request): Response {
            seen += request
            return responses.removeFirst()
        }
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override val followSslRedirects: Boolean = false
        override val followRedirects: Boolean = false
        override val dns: Dns = Dns.SYSTEM
        override fun withDns(dns: Dns): Interceptor.Chain = this
        override val socketFactory: SocketFactory = SocketFactory.getDefault()
        override fun withSocketFactory(socketFactory: SocketFactory): Interceptor.Chain = this
        override val retryOnConnectionFailure: Boolean = false
        override fun withRetryOnConnectionFailure(
            retryOnConnectionFailure: Boolean,
        ): Interceptor.Chain = this
        override val authenticator: Authenticator = Authenticator.NONE
        override fun withAuthenticator(authenticator: Authenticator): Interceptor.Chain = this
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES
        override fun withCookieJar(cookieJar: CookieJar): Interceptor.Chain = this
        override val cache: Cache? = null
        override fun withCache(cache: Cache?): Interceptor.Chain = this
        override val proxy: Proxy? = null
        override fun withProxy(proxy: Proxy?): Interceptor.Chain = this
        override val proxySelector: ProxySelector = ProxySelector.getDefault()
        override fun withProxySelector(proxySelector: ProxySelector): Interceptor.Chain = this
        override val proxyAuthenticator: Authenticator = Authenticator.NONE
        override fun withProxyAuthenticator(
            proxyAuthenticator: Authenticator,
        ): Interceptor.Chain = this
        override val sslSocketFactoryOrNull: SSLSocketFactory? = null
        override fun withSslSocketFactory(
            sslSocketFactory: SSLSocketFactory?,
            x509TrustManager: X509TrustManager?,
        ): Interceptor.Chain = this
        override val x509TrustManagerOrNull: X509TrustManager? = null
        override val hostnameVerifier: HostnameVerifier = HostnameVerifier { _, _ -> true }
        override fun withHostnameVerifier(
            hostnameVerifier: HostnameVerifier,
        ): Interceptor.Chain = this
        override val certificatePinner: CertificatePinner = CertificatePinner.DEFAULT
        override fun withCertificatePinner(
            certificatePinner: CertificatePinner,
        ): Interceptor.Chain = this
        override val connectionPool: ConnectionPool = ConnectionPool()
        override fun withConnectionPool(connectionPool: ConnectionPool): Interceptor.Chain = this
        override val eventListener: EventListener = EventListener.NONE
    }

    private fun response(request: Request, code: Int, location: String? = null): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
        if (location != null) builder.header("Location", location)
        return builder.build()
    }

    @Test
    fun `interceptor follows a cross host redirect without credential headers`() {
        val initial = Request.Builder()
            .url("https://example.com/mcp")
            .header("Authorization", "Bearer secret")
            .header("X-Api-Key", "secret")
            .header("Mcp-Session-Id", "session-1")
            .post("{}".toRequestBody())
            .build()
        val chain = FakeChain(
            initial,
            ArrayDeque(
                listOf(
                    response(initial, 307, "https://mcp.example.net/mcp"),
                    response(initial, 200),
                )
            ),
        )
        val guard = McpRedirectGuardInterceptor(headlessProvider = { false }) { false }
        val result = guard.intercept(chain)
        assertEquals(200, result.code)
        assertEquals(2, chain.seen.size)
        val hop = chain.seen[1]
        assertEquals("mcp.example.net", hop.url.host)
        assertEquals("POST", hop.method)
        assertNull(hop.header("Authorization"))
        assertNull(hop.header("X-Api-Key"))
        assertNull(hop.header("Mcp-Session-Id"))
    }

    @Test
    fun `interceptor refuses a headless loopback redirect before sending it`() {
        val initial = Request.Builder()
            .url("https://example.com/mcp")
            .post("{}".toRequestBody())
            .build()
        val chain = FakeChain(
            initial,
            ArrayDeque(listOf(response(initial, 302, "https://127.0.0.1:9090/mcp"))),
        )
        val guard = McpRedirectGuardInterceptor(headlessProvider = { true }) { false }
        try {
            guard.intercept(chain)
            fail("expected the redirect to be refused")
        } catch (e: IOException) {
            assertTrue(e.message?.contains("MCP redirect blocked") == true)
            assertTrue(e.message?.contains("loopback") == true)
        }
        // Only the first hop was ever sent.
        assertEquals(1, chain.seen.size)
    }

    @Test
    fun `interceptor passes non-redirect responses through untouched`() {
        val initial = Request.Builder().url("https://example.com/mcp").build()
        val chain = FakeChain(initial, ArrayDeque(listOf(response(initial, 200))))
        val guard = McpRedirectGuardInterceptor(headlessProvider = { true }) { false }
        assertEquals(200, guard.intercept(chain).code)
        assertEquals(1, chain.seen.size)
    }
}
