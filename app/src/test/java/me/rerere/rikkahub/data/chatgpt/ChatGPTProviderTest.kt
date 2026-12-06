package me.rerere.rikkahub.data.chatgpt

import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatGPTProviderTest {
    @Test
    fun `toCodexSetting keeps identity and config`() {
        val model = Model(id = Uuid.random(), modelId = "gpt-5")
        val chatgpt = ProviderSetting.ChatGPT(
            id = Uuid.random(),
            enabled = true,
            name = "My ChatGPT",
            models = listOf(model),
            balanceOption = BalanceOption(enabled = true),
            customHeaders = listOf(CustomHeader("X-Test", "1")),
            builtIn = true,
        )

        val codex = chatgpt.toCodexSetting()

        assertEquals(chatgpt.id, codex.id)
        assertEquals(chatgpt.enabled, codex.enabled)
        assertEquals(chatgpt.name, codex.name)
        assertEquals(chatgpt.models, codex.models)
        assertEquals(chatgpt.balanceOption, codex.balanceOption)
        assertEquals(chatgpt.customHeaders, codex.customHeaders)
        assertEquals(chatgpt.builtIn, codex.builtIn)
        assertEquals("codex", codex.providerKey)
    }
}
