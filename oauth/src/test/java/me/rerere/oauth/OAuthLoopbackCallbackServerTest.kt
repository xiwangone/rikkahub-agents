package me.rerere.oauth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class OAuthLoopbackCallbackServerTest {
    private val httpClient = OkHttpClient()

    @Test
    fun `callback is delivered only to matching state`() = runBlocking {
        val server = OAuthLoopbackCallbackServer()
        val session = server.openSession("expected-state")
        try {
            assertTrue(session.redirectUri.startsWith("http://localhost:"))
            execute("${session.redirectUri}?code=wrong-code&state=wrong-state").use { response ->
                assertEquals(400, response.code)
                val invalidBody = response.body.string()
                // 无效回调只给返回按钮，不自动跳转
                assertTrue(invalidBody.contains("href=\"rikkahub://open\""))
                assertFalse(invalidBody.contains("http-equiv=\"refresh\""))
                assertFalse(invalidBody.contains("window.location.replace"))
            }

            val callbackAndClose = async(Dispatchers.IO) {
                session.awaitCallback(10.seconds).also { session.close() }
            }
            withContext(Dispatchers.IO) {
                execute("${session.redirectUri}?code=auth-code&state=expected-state").use { response ->
                    assertEquals(200, response.code)
                    val successBody = response.body.string()
                    assertTrue(successBody.contains("Authorization complete"))
                    // 成功页自动深链回 App，并留手动返回按钮兜底
                    assertTrue(successBody.contains("http-equiv=\"refresh\""))
                    assertTrue(successBody.contains("window.location.replace(\"rikkahub://open\")"))
                    assertTrue(successBody.contains("href=\"rikkahub://open\""))
                    assertTrue(successBody.contains("Return to Yao"))
                    // 终态页带品牌标识（内联图标 + 名称），纯本地无外部资源
                    assertTrue(successBody.contains("brand-name"))
                    assertFalse(successBody.contains("src=\"http"))
                    assertFalse(successBody.contains("href=\"http"))
                }
            }

            val callback = callbackAndClose.await()
            assertEquals("auth-code", callback?.code)
            assertEquals("expected-state", callback?.state)
            assertFalse(callback?.error != null)
        } finally {
            session.close()
        }
    }

    @Test
    fun `error callback shows reason and waits before returning`() = runBlocking {
        val server = OAuthLoopbackCallbackServer()
        val session = server.openSession("error-state")
        try {
            val callbackAndClose = async(Dispatchers.IO) {
                session.awaitCallback(10.seconds).also { session.close() }
            }
            withContext(Dispatchers.IO) {
                execute(
                    "${session.redirectUri}?error=access_denied" +
                        "&error_description=User%20%3Cb%3Edenied%3C%2Fb%3E&state=error-state",
                ).use { response ->
                    assertEquals(200, response.code)
                    val body = response.body.string()
                    assertTrue(body.contains("Authorization failed"))
                    // 失败原因写在页面上且已转义，不注入原始 HTML。
                    assertTrue(body.contains("access_denied"))
                    assertTrue(body.contains("User &lt;b&gt;denied&lt;/b&gt;"))
                    assertFalse(body.contains("<b>denied</b>"))
                    // 错误页停留足够久读完原因再自动返回，按钮仍在。
                    assertTrue(body.contains("content=\"8; url=rikkahub://open\""))
                    assertTrue(body.contains(", 8000)"))
                    assertTrue(body.contains("href=\"rikkahub://open\""))
                }
            }
            val callback = callbackAndClose.await()
            assertEquals("access_denied", callback?.error)
            assertEquals("User <b>denied</b>", callback?.errorDescription)
        } finally {
            session.close()
        }
    }

    @Test
    fun `error detail suffix trims bounds and dedupes`() {
        assertEquals("", oauthErrorDetailSuffix(null, "  "))
        assertEquals(" (access_denied)", oauthErrorDetailSuffix(" access_denied ", null))
        assertEquals(
            " (access_denied: denied)",
            oauthErrorDetailSuffix("access_denied", "denied"),
        )
        assertEquals(" (same)", oauthErrorDetailSuffix("same", "same"))
        val long = oauthErrorDetailSuffix("e", "x".repeat(500))
        assertTrue(long.length < 230)
    }

    private fun execute(url: String) = httpClient.newCall(
        Request.Builder()
            .url(url)
            .build()
    ).execute()
}
