package me.rerere.common.http

import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.TimeUnit

class CleartextGateTest {

    @After
    fun tearDown() {
        CleartextGate.handler = null
        CleartextGate.allowHttpsDowngrade = false
    }

    @Test
    fun `loopback private link-local and local hosts are direct`() {
        for (host in listOf(
            "localhost", "api.localhost", "127.0.0.1", "127.5.0.9", "0.0.0.0",
            "10.0.0.5", "172.16.0.5", "172.31.255.1", "192.168.1.10",
            "100.64.0.5", "100.127.0.5", "169.254.1.5",
            "nas.local", "printer.local.", "::1", "fe80::1", "febf::1",
            "fd00::1", "fc12::1", "::ffff:127.0.0.1", "::ffff:192.168.0.1",
            // inet_aton numeric forms of 127.0.0.1
            "2130706433", "127.1", "0x7f000001", "0177.0.0.1",
        )) {
            assertTrue("expected direct: $host", CleartextGate.isDirectCleartextHost(host))
        }
    }

    @Test
    fun `public hosts are not direct`() {
        for (host in listOf(
            "example.com", "api.example.com", "8.8.8.8", "1.1.1.1",
            "172.32.0.5", "100.128.0.5", "192.169.0.5", "11.0.0.5",
            "2606:4700:4700::1111", "::ffff:8.8.8.8", "example.local.evil.com",
            "", "999.999.999.999",
        )) {
            assertFalse("expected public: $host", CleartextGate.isDirectCleartextHost(host))
        }
    }

    @Test
    fun `https and direct http never reach the handler`() {
        var calls = 0
        CleartextGate.handler = { _, _, _ -> calls++; false }
        CleartextGate.requireAllowed("https", "example.com")
        CleartextGate.requireAllowed("http", "192.168.1.10")
        CleartextGate.requireAllowed("http", "nas.local")
        assertEquals(0, calls)
    }

    @Test
    fun `public http without handler is denied explicitly`() {
        CleartextGate.handler = null
        try {
            CleartextGate.requireAllowed("http", "example.com")
            fail("expected CleartextDeniedException")
        } catch (e: CleartextDeniedException) {
            assertEquals("example.com", e.host)
            assertTrue(e.message!!.contains("example.com"))
        }
    }

    @Test
    fun `handler decision and prompt flag are honored`() {
        val seen = mutableListOf<Triple<String, Int, Boolean>>()
        CleartextGate.handler = { host, port, prompt -> seen += Triple(host, port, prompt); prompt }
        CleartextGate.requireAllowed("http", "Example.COM.")
        try {
            CleartextGate.requireAllowed("http", "example.com", prompt = false)
            fail("expected CleartextDeniedException")
        } catch (e: CleartextDeniedException) {
            assertEquals("example.com", e.host)
        }
        assertEquals(
            listOf(Triple("example.com", 80, true), Triple("example.com", 80, false)),
            seen,
        )
    }

