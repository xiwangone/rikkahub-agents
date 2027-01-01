package me.rerere.rikkahub.data.chatgpt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.common.http.await
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * ChatGPT subscription provider, independent from the Codex provider: it
 * signs in through its own registration (see ChatGPTOAuthManager), keeps
 * credentials in its own encrypted store, lists models from
 * api.openai.com/v1/models and sends streaming Responses requests to
 * api.openai.com/v1/responses with only an Authorization header. The
 * session travels in the body as prompt_cache_key, so no session headers
 * are sent. Function tools ride in an additional_tools input item and
 * web_search stays a top-level tool; image generation is not sent.
 */
class ChatGPTProvider(
    private val client: OkHttpClient,
    private val repository: ChatGPTAccountRepository,
    private val json: Json,
) : Provider<ProviderSetting.ChatGPT> {

    override suspend fun listModels(
        providerSetting: ProviderSetting.ChatGPT,
    ): List<Model> = withContext(Dispatchers.IO) {
        var session = repository.acquireSession()
        var response = fetchModels(session)
        if (response.code == 401) {
            response.body.string()
            session = repository.forceRefresh(session.clientId, failedAccessToken = session.accessToken)
            response = fetchModels(session)
        }
        val body = response.body.string()
        if (!response.isSuccessful) {
            error("Failed to get ChatGPT models: ${response.code} $body")
        }
        val payload = json.parseToJsonElement(body) as? JsonObject
            ?: return@withContext emptyList()
        parseChatGPTModels(payload)
    }

    private suspend fun fetchModels(session: ChatGPTSession) =
        client.newCall(
            Request.Builder()
                .url("${ChatGPTSiwc.API_BASE_URL}/models")
                .header("Authorization", "Bearer ${session.accessToken}")
                .get()
                .build(),
        ).await()

    /**
     * The endpoint only streams, so a non-streaming call collects the
     * stream and assembles the result from its chunks.
     */
    override suspend fun generateText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        var collected = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        val handler = StreamChunkHandler(params.model)
        var finish: StreamChunk.Finish? = null
        streamText(providerSetting, messages, params).collect { chunk ->
            if (chunk is StreamChunk.Finish) finish = chunk
            collected = handler.handle(collected, chunk)
        }
        val message = collected.last()
        return TextGenerationResult(
            id = finish?.responseId ?: "",
            model = finish?.model ?: params.model.modelId,
            message = message,
            finishReason = finish?.finishReason,
            usage = message.usage,
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.ChatGPT,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        var session = repository.acquireSession()
        var emitted = false
        try {
            streamOnce(providerSetting, session, messages, params).collect { chunk ->
                emitted = true
                emit(chunk)
            }
        } catch (error: HttpException) {
            // One refresh-and-retry on 401, but only before any output has
            // reached the collector so a partial reply is never duplicated.
            if (emitted || error.statusCode != 401) throw error
            session = repository.forceRefresh(session.clientId, failedAccessToken = session.accessToken)
            streamOnce(providerSetting, session, messages, params).collect { chunk ->
                emit(chunk)
            }
        }
    }

    private suspend fun streamOnce(
        providerSetting: ProviderSetting.ChatGPT,
        session: ChatGPTSession,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val api = ResponseAPI(
            client = client,
            requestBodyTransform = { body ->
                transformChatGPTRequestBody(body, params.sessionId)
            },
            suppressSessionHeaders = true,
        )
        return api.streamText(
            providerSetting = syntheticSetting(providerSetting, session),
            messages = messages,
            params = params.copy(
                // Sampling limits are not accepted on this endpoint; the
                // body transform drops them as well in case a custom body
                // reintroduces them.
                temperature = null,
                topP = null,
                frequencyPenalty = null,
                presencePenalty = null,
                maxTokens = null,
                // Only the Authorization header is sent: no custom headers,
                // and of the built-in tools only web_search is offered.
                customHeaders = emptyList(),
                model = params.model.copy(
                    tools = params.model.tools
                        .filterIsInstance<BuiltInTools.Search>()
                        .toSet(),
                ),
            ),
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported by the ChatGPT provider")
    }

    // The access token rides as the synthetic setting's api key so
    // ResponseAPI's Authorization header carries exactly it, and nothing
    // else: the synthetic setting has no custom headers of its own.
    private fun syntheticSetting(
        providerSetting: ProviderSetting.ChatGPT,
        session: ChatGPTSession,
    ) = ProviderSetting.OpenAI(
        id = providerSetting.id,
        enabled = providerSetting.enabled,
        name = providerSetting.name,
        models = providerSetting.models,
        baseUrl = ChatGPTSiwc.API_BASE_URL,
        apiKey = session.accessToken,
        useResponseApi = true,
        responsesPath = "/responses",
    )

}
