package me.rerere.ai.provider.providers.google

import android.util.Log
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.common.android.Logging
import me.rerere.common.log.AppLogger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// 生产侧的 TAG 是 file-private，测试文件不可见：此处自备同值常量。
private const val TAG = "GoogleProvider"

// 对话内容只在调试构建进日志（见 Logging.isDebugLoggingEnabled）。
//
// parseGoogleMessage 与 parseSearchGroundingMetadata 记的两行都带原文：
// 前者是整份 grounding metadata（可能含搜索结果片段），后者是引用列表
// （标题与链接均来自搜索结果原文）。发布版只记数量，不记原文。
//
// 用录制 sink 驱动真实解析函数，开关各跑一遍，断言原文只在调试开启时出现。
class GoogleResponseContentLoggingTest {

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

    private fun groundingMessage(titleMarker: String, uriMarker: String): JsonObject =
        buildJsonObject {
            put("role", "model")
            put("content", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", "hello") })
                })
            })
            put("groundingMetadata", buildJsonObject {
                put("groundingChunks", buildJsonArray {
                    add(buildJsonObject {
                        put("web", buildJsonObject {
                            put("uri", uriMarker)
                            put("title", titleMarker)
                        })
                    })
                })
            })
        }

    private fun groundingMetadata(titleMarker: String, uriMarker: String): JsonObject =
        buildJsonObject {
            put("groundingChunks", buildJsonArray {
                add(buildJsonObject {
                    put("web", buildJsonObject {
                        put("uri", uriMarker)
                        put("title", titleMarker)
                    })
                })
            })
        }

    private fun parseMessageLines() =
        recorded.filter { it.second == "GoogleProvider" && it.third.startsWith("parseMessage:") }

    private fun groundingLines() =
        recorded.filter { it.second == "GoogleProvider" && it.third.startsWith("parseSearchGroundingMetadata:") }

    @Test
    fun `debug off parseGoogleMessage logs citation count not grounding content`() {
        Logging.setDebugLoggingEnabled(false)
        val title = "grounding-title-marker-7f3a"
        val uri = "https://example.invalid/grounding-uri-marker-7f3a"

        val message = parseGoogleMessage(groundingMessage(title, uri))
        assertEquals("one citation must be parsed", 1, message.annotations.size)

        val lines = parseMessageLines()
        assertEquals("parseMessage must log exactly one line, got $lines", 1, lines.size)
        assertEquals("release build gets the citation count, got: ${lines[0].third}", "parseMessage: 1 grounding chunks", lines[0].third)
        assertTrue("no line may contain the grounding title", recorded.none { it.third.contains(title) })
        assertTrue("no line may contain the grounding uri", recorded.none { it.third.contains(uri) })
    }

    @Test
    fun `debug on parseGoogleMessage logs full grounding metadata`() {
        Logging.setDebugLoggingEnabled(true)
        val title = "grounding-title-marker-7f3a"
        val uri = "https://example.invalid/grounding-uri-marker-7f3a"

        parseGoogleMessage(groundingMessage(title, uri))

        val lines = parseMessageLines()
        assertEquals("parseMessage must log exactly one line, got $lines", 1, lines.size)
        assertTrue("debug build logs the grounding title, got: ${lines[0].third}", lines[0].third.contains(title))
        assertTrue("debug build logs the grounding uri, got: ${lines[0].third}", lines[0].third.contains(uri))
    }

    @Test
    fun `debug off parseSearchGroundingMetadata logs count not citation titles`() {
        Logging.setDebugLoggingEnabled(false)
        val title = "citation-title-marker-9c1e"
        val uri = "https://example.invalid/citation-uri-marker-9c1e"

        val citations = parseSearchGroundingMetadata(groundingMetadata(title, uri))
        assertEquals("one citation must be parsed", 1, citations.size)

        val lines = groundingLines()
        assertEquals("parseSearchGroundingMetadata must log exactly one line, got $lines", 1, lines.size)
        assertEquals("release build gets the citation count, got: ${lines[0].third}", "parseSearchGroundingMetadata: 1 citations", lines[0].third)
        assertTrue("no line may contain the citation title", recorded.none { it.third.contains(title) })
        assertTrue("no line may contain the citation uri", recorded.none { it.third.contains(uri) })
    }

    @Test
    fun `debug on parseSearchGroundingMetadata logs full citation list`() {
        Logging.setDebugLoggingEnabled(true)
        val title = "citation-title-marker-9c1e"
        val uri = "https://example.invalid/citation-uri-marker-9c1e"

        parseSearchGroundingMetadata(groundingMetadata(title, uri))

        val lines = groundingLines()
        assertEquals("parseSearchGroundingMetadata must log exactly one line, got $lines", 1, lines.size)
        assertTrue("debug build logs the citation title, got: ${lines[0].third}", lines[0].third.contains(title))
        assertTrue("debug build logs the citation uri, got: ${lines[0].third}", lines[0].third.contains(uri))
    }

    @Test
    fun `debug off parseGoogleMessage without grounding logs zero chunks`() {
        Logging.setDebugLoggingEnabled(false)
        val message = buildJsonObject {
            put("role", "model")
            put("content", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", "hello") })
                })
            })
        }

        parseGoogleMessage(message)

        val lines = parseMessageLines()
        assertEquals("parseMessage must log exactly one line, got $lines", 1, lines.size)
        assertEquals("no grounding metadata means zero chunks, got: ${lines[0].third}", "parseMessage: 0 grounding chunks", lines[0].third)
    }

    // --- Stream termination (decoder raises prompt-feedback block) ---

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

    private fun streamTextWith(client: OkHttpClient) = runBlocking {
        val provider = GoogleProvider(client)
        runCatching {
            withTimeout(10_000) {
                provider.streamText(
                    providerSetting = ProviderSetting.Google(
                        apiKey = "fixture-key-not-a-credential",
                    ),
                    messages = listOf(UIMessage.user("hi")),
                    params = TextGenerationParams(model = Model(modelId = "gemini-test")),
                ).toList()
            }
        }
    }

    private fun streamTerminatedLines() =
        recorded.filter { it.second == TAG && it.third.startsWith("Stream terminated:") }

    @Test
    fun `debug off stream termination logs type and length not event data`() {
        Logging.setDebugLoggingEnabled(false)
        val marker = "stream-terminated-marker-4d2b"
        val sseBody = "data: {\"promptFeedback\":{\"blockReason\":\"$marker\"}}\n\n"

        val result = streamTextWith(clientReturningSse(sseBody))
        assertTrue("stream must fail on prompt-feedback block, but it completed: $result", result.isFailure)

        val lines = streamTerminatedLines()
        assertEquals("stream termination must log exactly one line, got $lines", 1, lines.size)
        assertEquals('E', lines[0].first)
        assertTrue("release build gets the length, got: ${lines[0].third}", lines[0].third.contains("len="))
        assertTrue("no line may contain the event data", recorded.none { it.third.contains(marker) })
    }

    @Test
    fun `debug on stream termination logs full event data`() {
        Logging.setDebugLoggingEnabled(true)
        val marker = "stream-terminated-marker-4d2b"
        val sseBody = "data: {\"promptFeedback\":{\"blockReason\":\"$marker\"}}\n\n"

        val result = streamTextWith(clientReturningSse(sseBody))
        assertTrue("stream must fail on prompt-feedback block, but it completed: $result", result.isFailure)

        val lines = streamTerminatedLines()
        assertEquals("stream termination must log exactly one line, got $lines", 1, lines.size)
        assertTrue("debug build logs the event data, got: ${lines[0].third}", lines[0].third.contains(marker))
    }
}
