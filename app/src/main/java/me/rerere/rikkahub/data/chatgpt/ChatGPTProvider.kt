package me.rerere.rikkahub.data.chatgpt

import kotlinx.coroutines.flow.Flow
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.codex.CodexProvider

/**
 * ChatGPT subscription talks to the same Codex backend with the same ChatGPT
 * account OAuth login as the Codex provider, so the request logic lives in
 * [CodexProvider]; this adapter only translates the setting shape.
 *
 * The two provider types deliberately share one account store
 * ([me.rerere.rikkahub.data.codex.CodexAccountRepository] and its OAuth
 * manager): a second OAuth manager would fight Codex over the 1455 callback
 * port, and a second refresh token for the same account would be invalidated
 * by rotation when the other side refreshes.
 */
class ChatGPTProvider(
    private val codexProvider: CodexProvider,
) : Provider<ProviderSetting.ChatGPT> {
    override suspend fun listModels(providerSetting: ProviderSetting.ChatGPT): List<Model> =
        codexProvider.listModels(providerSetting.toCodexSetting())

    override suspend fun generateText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult =
        codexProvider.generateText(providerSetting.toCodexSetting(), messages, params)

    override suspend fun streamText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> =
        codexProvider.streamText(providerSetting.toCodexSetting(), messages, params)

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> =
        codexProvider.generateImage(providerSetting, params)
}

internal fun ProviderSetting.ChatGPT.toCodexSetting(): ProviderSetting.Codex =
    ProviderSetting.Codex(
        id = id,
        enabled = enabled,
        name = name,
        models = models,
        balanceOption = balanceOption,
        customHeaders = customHeaders,
        builtIn = builtIn,
    )
