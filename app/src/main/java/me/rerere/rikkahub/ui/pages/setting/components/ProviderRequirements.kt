package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.ui.components.ui.TagType

/**
 * A user-facing precondition the provider needs before it can actually run inference. Rendered
 * as a tag on the provider card so users know what's missing without having to open the
 * detail page.
 *
 * Add new conditions by extending [ProviderRequirement.from] for the relevant subtype — the
 * card pulls the list automatically.
 */
data class ProviderRequirement(
    val label: String,
    val severity: TagType,
) {
    companion object {
        /**
         * Returns the user-visible preconditions for the given provider. Empty list = nothing
         * special required (typical OpenAI / Google / Claude / custom-OpenAI-compatible
         * providers — everything is server-side, just an API key).
         *
         * Subscription providers (Codex / ChatGPT / Gemini OAuth / Grok) report a
         * "not signed in" warning when [oauthAccountCount] is 0. The label is passed
         * in from the composition layer so this stays a pure function: its text
         * comes from strings, never hardcoded here. A null count means the caller
         * does not know the account state, and no tag is shown.
         */
        fun from(
            provider: ProviderSetting,
            oauthAccountCount: Int? = null,
            notLoggedInLabel: String? = null,
        ): List<ProviderRequirement> =
            when (provider) {
                is ProviderSetting.AICore -> {
                    listOf(
                        ProviderRequirement(
                            "Requires AICore beta",
                            TagType.WARNING,
                        ),
                        ProviderRequirement(
                            "Pixel 8 / 9 / 10",
                            TagType.INFO,
                        ),
                    )
                }

                is ProviderSetting.LiteRtLocal -> {
                    listOf(
                        ProviderRequirement(
                            "On-device · ~1.5 GB",
                            TagType.INFO,
                        ),
                    )
                }

                is ProviderSetting.LlamaCppLocal -> {
                    listOf(
                        ProviderRequirement(
                            "On-device · CPU only",
                            TagType.INFO,
                        ),
                    )
                }

                is ProviderSetting.Codex,
                is ProviderSetting.ChatGPT,
                is ProviderSetting.GeminiOAuth,
                is ProviderSetting.Grok -> {
                    val label = notLoggedInLabel
                    if (oauthAccountCount == 0 && !label.isNullOrEmpty()) {
                        listOf(ProviderRequirement(label, TagType.WARNING))
                    } else {
                        emptyList()
                    }
                }

                else -> {
                    emptyList()
                }
            }
    }
}

/**
 * Signed-in OAuth account count for a provider, from the per-type account
 * repositories (each type keeps its own app-wide pool; ChatGPT registrations
 * are separate from the Codex pool). Null for providers that do not sign in
 * through OAuth.
 */
internal fun oauthAccountCountFor(
    providerKey: String,
    codexCount: Int,
    geminiCount: Int,
    grokCount: Int,
    chatgptCount: Int = 0,
): Int? =
    when (providerKey) {
        "codex" -> codexCount
        "chatgpt" -> chatgptCount
        "gemini_oauth" -> geminiCount
        "grok" -> grokCount
        else -> null
    }
