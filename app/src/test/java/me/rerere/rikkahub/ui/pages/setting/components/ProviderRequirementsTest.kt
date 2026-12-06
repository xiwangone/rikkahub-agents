package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.ui.components.ui.TagType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRequirementsTest {
    @Test
    fun `llama cpp provider reports an on-device CPU-only requirement`() {
        val requirements = ProviderRequirement.from(ProviderSetting.LlamaCppLocal())

        assertEquals(1, requirements.size)
        assertEquals(TagType.INFO, requirements.single().severity)
    }

    @Test
    fun `openai provider has no special requirements`() {
        assertTrue(ProviderRequirement.from(ProviderSetting.OpenAI()).isEmpty())
    }

    @Test
    fun `codex provider with no accounts reports a not signed in warning`() {
        val requirements =
            ProviderRequirement.from(
                ProviderSetting.Codex(),
                oauthAccountCount = 0,
                notLoggedInLabel = "Not signed in",
            )

        assertEquals(1, requirements.size)
        assertEquals("Not signed in", requirements.single().label)
        assertEquals(TagType.WARNING, requirements.single().severity)
    }

    @Test
    fun `chatgpt with a signed in account reports no requirement`() {
        assertTrue(
            ProviderRequirement.from(
                ProviderSetting.ChatGPT(),
                oauthAccountCount = 1,
                notLoggedInLabel = "Not signed in",
            ).isEmpty(),
        )
    }

    @Test
    fun `subscription provider with unknown account state shows no tag`() {
        assertTrue(ProviderRequirement.from(ProviderSetting.Grok()).isEmpty())
        assertTrue(
            ProviderRequirement.from(
                ProviderSetting.GeminiOAuth(),
                oauthAccountCount = 0,
            ).isEmpty(),
        )
    }
}
