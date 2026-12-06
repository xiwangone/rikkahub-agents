package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ProviderConfigureConvertToTest {
    @Test
    fun `convertTo should keep common fields, clear models and switch official endpoint to target default`() {
        val model = Model(
            id = Uuid.random(),
            modelId = "gpt-custom",
            displayName = "GPT Custom"
        )
        val balanceOption = BalanceOption(
            enabled = true,
            apiPath = "/custom/credits",
            resultPath = "data.balance"
        )
        val original = ProviderSetting.OpenAI(
            id = Uuid.random(),
            enabled = false,
            name = "My Provider",
            models = listOf(model),
            balanceOption = balanceOption,
            customHeaders = listOf(CustomHeader("User-Agent", "test-agent")),
            apiKey = "sk-test",
            baseUrl = "https://api.openai.com/v1"
        )

        val converted = original.convertTo("google")
        assertTrue(converted is ProviderSetting.Google)
        val google = converted as ProviderSetting.Google

        assertEquals(original.id, google.id)
        assertEquals(original.enabled, google.enabled)
        assertEquals(original.name, google.name)
        // convertTo clears models on type switch: model ids belong to the source
        // provider and would 404 under the new type (see convertTo in ProviderConfigure.kt).
        assertEquals(emptyList<Model>(), google.models)
        assertEquals(original.balanceOption, google.balanceOption)
        assertEquals(original.customHeaders, google.customHeaders)
        assertEquals(original.apiKey, google.apiKey)
        assertEquals("https://generativelanguage.googleapis.com/v1beta", google.baseUrl)
    }

    @Test
    fun `convertTo should preserve third-party host and replace version suffix`() {
        val original = ProviderSetting.OpenAI(
            name = "Proxy OpenAI",
            apiKey = "proxy-key",
            baseUrl = "https://gateway.example.com/api/v1"
        )

        val converted = original.convertTo("google") as ProviderSetting.Google
        assertEquals("https://gateway.example.com/api/v1beta", converted.baseUrl)
        assertEquals("gateway.example.com", converted.baseUrl.toHttpUrlOrNull()?.host)
    }

    @Test
    fun `convertTo should preserve third-party host and append target path when needed`() {
        val original = ProviderSetting.Google(
            name = "Proxy Google",
            apiKey = "proxy-google-key",
            baseUrl = "https://proxy.example.com/vendor/gemini"
        )

        val converted = original.convertTo("openai") as ProviderSetting.OpenAI
        assertEquals("https://proxy.example.com/vendor/gemini/v1", converted.baseUrl)
        assertEquals("proxy.example.com", converted.baseUrl.toHttpUrlOrNull()?.host)
    }

    @Test
    fun `convertTo should preserve third-party host when switching to claude`() {
        val original = ProviderSetting.OpenAI(
            name = "Proxy OpenAI",
            apiKey = "proxy-key",
            baseUrl = "https://gateway.example.com/proxy/v1beta"
        )

        val converted = original.convertTo("claude") as ProviderSetting.Claude
        assertEquals("https://gateway.example.com/proxy/v1", converted.baseUrl)
        assertEquals("gateway.example.com", converted.baseUrl.toHttpUrlOrNull()?.host)
    }

    @Test
    fun `convertTo should return same instance for same type`() {
        val original = ProviderSetting.OpenAI(
            name = "Same Type",
            apiKey = "same-key",
            baseUrl = "https://api.openai.com/v1"
        )

        val converted = original.convertTo("openai")
        assertSame(original, converted)
    }

    @Test
    fun `convertTo should keep original base url when source url is invalid`() {
        val original = ProviderSetting.Claude(
            name = "Invalid URL Provider",
            apiKey = "invalid-key",
            baseUrl = "not-a-url"
        )

        val converted = original.convertTo("openai") as ProviderSetting.OpenAI
        assertEquals("not-a-url", converted.baseUrl)
    }

    @Test
    fun `convertTo should switch to local llamacpp like local litert`() {
        val original = ProviderSetting.OpenAI(
            name = "My Provider",
            apiKey = "some-key",
            baseUrl = "https://api.openai.com/v1",
            models = listOf(Model(id = Uuid.random(), modelId = "gpt-custom", displayName = "GPT Custom")),
            customHeaders = listOf(CustomHeader("User-Agent", "test-agent")),
        )

        val converted = original.convertTo("local_llamacpp") as ProviderSetting.LlamaCppLocal
        assertEquals(original.id, converted.id)
        assertEquals(original.enabled, converted.enabled)
        assertEquals(original.name, converted.name)
        assertEquals(emptyList<Model>(), converted.models)
        assertEquals(original.balanceOption, converted.balanceOption)
        assertEquals(original.builtIn, converted.builtIn)

        // Parity with the local_litert arm: same source converts the same way,
        // including dropping custom headers (the local arms do not carry them over).
        val litert = original.convertTo("local_litert") as ProviderSetting.LiteRtLocal
        assertEquals(litert.id, converted.id)
        assertEquals(litert.enabled, converted.enabled)
        assertEquals(litert.name, converted.name)
        assertEquals(emptyList<Model>(), litert.models)
        assertEquals(emptyList<CustomHeader>(), converted.customHeaders)
        assertEquals(litert.customHeaders, converted.customHeaders)
    }

    @Test
    fun `chatgpt has no baseUrl to reset`() {
        val chatgpt = ProviderSetting.ChatGPT()
        assertEquals("", chatgpt.defaultBaseUrlForReset())
        assertTrue(chatgpt.isUsingDefaultBaseUrl())
        assertSame(chatgpt, chatgpt.resetBaseUrlToDefault())
    }

    @Test
    fun `convertTo from chatgpt keeps id and name, clears models and credentials`() {
        val original = ProviderSetting.ChatGPT(
            id = Uuid.random(),
            enabled = true,
            name = "My ChatGPT",
            models = listOf(Model(id = Uuid.random(), modelId = "gpt-5")),
        )

        val converted = original.convertTo("openai") as ProviderSetting.OpenAI
        assertEquals(original.id, converted.id)
        assertEquals(original.name, converted.name)
        assertEquals(emptyList<Model>(), converted.models)
        assertEquals("", converted.apiKey)
        assertEquals("", converted.baseUrl)
    }

    @Test
    fun `convertTo should switch openai to deepseek keeping key and endpoint`() {
        val original = ProviderSetting.OpenAI(
            name = "My DeepSeek",
            apiKey = "sk-deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            models = listOf(Model(id = Uuid.random(), modelId = "gpt-4o", displayName = "GPT-4o")),
        )

        val converted = original.convertTo("deepseek") as ProviderSetting.DeepSeek
        assertEquals(original.id, converted.id)
        assertEquals(original.name, converted.name)
        assertEquals(original.apiKey, converted.apiKey)
        assertEquals("https://api.deepseek.com/v1", converted.baseUrl)
        assertEquals(emptyList<Model>(), converted.models)
    }

    @Test
    fun `convertTo should switch deepseek to openai resetting official endpoint`() {
        val original = ProviderSetting.DeepSeek(
            name = "DeepSeek",
            apiKey = "sk-deepseek",
            baseUrl = "https://api.deepseek.com/v1",
        )

        val converted = original.convertTo("openai") as ProviderSetting.OpenAI
        assertEquals(original.id, converted.id)
        assertEquals(original.apiKey, converted.apiKey)
        assertEquals("https://api.openai.com/v1", converted.baseUrl)
        assertEquals(emptyList<Model>(), converted.models)
    }

    @Test
    fun `convertTo openai_compatible clears the official endpoint`() {
        val original = ProviderSetting.OpenAI(
            name = "OpenAI",
            apiKey = "sk-test",
            baseUrl = "https://api.openai.com/v1",
        )

        val converted = original.convertTo("openai_compatible") as ProviderSetting.OpenAI
        assertEquals(original.id, converted.id)
        assertEquals(original.name, converted.name)
        assertEquals(original.apiKey, converted.apiKey)
        assertEquals("", converted.baseUrl)
        assertEquals(emptyList<Model>(), converted.models)
    }

    @Test
    fun `convertTo openai_compatible keeps a third-party endpoint`() {
        val original = ProviderSetting.OpenAI(
            name = "Proxy",
            apiKey = "sk-test",
            baseUrl = "https://gateway.example.com/api/v1",
        )

        val converted = original.convertTo("openai_compatible") as ProviderSetting.OpenAI
        assertEquals("https://gateway.example.com/api/v1", converted.baseUrl)
    }
}
