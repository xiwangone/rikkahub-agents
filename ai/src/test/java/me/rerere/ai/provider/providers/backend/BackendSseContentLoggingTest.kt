package me.rerere.ai.provider.providers.backend

import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.common.android.Logging
import me.rerere.common.log.AppLogger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// 对话内容只在调试构建进日志（见 Logging.isDebugLoggingEnabled）。
//
// 后端 SSE 事件解析失败时，旧行为把事件原文前 200 字直接写进错误日志；
// 事件体就是模型输出原文。调试构建仍可记片段便于排障，发布版只记长度。
//
// 用拦截器返回一段非法 JSON 的 SSE 事件，驱动真实 BackendSseClient，
// 等错误行出现后断言原文只在调试开启时出现。
class BackendSseContentLoggingTest {

    private val recorded = mutableListOf<Triple<Char, String, String>>()

    private val recordingSink =
        object : AppLogger.Sink {
            override fun d(tag: String, message: String) {
                recorded += Triple('D', tag, message)
            }

            override fun i(tag: String, message: String) {
                recorded += Triple('I', tag, message)
            }

            override fun w(tag: String, message: String) {
                recorded += Triple('W', tag, message)
            }

            override fun w(tag: String, message: String, tr: Throwable?) {
                recorded += Triple('W', tag, message)
            }

            override fun e(tag: String, message: String) {
                recorded += Triple('E', tag, message)
            }

            override fun e(tag: String, message: String, tr: Throwable?) {
                recorded += Triple('E', tag, message)
            }
        }

    // AppLogger 没有卸载接口；测试后装一个直通 logcat 的 sink，让同 JVM 内
    // 后续测试的 AppLogger 调用恢复默认行为（只记录、不干预）。
    private val logcatSink =
        object : AppLogger.Sink {
            override fun d(tag: String, message: String) {
                Log.d(tag, message)
            }

            override fun i(tag: String, message: String) {
                Log.i(tag, message)
            }

            override fun w(tag: String, message: String) {
                Log.w(tag, message)
            }

            override fun w(tag: String, message: String, tr: Throwable?) {
                Log.w(tag, message, tr)
            }

            override fun e(tag: String, message: String) {
                Log.e(tag, message)
            }

            override fun e(tag: String, message: String, tr: Throwable?) {
                Log.e(tag, message, tr)
            }
        }

    @Before
    fun installRecordingSink() {
        recorded.clear()
        AppLogger.install(recordingSink)
    }

    @After
    fun restoreDefaults() {
        AppLogger.install(logcatSink)
        Logging.setDebugLoggingEnabled(false)
    }

    private fun clientReturningSse(sseBody: String): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body(sseBody.toResponseBody("text/event-stream".toMediaType()))
                    .build()
            }
            .build()

    private suspend fun awaitLogLine(
        predicate: (Triple<Char, String, String>) -> Boolean,
        timeoutMs: Long = 5_000,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (recorded.any(predicate)) return true
            delay(50)
        }
        return recorded.any(predicate)
    }

    private fun parseFailureLines() =
        recorded.filter { it.second == "BackendSse" && it.third.startsWith("事件 JSON 解析失败") }

    @Test
    fun `debug off event parse failure logs length not event data`() = runBlocking {
        Logging.setDebugLoggingEnabled(false)
        val marker = "backend-sse-parse-marker-8e5f"
        val sse = BackendSseClient(
            baseUrl = "http://127.0.0.1:9",
            reconnectEnabled = false,
            client = clientReturningSse("data: not-json-$marker\n\n"),
        )
        try {
            sse.connect()
            assertTrue(
                "parse failure must be logged, got $recorded",
                awaitLogLine({ it.third.startsWith("事件 JSON 解析失败") }),
            )
            val lines = parseFailureLines()
            assertTrue("release build gets the length, got: $lines", lines.any { it.third.contains("len=") })
            assertTrue("no line may contain the event data", recorded.none { it.third.contains(marker) })
        } finally {
            sse.close()
        }
    }

    @Test
    fun `debug on event parse failure logs event snippet`() = runBlocking {
        Logging.setDebugLoggingEnabled(true)
        val marker = "backend-sse-parse-marker-8e5f"
        val sse = BackendSseClient(
            baseUrl = "http://127.0.0.1:9",
            reconnectEnabled = false,
            client = clientReturningSse("data: not-json-$marker\n\n"),
        )
        try {
            sse.connect()
            assertTrue(
                "parse failure must be logged, got $recorded",
                awaitLogLine({ it.third.startsWith("事件 JSON 解析失败") }),
            )
            val lines = parseFailureLines()
            assertTrue("debug build logs the event snippet, got: $lines", lines.any { it.third.contains(marker) })
        } finally {
            sse.close()
        }
    }
}
