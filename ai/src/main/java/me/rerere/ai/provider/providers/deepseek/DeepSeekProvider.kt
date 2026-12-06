package me.rerere.ai.provider.providers.deepseek

import kotlinx.coroutines.flow.Flow
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage

/**
 * DeepSeek talks the OpenAI Chat Completions wire format, so the request logic
 * lives in [OpenAIProvider]; this adapter only translates the setting shape.
 * DeepSeek has no Responses API, so the translated setting always carries
 * useResponseApi = false.
 */
class DeepSeekProvider(
    private val openAIProvider: OpenAIProvider,
) : Provider<ProviderSetting.DeepSeek> {
    private fun ProviderSetting.DeepSeek.toOpenAI(): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            id = id,
            enabled = enabled,
            name = name,
            models = models,
            balanceOption = balanceOption,
            customHeaders = customHeaders,
            builtIn = builtIn,
            apiKey = apiKey,
            baseUrl = baseUrl,
            chatCompletionsPath = chatCompletionsPath,
            useResponseApi = false,
        )

    override suspend fun listModels(providerSetting: ProviderSetting.DeepSeek): List<Model> =
        openAIProvider.listModels(providerSetting.toOpenAI())

    override suspend fun getBalance(providerSetting: ProviderSetting.DeepSeek): String =
        openAIProvider.getBalance(providerSetting.toOpenAI())

    override suspend fun generateText(
        providerSetting: ProviderSetting.DeepSeek,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult =
        openAIProvider.generateText(providerSetting.toOpenAI(), messages, params)

    override suspend fun streamText(
        providerSetting: ProviderSetting.DeepSeek,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> =
        openAIProvider.streamText(providerSetting.toOpenAI(), messages, params)

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.DeepSeek,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult =
        openAIProvider.generateEmbedding(providerSetting.toOpenAI(), params)

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> =
        openAIProvider.generateImage(providerSetting, params)

    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: me.rerere.ai.provider.ImageEditParams,
    ): Flow<ImageGenerationItem> =
        openAIProvider.editImage(providerSetting, params)
}