    private class FakeChain(private val request: Request) : Interceptor.Chain {
        var proceeded: Request? = null
        override fun request(): Request = request
        override fun proceed(request: Request): Response {
            proceeded = request
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("ok")
                .body("".toResponseBody(null))
                .build()
        }
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException()
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override val followSslRedirects: Boolean = true
        override val followRedirects: Boolean = true
        override val dns: okhttp3.Dns = okhttp3.Dns.SYSTEM
        override val socketFactory: javax.net.SocketFactory = javax.net.SocketFactory.getDefault()
        override val retryOnConnectionFailure: Boolean = true
        override val authenticator: okhttp3.Authenticator = okhttp3.Authenticator.NONE
        override val cookieJar: okhttp3.CookieJar = okhttp3.CookieJar.NO_COOKIES
        override val cache: okhttp3.Cache? = null
        override val proxy: java.net.Proxy? = null
        override val proxySelector: java.net.ProxySelector = java.net.ProxySelector.getDefault()
        override val proxyAuthenticator: okhttp3.Authenticator = okhttp3.Authenticator.NONE
        override val sslSocketFactoryOrNull: javax.net.ssl.SSLSocketFactory? = null
        override val x509TrustManagerOrNull: javax.net.ssl.X509TrustManager? = null
        override val hostnameVerifier: javax.net.ssl.HostnameVerifier =
            javax.net.ssl.HostnameVerifier { _, _ -> true }
        override val certificatePinner: okhttp3.CertificatePinner =
            okhttp3.CertificatePinner.DEFAULT
        override val connectionPool: okhttp3.ConnectionPool = okhttp3.ConnectionPool()
        override val eventListener: okhttp3.EventListener = okhttp3.EventListener.NONE
        override fun withDns(dns: okhttp3.Dns): Interceptor.Chain = this
        override fun withSocketFactory(
            socketFactory: javax.net.SocketFactory,
        ): Interceptor.Chain = this
        override fun withRetryOnConnectionFailure(
            retryOnConnectionFailure: Boolean,
        ): Interceptor.Chain = this
        override fun withAuthenticator(authenticator: okhttp3.Authenticator): Interceptor.Chain =
            this
        override fun withCookieJar(cookieJar: okhttp3.CookieJar): Interceptor.Chain = this
        override fun withCache(cache: okhttp3.Cache?): Interceptor.Chain = this
        override fun withProxy(proxy: java.net.Proxy?): Interceptor.Chain = this
        override fun withProxySelector(proxySelector: java.net.ProxySelector): Interceptor.Chain =
            this
        override fun withProxyAuthenticator(
            proxyAuthenticator: okhttp3.Authenticator,
        ): Interceptor.Chain = this
        override fun withSslSocketFactory(
            sslSocketFactory: javax.net.ssl.SSLSocketFactory?,
            x509TrustManager: javax.net.ssl.X509TrustManager?,
        ): Interceptor.Chain = this
        override fun withHostnameVerifier(
            hostnameVerifier: javax.net.ssl.HostnameVerifier,
        ): Interceptor.Chain = this
        override fun withCertificatePinner(
            certificatePinner: okhttp3.CertificatePinner,
        ): Interceptor.Chain = this
        override fun withConnectionPool(
            connectionPool: okhttp3.ConnectionPool,
        ): Interceptor.Chain = this
    }

    @Test
    fun `application interceptor tags approved target and network hop reuses it`() {
        var prompts = 0
        CleartextGate.handler = { _, _, _ -> prompts++; true }
        val request = Request.Builder().url("http://example.com/v1").build()
        val appChain = FakeChain(request)
        CleartextApplicationInterceptor().intercept(appChain)
        assertEquals(1, prompts)

        // Same-host redirect hop: no second prompt.
        val sameHost = (appChain.proceeded ?: error("expected proceeded request")).newBuilder().url("http://example.com/other").build()
        CleartextNetworkInterceptor().intercept(FakeChain(sameHost))
        assertEquals(1, prompts)

        // Redirect to a different http host: fresh approval.
        val otherHost = (appChain.proceeded ?: error("expected proceeded request")).newBuilder().url("http://other.example.net/").build()
        val otherChain = FakeChain(otherHost)
        CleartextNetworkInterceptor().intercept(otherChain)
        assertEquals(2, prompts)

        // Once the redirect destination is approved, another hop to that
        // exact target must reuse the decision instead of prompting again.
        val sameTarget = (otherChain.proceeded ?: error("expected proceeded request")).newBuilder()
            .url("http://other.example.net/next")
            .build()
        CleartextNetworkInterceptor().intercept(FakeChain(sameTarget))
        assertEquals(2, prompts)

        // A new redirect destination must not inherit the previous target's approval.
        val newTarget = (otherChain.proceeded ?: error("expected proceeded request")).newBuilder()
            .url("http://third.example.org/")
            .build()
        CleartextNetworkInterceptor().intercept(FakeChain(newTarget))
        assertEquals(3, prompts)
    }

