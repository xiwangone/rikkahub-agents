package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for the thinking-mode selection in [ClaudeProvider.buildMessageRequest].
 *
 * Adaptive thinking (`type: "adaptive"` + `output_config.effort`) only works on
 * Claude 4.6 and later; older reasoning models only accept manual extended
 * thinking (`type: "enabled"` + `budget_tokens`) and return 400 for adaptive.
 */
class ClaudeThinkingRequestTest {
    private lateinit var provider: ClaudeProvider

    @Before
    fun setUp() {
        provider = ClaudeProvider(OkHttpClient())
    }

    private fun buildRequest(
        modelId: String,
        reasoningLevel: ReasoningLevel,
        maxTokens: Int? = null,
    ): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType!!
        )
        method.isAccessible = true
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = listOf(ModelAbility.REASONING)),
            reasoningLevel = reasoningLevel,
            maxTokens = maxTokens,
        )
        return method.invoke(
            provider,
            ProviderSetting.Claude(promptCaching = false),
            listOf(UIMessage.user("hello")),
            params,
            false,
        ) as JsonObject
    }

    @Test
    fun `sonnet 4-5 uses manual thinking with budget`() {
        val request = buildRequest("claude-sonnet-4-5", ReasoningLevel.HIGH)

        val thinking = request["thinking"]?.jsonObject
        assertEquals("enabled", thinking?.get("type")?.jsonPrimitive?.content)
        assertEquals(8_000, thinking?.get("budget_tokens")?.jsonPrimitive?.content?.toInt())
        assertNull("manual mode must not send output_config", request["output_config"])
    }

    @Test
    fun `manual budget is clamped to the 1024 minimum`() {
        // LOW carries budgetTokens=1000, below the API minimum of 1024.
        val request = buildRequest("claude-haiku-4-5", ReasoningLevel.LOW)

        val thinking = request["thinking"]?.jsonObject
        assertEquals("enabled", thinking?.get("type")?.jsonPrimitive?.content)
        assertEquals(1_024, thinking?.get("budget_tokens")?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun `manual mode handles prefixed ids and date suffixes`() {
        val prefixed = buildRequest("anthropic/claude-sonnet-4-5", ReasoningLevel.MEDIUM)
        assertEquals(
            "enabled",
            prefixed["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content,
        )
        val dated = buildRequest("claude-haiku-4-5-20251001", ReasoningLevel.MEDIUM)
        assertEquals(
            "enabled",
            dated["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content,
        )
        assertEquals(
            2_000,
            dated["thinking"]?.jsonObject?.get("budget_tokens")?.jsonPrimitive?.content?.toInt(),
        )
    }

    @Test
    fun `claude 3-7 uses manual thinking`() {
        val request = buildRequest("claude-3-7-sonnet", ReasoningLevel.MEDIUM)

        val thinking = request["thinking"]?.jsonObject
        assertEquals("enabled", thinking?.get("type")?.jsonPrimitive?.content)
        assertEquals(2_000, thinking?.get("budget_tokens")?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun `opus 4-7 uses adaptive thinking with effort`() {
        val request = buildRequest("claude-opus-4-7", ReasoningLevel.HIGH)

        val thinking = request["thinking"]?.jsonObject
        assertEquals("adaptive", thinking?.get("type")?.jsonPrimitive?.content)
        assertEquals("summarized", thinking?.get("display")?.jsonPrimitive?.content)
        assertEquals(
            "high",
            request["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content,
        )
        assertNull("adaptive mode must not send budget_tokens", thinking?.get("budget_tokens"))
    }

    @Test
    fun `opus 4-6 auto uses adaptive thinking without effort`() {
        val request = buildRequest("claude-opus-4-6", ReasoningLevel.AUTO)

        val thinking = request["thinking"]?.jsonObject
        assertEquals("adaptive", thinking?.get("type")?.jsonPrimitive?.content)
        assertNull("AUTO must not send output_config", request["output_config"])
    }

    @Test
    fun `sonnet 5 max uses adaptive thinking with max effort`() {
        val request = buildRequest("claude-sonnet-5", ReasoningLevel.MAX)

        val thinking = request["thinking"]?.jsonObject
        assertEquals("adaptive", thinking?.get("type")?.jsonPrimitive?.content)
        assertEquals(
            "max",
            request["output_config"]?.jsonObject?.get("effort")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `reasoning off disables thinking on any model`() {
        val request = buildRequest("claude-sonnet-4-5", ReasoningLevel.OFF)

        assertEquals(
            "disabled",
            request["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `adaptive support detection matches model generations`() {
        assertTrue(claudeSupportsAdaptiveThinking("claude-opus-4-6"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-sonnet-4-6"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-opus-4-7"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-opus-4-8"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-sonnet-5"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-opus-5-5"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-fable-5-1"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-mythos-preview"))
        assertTrue(claudeSupportsAdaptiveThinking("anthropic/claude-opus-4-7"))

        assertFalse(claudeSupportsAdaptiveThinking("claude-opus-4-5"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-sonnet-4-5"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-haiku-4-5"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-opus-4-1"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-3-7-sonnet"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-opus-4"))
        assertFalse(claudeSupportsAdaptiveThinking("some-unknown-model"))
    }

    @Test
    fun `date suffix is not read as a minor or major version`() {
        // 日期 20250514 不能被当成次版本号（否则 minor ≥ 6 误判为 adaptive）
        assertFalse(claudeSupportsAdaptiveThinking("claude-sonnet-4-20250514"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-opus-4-20250514"))
        assertFalse(claudeSupportsAdaptiveThinking("anthropic.claude-sonnet-4-20250514-v1:0"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-3-7-sonnet-20250219"))
        assertFalse(claudeSupportsAdaptiveThinking("claude-haiku-4-5-20251001"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-opus-4-6-20260205"))
        assertTrue(claudeSupportsAdaptiveThinking("claude-sonnet-4.6"))

        val request = buildRequest("claude-sonnet-4-20250514", ReasoningLevel.MEDIUM)
        assertEquals("enabled", request["thinking"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
    }

    @Test
    fun `manual thinking is omitted when max tokens leaves no valid budget`() {
        // budget_tokens 必须 ≥1024 且 < max_tokens；max_tokens ≤ 1024 时无合法预算
        for (maxTokens in listOf(1, 512, 1_024)) {
            val request = buildRequest("claude-haiku-4-5", ReasoningLevel.HIGH, maxTokens = maxTokens)
            assertNull("max_tokens=$maxTokens must not send thinking", request["thinking"])
        }
        // 刚好能放下最低预算
        val ok = buildRequest("claude-haiku-4-5", ReasoningLevel.HIGH, maxTokens = 1_025)
        val thinking = ok["thinking"]?.jsonObject
        assertEquals("enabled", thinking?.get("type")?.jsonPrimitive?.content)
        val budget = requireNotNull(thinking?.get("budget_tokens")?.jsonPrimitive?.content?.toInt())
        assertTrue(budget in 1_024 until 1_025)
    }
}
