package me.rerere.rikkahub.data.vault

import okhttp3.Request
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

class OAuth2TokenClientTest {

    private val config = OAuth2ClientConfig(
        clientId = "client-1",
        tokenUrl = "https://auth.example.com/oauth2/token",
        scope = "read write",
        apiBaseUrl = "https://compute.example.com",
    )

    @Test
    fun `token request uses basic auth and form grant without secret in body`() {
        val request: Request = OAuth2TokenClient.buildTokenRequest(config, "s3cr3t-value")
        val expectedBasic = Base64.getEncoder()
            .encodeToString("client-1:s3cr3t-value".toByteArray(Charsets.UTF_8))
        assertEquals("Basic $expectedBasic", request.header("Authorization"))
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        val body = buffer.readUtf8()
        assertTrue(body.contains("grant_type=client_credentials"))
        assertTrue(body.contains("scope=read+write"))
        assertTrue(!body.contains("s3cr3t-value"))
        assertTrue(!request.url.toString().contains("s3cr3t-value"))
    }

    @Test
    fun `parse token response honors expires and rejects non bearer`() {
        val parsed = OAuth2TokenClient.parseTokenResponse(
            """{"access_token":"tok-1","token_type":"bearer","expires_in":3600}""",
            nowMs = 1_000L,
        )
        assertNotNull(parsed)
        assertEquals("tok-1", parsed?.accessToken)
        assertEquals(1_000L + 3_600_000L, parsed?.expiresAtMs)
        assertNull(
            OAuth2TokenClient.parseTokenResponse(
                """{"access_token":"tok-1","token_type":"mac","expires_in":3600}""",
                nowMs = 1_000L,
            ),
        )
        assertNull(OAuth2TokenClient.parseTokenResponse("""{"error":"invalid_client"}""", 1_000L))
        // expires_in 缺失按 300 秒兜底
        val fallback = OAuth2TokenClient.parseTokenResponse("""{"access_token":"tok-2"}""", 0L)
        assertEquals(300_000L, fallback?.expiresAtMs)
    }

    @Test
    fun `cache reuses token until refresh skew then refetches`() {
        var now = 0L
        var fetches = 0
        val cache = OAuth2TokenCache(
            fetch = { _, _, at ->
                fetches++
                OAuth2CachedToken("tok-$fetches", at + 3_600_000L)
            },
            clock = { now },
        )
        assertEquals("tok-1", cache.tokenFor("EOS", config, "secret"))
        now = 3_500_000L
        assertEquals("tok-1", cache.tokenFor("EOS", config, "secret"))
        assertEquals(1, fetches)
        // 进入过期前 60 秒刷新窗口
        now = 3_600_000L - 30_000L
        assertEquals("tok-2", cache.tokenFor("EOS", config, "secret"))
        assertEquals(2, fetches)
    }

    @Test
    fun `cache slot changes when secret rotates`() {
        var now = 0L
        var fetches = 0
        val cache = OAuth2TokenCache(
            fetch = { _, _, at ->
                fetches++
                OAuth2CachedToken("tok-$fetches", at + 3_600_000L)
            },
            clock = { now },
        )
        assertEquals("tok-1", cache.tokenFor("EOS", config, "secret-a"))
        assertEquals(1, fetches)
        // secret 轮换：槽键摘要变化 → 旧槽不复用，重新换取
        assertEquals("tok-2", cache.tokenFor("EOS", config, "secret-b"))
        assertEquals(2, fetches)
        // 回到旧 secret 仍命中未过期的旧槽
        assertEquals("tok-1", cache.tokenFor("EOS", config, "secret-a"))
        assertEquals(2, fetches)
    }

    @Test
    fun `fetch failure propagates and does not cache`() {
        var attempts = 0
        val cache = OAuth2TokenCache(
            fetch = { _, _, _ ->
                attempts++
                throw OAuth2TokenException("OAuth2 token request failed: HTTP 401 (invalid_client)")
            },
            clock = { 0L },
        )
        repeat(2) {
            val error = runCatching { cache.tokenFor("EOS", config, "secret") }.exceptionOrNull()
            assertTrue(error is OAuth2TokenException)
            assertTrue(error?.message?.contains("secret") == false)
        }
        assertEquals(2, attempts)
    }

    @Test
    fun `api target outside base url is rejected`() {
        assertNull(OAuth2TokenClient.validateApiTarget(config, "https://compute.example.com/v1/blocks"))
        assertNotNull(OAuth2TokenClient.validateApiTarget(config, "https://evil.example.com/v1/blocks"))
        assertNotNull(OAuth2TokenClient.validateApiTarget(config, "http://compute.example.com/v1/blocks"))
        val unbound = config.copy(apiBaseUrl = "")
        assertNull(OAuth2TokenClient.validateApiTarget(unbound, "https://anything.example.com/v1"))
    }

    @Test
    fun `token url must be https except private hosts`() {
        assertNull(OAuth2TokenClient.validateTokenUrl("https://auth.example.com/oauth2/token"))
        assertNull(OAuth2TokenClient.validateTokenUrl("http://127.0.0.1:8080/oauth2/token"))
        assertNull(OAuth2TokenClient.validateTokenUrl("http://192.168.1.10/oauth2/token"))
        assertNotNull(OAuth2TokenClient.validateTokenUrl("http://auth.example.com/oauth2/token"))
        assertNotNull(OAuth2TokenClient.validateTokenUrl("https://user:pass@auth.example.com/token"))
        assertNotNull(OAuth2TokenClient.validateTokenUrl("not a url"))
    }

    @Test
    fun `config requires client id and token url`() {
        assertNull(OAuth2ClientConfig.fromMeta(emptyMap()))
        assertNull(OAuth2ClientConfig.fromMeta(mapOf("client_id" to "x")))
        val parsed = OAuth2ClientConfig.fromMeta(
            mapOf(
                "client_id" to "x",
                "token_url" to "https://auth.example.com/oauth2/token",
                "api_base_url" to "https://compute.example.com",
            ),
        )
        assertEquals("x", parsed?.clientId)
        assertEquals("", parsed?.scope)
    }

    @Test
    fun `error code extraction only returns error field`() {
        assertEquals(
            "invalid_client",
            OAuth2TokenClient.parseErrorCode("""{"error":"invalid_client","error_description":"bad secret"}"""),
        )
        assertNull(OAuth2TokenClient.parseErrorCode("not json"))
    }

    @Test
    fun `refresh lock serializes same credential`() {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        runBlocking {
            val jobs = (1..8).map {
                async {
                    VaultOAuth2Tokens.withRefreshLock("REFRESH_CRED") {
                        val now = active.incrementAndGet()
                        maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                        delay(20)
                        active.decrementAndGet()
                    }
                }
            }
            jobs.forEach { it.await() }
        }
        assertEquals(1, maxActive.get())
    }
}