    @Test
    fun `redirect to a different port on the same host needs its own one-call approval`() {
        var prompts = 0
        CleartextGate.handler = { _, _, _ -> prompts++; true }
        val appChain = FakeChain(Request.Builder().url("http://example.com/start").build())
        CleartextApplicationInterceptor().intercept(appChain)
        assertEquals(1, prompts)

        val otherPort = (appChain.proceeded ?: error("expected proceeded request")).newBuilder()
            .url("http://example.com:8080/redirect")
            .build()
        val portChain = FakeChain(otherPort)
        CleartextNetworkInterceptor().intercept(portChain)
        assertEquals(2, prompts)

        val samePort = (portChain.proceeded ?: error("expected proceeded request")).newBuilder()
            .url("http://example.com:8080/next")
            .build()
        CleartextNetworkInterceptor().intercept(FakeChain(samePort))
        assertEquals(2, prompts)
    }

    @Test
    fun `network interceptor gates https to http downgrade hop`() {
        var prompts = 0
        CleartextGate.handler = { _, _, _ -> prompts++; false }
        val downgrade = Request.Builder().url("http://example.com/landing").build()
        try {
            CleartextNetworkInterceptor().intercept(FakeChain(downgrade))
            fail("expected CleartextDeniedException")
        } catch (e: CleartextDeniedException) {
            assertEquals("example.com", e.host)
        }
        assertEquals(1, prompts)
    }

    private fun taggedOrigin(request: Request): Request {
        val chain = FakeChain(request)
        CleartextApplicationInterceptor().intercept(chain)
        return checkNotNull(chain.proceeded)
    }

    @Test
    fun `https to http downgrade is refused for private approved and public targets`() {
        var prompts = 0
        CleartextGate.handler = { _, _, _ -> prompts++; true }
        val origin = taggedOrigin(
            Request.Builder().url("https://api.example.com/v1")
                .header("Authorization", "Bearer secret")
                .header("X-Api-Key", "secret")
                .build(),
        )
        for (target in listOf(
            "http://192.168.1.10/v1",
            "http://api.example.com/v1",
            "http://other.example.net/v1",
        )) {
            val chain = FakeChain(origin.newBuilder().url(target).build())
            try {
                CleartextNetworkInterceptor().intercept(chain)
                fail("expected CleartextDeniedException for $target")
            } catch (e: CleartextDeniedException) {
                assertTrue(e.message!!.contains("downgrade"))
            }
            assertEquals(null, chain.proceeded)
        }
        // Refused before the approval check: no prompt, even for a
        // target the handler would have approved.
        assertEquals(0, prompts)
    }

    @Test
    fun `https downgrade passes only with explicit opt-in and still prompts for public target`() {
        var prompts = 0
        CleartextGate.handler = { _, _, _ -> prompts++; true }
        CleartextGate.allowHttpsDowngrade = true
        val origin = taggedOrigin(
            Request.Builder().url("https://api.example.com/v1")
                .header("X-Api-Key", "secret")
                .build(),
        )
        val chain = FakeChain(origin.newBuilder().url("http://other.example.net/v1").build())
        CleartextNetworkInterceptor().intercept(chain)
        val proceeded = checkNotNull(chain.proceeded)
        // Public downgrade target still went through cleartext approval,
        // and credential headers did not follow the origin change.
        assertEquals(1, prompts)
        assertEquals(null, proceeded.header("X-Api-Key"))
    }

    @Test
    fun `http to https upgrade and same scheme hops still pass`() {
        CleartextGate.handler = { _, _, _ -> true }
        val origin = taggedOrigin(Request.Builder().url("http://192.168.1.10/v1").build())
        val upgraded = FakeChain(origin.newBuilder().url("https://api.example.com/v1").build())
        CleartextNetworkInterceptor().intercept(upgraded)
        assertTrue(upgraded.proceeded != null)
    }

