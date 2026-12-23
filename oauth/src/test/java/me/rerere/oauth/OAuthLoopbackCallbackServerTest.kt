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
                session.awaitCallback(2.seconds).also { session.close() }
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

    private fun execute(url: String) = httpClient.newCall(
        Request.Builder()
            .url(url)
            .build()
    ).execute()
}
