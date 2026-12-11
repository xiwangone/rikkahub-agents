package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.TokenUsage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for ChatCompletionsAPI token usage parsing.
 */
class ChatCompletionsUsageParsingTest {

    // Helper to invoke the top-level parseTokenUsage (ChatCompletionsResponseParser.kt).
    // 同名成员已不存在，反射会 NoSuchMethodException；用全限定名避开与本方法重名。
    private fun parseTokenUsage(usage: JsonObject?): TokenUsage? =
        me.rerere.ai.provider.providers.openai.parseTokenUsage(usage)

    // #1576: cached tokens 按 provider 方言兜底解析
    @Test
    fun `cached tokens fall back across provider dialects`() {
        fun usage(jsonStr: String) = parseTokenUsage(Json.parseToJsonElement(jsonStr).jsonObject)

        // OpenAI 官方嵌套格式
        assertEquals(
            12,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":12}}""")?.cachedTokens
        )
        // Moonshot 顶层 cached_tokens
        assertEquals(
            7,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"cached_tokens":7}""")?.cachedTokens
        )
        // DeepSeek 顶层 prompt_cache_hit_tokens
        assertEquals(
            5,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_cache_hit_tokens":5,"prompt_cache_miss_tokens":3}""")?.cachedTokens
        )
        // 嵌套字段优先于顶层兜底
        assertEquals(
            12,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2,"prompt_tokens_details":{"cached_tokens":12},"cached_tokens":7}""")?.cachedTokens
        )
        // 都没有时为 0
        assertEquals(
            0,
            usage("""{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}""")?.cachedTokens
        )
    }

    @Test
    fun `parseTokenUsage returns null for invalid missing usage`() {
        assertNull(parseTokenUsage(null))
    }

    @Test
    fun `parseTokenUsage zeroes malformed scalar fields`() {
        val usage = parseTokenUsage(
            Json.parseToJsonElement(
                """{"prompt_tokens":"bad","completion_tokens":true,"total_tokens":null,""" +
                    """"cached_tokens":"bad","prompt_tokens_details":"junk","cost":"bad"}""",
            ).jsonObject,
        )
        assertEquals(0, usage?.promptTokens)
        assertEquals(0, usage?.completionTokens)
        assertEquals(0, usage?.totalTokens)
        assertEquals(0, usage?.cachedTokens)
        assertNull(usage?.cost)
    }

    @Test
    fun `parseTokenUsage parses reported cost`() {
        val usage = parseTokenUsage(
            Json.parseToJsonElement(
                """{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7,"cost":0.5}""",
            ).jsonObject,
        )
        assertEquals(3, usage?.promptTokens)
        assertEquals(4, usage?.completionTokens)
        assertEquals(7, usage?.totalTokens)
        assertEquals(0.5, usage?.cost)
    }

    @Test
    fun `parseTokenUsage drops malformed non scalar fields`() {
        val usage = parseTokenUsage(
            Json.parseToJsonElement(
                """{"prompt_tokens":{},"completion_tokens":[],"total_tokens":3,"cost":{}}"""
            ).jsonObject
        )
        assertEquals(0, usage?.promptTokens)
        assertEquals(0, usage?.completionTokens)
        assertEquals(3, usage?.totalTokens)
        assertNull(usage?.cost)
    }
}