    @Test
    fun `mid call https downgrade back to the approved http target is refused`() {
        var prompts = 0
        CleartextGate.handler = { _, _, _ -> prompts++; true }
        // First hop: approved plain http.
        val origin = taggedOrigin(Request.Builder().url("http://example.com/start").build())
        assertEquals(1, prompts)
        val firstHop = FakeChain(origin)
        CleartextNetworkInterceptor().intercept(firstHop)
        // Second hop upgrades to https.
        val upgraded = checkNotNull(firstHop.proceeded).newBuilder()
            .url("https://example.com/start")
            .build()
        val secondHop = FakeChain(upgraded)
        CleartextNetworkInterceptor().intercept(secondHop)
        assertTrue(secondHop.proceeded != null)
        // Third hop drops back to the originally approved http target:
        // adjacent-hop downgrade, refused without a new prompt even
        // though the one-call approval tag matches this exact target.
        val downgraded = checkNotNull(secondHop.proceeded).newBuilder()
            .url("http://example.com/start")
            .build()
        val thirdHop = FakeChain(downgraded)
        try {
            CleartextNetworkInterceptor().intercept(thirdHop)
            fail("expected CleartextDeniedException")
        } catch (e: CleartextDeniedException) {
            assertTrue(e.message!!.contains("downgrade"))
        }
        assertEquals(null, thirdHop.proceeded)
        assertEquals(1, prompts)
    }

    @Test
    fun `approval handler receives the effective port`() {
        val seenPorts = mutableListOf<Int>()
        CleartextGate.handler = { _, port, _ -> seenPorts += port; true }
        CleartextGate.requireAllowed("http", "example.com", 8080)
        CleartextGate.requireAllowed("http", "example.com")
        assertEquals(listOf(8080, 80), seenPorts)
    }

    @Test
    fun `cross host redirect strips credential headers but same host keeps them`() {
        CleartextGate.handler = { _, _, _ -> true }
        val origin = taggedOrigin(
            Request.Builder().url("https://api.example.com/v1")
                .header("X-Auth-Token", "secret")
                .build(),
        )
        val cross = FakeChain(origin.newBuilder().url("https://cdn.example.net/file").build())
        CleartextNetworkInterceptor().intercept(cross)
        assertEquals(null, checkNotNull(cross.proceeded).header("X-Auth-Token"))

        val same = FakeChain(origin.newBuilder().url("https://api.example.com/other").build())
        CleartextNetworkInterceptor().intercept(same)
        assertEquals("secret", checkNotNull(same.proceeded).header("X-Auth-Token"))

        // Same host, different port is a different origin service.
        val otherPort = FakeChain(origin.newBuilder().url("https://api.example.com:8443/other").build())
        CleartextNetworkInterceptor().intercept(otherPort)
        assertEquals(null, checkNotNull(otherPort.proceeded).header("X-Auth-Token"))
    }

    @Test
    fun `credential header name matching is segment based`() {
        assertTrue(isCredentialHeaderName("Authorization"))
        assertTrue(isCredentialHeaderName("X-Api-Key"))
        assertTrue(isCredentialHeaderName("x_session_id"))
        assertTrue(isCredentialHeaderName("authToken"))
        assertTrue(isCredentialHeaderName("accessToken"))
        assertTrue(isCredentialHeaderName("X-Amz-Signature"))
        assertTrue(isCredentialHeaderName("X-TC3-Signature"))
        assertTrue(isCredentialHeaderName("X-JWT"))
        assertTrue(isCredentialHeaderName("X-CSRF-Token"))
        assertTrue(isCredentialHeaderName("authtoken"))
        assertTrue(isCredentialHeaderName("sessionid"))
        assertTrue(isCredentialHeaderName("X-AccessKey"))
        assertFalse(isCredentialHeaderName("Content-Type"))
        assertFalse(isCredentialHeaderName("X-Custom"))
        assertFalse(isCredentialHeaderName("X-Request-Id"))
    }

}
