package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderSettingTest {
    @Test
    fun `supportsBuiltInSearch follows provider capability`() {
        // OpenAI：只有 Responses API 有 web_search 工具
        assertFalse(ProviderSetting.OpenAI().supportsBuiltInSearch)
        assertTrue(ProviderSetting.OpenAI().copy(useResponseApi = true).supportsBuiltInSearch)
        assertTrue(ProviderSetting.Google().supportsBuiltInSearch)
        assertTrue(ProviderSetting.Claude().supportsBuiltInSearch)
        // GeminiOAuth 走 Google 的请求实现，同样支持
        assertTrue(ProviderSetting.GeminiOAuth().supportsBuiltInSearch)
        // 端侧模型与未实现内置搜索的提供商不支持
        assertFalse(ProviderSetting.AICore().supportsBuiltInSearch)
        assertFalse(ProviderSetting.LiteRtLocal().supportsBuiltInSearch)
        assertFalse(ProviderSetting.LlamaCppLocal().supportsBuiltInSearch)
        assertFalse(ProviderSetting.Codex().supportsBuiltInSearch)
        assertFalse(ProviderSetting.ChatGPT().supportsBuiltInSearch)
        assertFalse(ProviderSetting.Grok().supportsBuiltInSearch)
        assertFalse(ProviderSetting.DeepSeek().supportsBuiltInSearch)
        assertFalse(ProviderSetting.Backend().supportsBuiltInSearch)
    }

    @Test
    fun `chatgpt is a subscription type without a default seed`() {
        val chatgpt = ProviderSetting.ChatGPT()
        assertEquals("chatgpt", chatgpt.providerKey)
        assertEquals(emptyList<Model>(), chatgpt.models)
        assertTrue(chatgpt.builtIn)
        // Subscription types are added from the sheet, not from Types.
        assertFalse(ProviderSetting.Types.contains("chatgpt"))
    }

    @Test
    fun `chatgpt round-trips through polymorphic serialization`() {
        val original = ProviderSetting.ChatGPT(
            name = "ChatGPT",
            enabled = true,
        )
        val json = Json.encodeToString(ProviderSetting.serializer(), original)
        assertTrue(json.contains("\"chatgpt\""))
        val decoded = Json.decodeFromString(ProviderSetting.serializer(), json)
        assertEquals(original, decoded)
    }

    @Test
    fun `deepseek ships with flash and v4 pro models`() {
        val deepseek = ProviderSetting.DeepSeek()
        assertEquals("deepseek", deepseek.providerKey)
        assertEquals("https://api.deepseek.com/v1", deepseek.baseUrl)
        assertEquals("/chat/completions", deepseek.chatCompletionsPath)
        // 旧名 deepseek-chat / deepseek-reasoner 已停用
        assertEquals(
            listOf("deepseek-flash", "deepseek-v4-pro"),
            deepseek.models.map { it.modelId },
        )
        // 固定 UUID 沿用旧默认模型，已有引用不失效
        assertEquals(
            listOf(
                "dee95e01-1111-4000-8000-000000000001",
                "dee95e01-1111-4000-8000-000000000002",
            ),
            deepseek.models.map { it.id.toString() },
        )
        val (flash, pro) = deepseek.models
        assertTrue(flash.abilities.containsAll(listOf(ModelAbility.TOOL, ModelAbility.REASONING)))
        assertTrue(pro.abilities.containsAll(listOf(ModelAbility.TOOL, ModelAbility.REASONING)))
        // flash 支持视觉；v4-pro 官方不支持视觉
        assertTrue(Modality.IMAGE in flash.inputModalities)
        assertFalse(Modality.IMAGE in pro.inputModalities)
        assertTrue(ProviderSetting.Types.contains("deepseek"))
    }

    @Test
    fun `deepseek round-trips through polymorphic serialization`() {
        val original = ProviderSetting.DeepSeek(
            name = "DeepSeek",
            apiKey = "sk-test",
            baseUrl = "https://api.deepseek.com/v1",
        )
        val json = Json.encodeToString(ProviderSetting.serializer(), original)
        assertTrue(json.contains("\"deepseek\""))
        val decoded = Json.decodeFromString(ProviderSetting.serializer(), json)
        assertEquals(original, decoded)
    }
}
