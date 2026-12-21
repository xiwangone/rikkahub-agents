package me.rerere.ai.provider.providers.claude

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.onFailure
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.core.sum
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.PartGroup
import me.rerere.ai.provider.providers.groupPartsByToolBoundary
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.OMITTED_HISTORY_IMAGE_PLACEHOLDER
import me.rerere.ai.util.ProviderKeyRefs
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.encodeBase64
import me.rerere.ai.util.errorAsHttpException
import me.rerere.ai.util.json
import me.rerere.ai.util.logSafeMessage
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.parseErrorDetail
import me.rerere.ai.util.redactSecrets
import me.rerere.ai.util.retainedHistoryImages
import me.rerere.ai.util.retryAfterMs
import me.rerere.ai.util.sseErrorAsHttpException
import me.rerere.ai.util.shortRequestClient
import me.rerere.ai.util.stringSafe
import me.rerere.common.android.Logging
import me.rerere.common.http.await
import me.rerere.common.http.jsonPrimitiveOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import kotlin.time.Clock
import me.rerere.common.log.AppLogger
import me.rerere.common.log.SamplingGate

private const val TAG = "ClaudeProvider"

/** listModels 失败日志里 error 详情的最大长度：服务端错误体可能很大，只记摘要。 */
private const val MAX_LIST_MODELS_FAILURE_DETAIL_CHARS = 500
private const val ANTHROPIC_VERSION = "2023-06-01"
private const val CLAUDE_PAUSE_TURN = "pause_turn"
private const val MAX_PAUSE_TURN_CONTINUATIONS = 5

internal suspend fun generateClaudeWithPauseTurn(
    messages: List<UIMessage>,
    model: Model,
    maxContinuations: Int = MAX_PAUSE_TURN_CONTINUATIONS,
    request: suspend (List<UIMessage>) -> TextGenerationResult,
): TextGenerationResult {
    require(maxContinuations >= 0) { "maxContinuations must be non-negative" }

    var requestMessages = messages
    var combinedMessage = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
    var combinedUsage: TokenUsage? = null
    var lastRequestUsage: TokenUsage? = null
    var nextServerToolBlockIndex = 0

    repeat(maxContinuations + 1) { continuationCount ->
        val rawResult = request(requestMessages)
        val result = rawResult.copy(
            message = rawResult.message.rebaseClaudeServerToolIndexes(nextServerToolBlockIndex),
        )
        result.message.maxClaudeServerToolIndex()?.let { maxIndex ->
            nextServerToolBlockIndex = maxOf(nextServerToolBlockIndex, maxIndex + 1)
        }
        combinedMessage = listOf(combinedMessage)
            .handleTextGenerationResult(result, model)
            .last()
        combinedUsage = combinedUsage.sum(result.usage)
        // A wrapped result may carry cumulative usage while explicitly lacking the final
        // request snapshot. Never reinterpret that cumulative value as last-request usage.
        lastRequestUsage = result.lastUsage ?: result.usage.takeIf { result.requestCount == 1 }

        if (result.finishReason != CLAUDE_PAUSE_TURN || continuationCount == maxContinuations) {
            return result.copy(
                message = combinedMessage.copy(usage = combinedUsage),
                usage = combinedUsage,
                lastUsage = lastRequestUsage,
                requestCount = continuationCount + 1,
            )
        }

        // pause_turn 要求原样回放当前 assistant 响应，不能额外插入 "Continue" user 消息。
        requestMessages = requestMessages.handleTextGenerationResult(result, model)
    }

    error("unreachable")
}

internal fun streamClaudeWithPauseTurn(
    messages: List<UIMessage>,
    model: Model,
    maxContinuations: Int = MAX_PAUSE_TURN_CONTINUATIONS,
    request: (List<UIMessage>) -> Flow<StreamChunk>,
): Flow<StreamChunk> = flow {
    require(maxContinuations >= 0) { "maxContinuations must be non-negative" }

    var requestMessages = messages
    var completedUsage: TokenUsage? = null
    var nextServerToolBlockIndex = 0

    repeat(maxContinuations + 1) { continuationCount ->
        val handler = StreamChunkHandler(model)
        var responseMessages = requestMessages
        var passUsage: TokenUsage? = null
        var finish: StreamChunk.Finish? = null
        var usageEmitted = false
        val responseIndexOffset = nextServerToolBlockIndex

        request(requestMessages).collect { rawChunk ->
            val chunk = rawChunk.rebaseClaudeServerToolIndexes(responseIndexOffset)
            chunk.maxClaudeServerToolIndex()?.let { maxIndex ->
                nextServerToolBlockIndex = maxOf(nextServerToolBlockIndex, maxIndex + 1)
            }
            responseMessages = handler.handle(responseMessages, chunk)
            when (chunk) {
                is StreamChunk.Usage -> {
                    passUsage = passUsage.merge(chunk.usage)
                    val cumulative = completedUsage.sum(passUsage) ?: passUsage!!
                    emit(StreamChunk.Usage(
                        usage = cumulative,
                        lastUsage = passUsage,
                        requestCount = continuationCount + 1,
                        latestUsageReported = passUsage != null,
                    ))
                    usageEmitted = true
                }

                is StreamChunk.Finish -> {
                    finish = chunk
                }

                else -> emit(chunk)
            }
        }

        val finalPassUsage = passUsage ?: TokenUsage()
        val cumulativeUsage = completedUsage.sum(finalPassUsage) ?: finalPassUsage
        if (!usageEmitted) {
            emit(StreamChunk.Usage(
                usage = cumulativeUsage,
                lastUsage = passUsage,
                requestCount = continuationCount + 1,
                latestUsageReported = passUsage != null,
            ))
        }
        if (finish?.finishReason != CLAUDE_PAUSE_TURN || continuationCount == maxContinuations) {
            finish?.let { emit(it) }
            return@flow
        }

        completedUsage = cumulativeUsage
        requestMessages = responseMessages
    }
}

/**
 * Claude content block index 只在单次响应内有效。pause_turn 会把多次响应合并为一个逻辑
 * assistant turn，因此在合并前将后续响应的 server tool index 偏移到同一序号空间。
 */
private fun UIMessage.rebaseClaudeServerToolIndexes(offset: Int): UIMessage = copy(
    parts = parts.map { part ->
        if (part !is UIMessagePart.ServerTool) return@map part
        part.copy(metadata = part.metadata.rebaseClaudeServerToolIndexes(offset))
    },
)

private fun StreamChunk.rebaseClaudeServerToolIndexes(offset: Int): StreamChunk = when (this) {
    is StreamChunk.ServerToolStart -> copy(metadata = metadata.rebaseClaudeServerToolIndexes(offset))
    is StreamChunk.ServerToolEnd -> copy(metadata = metadata.rebaseClaudeServerToolIndexes(offset))
    else -> this
}

private fun JsonObject?.rebaseClaudeServerToolIndexes(offset: Int): JsonObject? {
    if (this == null) return null
    val metadata = runCatching {
        json.decodeFromJsonElement<ServerToolMetadata>(this)
    }.getOrNull()?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
        ?: return this
    if (metadata.callIndex == null && metadata.resultIndex == null) return this
    return JsonObject(this + metadata.rebaseIndexes(offset).toMetadata())
}

private fun ServerToolMetadata.rebaseIndexes(offset: Int): ServerToolMetadata = copy(
    callIndex = callIndex?.plus(offset),
    resultIndex = resultIndex?.plus(offset),
)

private fun UIMessage.maxClaudeServerToolIndex(): Int? = parts
    .filterIsInstance<UIMessagePart.ServerTool>()
    .mapNotNull { part ->
        part.metadataAs<ServerToolMetadata>()
            ?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            ?.maxIndex()
    }
    .maxOrNull()

private fun StreamChunk.maxClaudeServerToolIndex(): Int? {
    val metadata = when (this) {
        is StreamChunk.ServerToolStart -> metadata
        is StreamChunk.ServerToolEnd -> metadata
        else -> null
    } ?: return null
    return runCatching {
        json.decodeFromJsonElement<ServerToolMetadata>(metadata)
    }.getOrNull()?.takeIf { it.protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }?.maxIndex()
}

private fun ServerToolMetadata.maxIndex(): Int? = listOfNotNull(callIndex, resultIndex).maxOrNull()

// Minimax's /anthropic/v1/models returns `{"data": null}` (and the OpenAI-shape
// /v1/models returns `{"object":"","data":null}`) even with a valid API key,
// despite their public OpenAPI spec documenting the OpenAI-compat list shape.
// The endpoint is effectively unimplemented on their side. Surface their
// documented model lineup in the "Available Models" picker so users can pick
// which one(s) to add — the list is RETURNED FROM listModels, not seeded into
// the user's saved provider state.
//
// Source: https://platform.minimax.io/docs/api-reference/models/openai/list-models
// + the published model table on the Minimax models page.
// Snapshot date: 2026-11-09. Minimax may rename or retire models after this date;
// if a listed model is rejected, check the official models page.
private const val MINIMAX_FALLBACK_LIST_SNAPSHOT_DATE = "2026-11-09"
private val MINIMAX_FALLBACK_MODELS = listOf(
    "MiniMax-M2.7",
    "MiniMax-M2.7-highspeed",
    "MiniMax-M2.5",
    "MiniMax-M2.5-highspeed",
    "MiniMax-M2.1",
    "MiniMax-M2.1-highspeed",
    "MiniMax-M2",
).map { Model(modelId = it, displayName = it) }

class ClaudeProvider(private val client: OkHttpClient, context: Context? = null) : Provider<ProviderSetting.Claude> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    /**
     * listModels 失败记一条 e：只记供应商名、脱敏后的 host（请求 URL 的 host，不含
     * path/query，key 不会进日志）、HTTP 状态码与截断后的错误摘要；完整错误体仍
     * 随 error() 抛给调用方展示，不重复进日志。
     */
    private fun logListModelsFailure(
        providerSetting: ProviderSetting.Claude,
        request: Request,
        code: Int?,
        detail: String,
    ) {
        AppLogger.e(
            TAG,
            "listModels failed: provider=${providerSetting.name} host=${request.url.host} " +
                "code=${code ?: "n/a"} detail=${detail.take(MAX_LIST_MODELS_FAILURE_DETAIL_CHARS)}",
        )
    }

    override suspend fun listModels(providerSetting: ProviderSetting.Claude): List<Model> =
        withContext(Dispatchers.IO) {
            val baseUrl = ProviderKeyRefs.expand(providerSetting.baseUrl)
            val request = Request.Builder()
                .url("${baseUrl}/models")
                .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
                .addHeader("anthropic-version", ANTHROPIC_VERSION)
                .get()
                .build()

            val bodyStr = client.shortRequestClient().newCall(request).execute().use { response ->
                val text = response.body.string()
                if (!response.isSuccessful) {
                    logListModelsFailure(providerSetting, request, response.code, text)
                    error("Failed to get models: ${response.code} $text")
                }
                text
            }

            val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
            // `as? JsonArray` handles both an absent `data` key (Kotlin null)
            // and a JSON `null` value (JsonNull, which is a non-null Kotlin
            // object that throws if you call `.jsonArray` on it). The latter
            // surfaces e.g. when a user mis-types a Claude-shape provider at
            // an OpenAI URL like https://api.minimax.io/v1 — Minimax responds
            // 200 with `{"base_resp": {...}}` and we'd crash here otherwise.
            val data = bodyJson["data"] as? JsonArray
            if (data == null) {
                val baseResp = bodyJson["base_resp"] as? JsonObject
                val statusCode = baseResp?.get("status_code")?.jsonPrimitive?.intOrNull
                if (statusCode != null && statusCode != 0) {
                    val msg = baseResp["status_msg"]?.jsonPrimitive?.contentOrNull
                    logListModelsFailure(providerSetting, request, 200, msg ?: "status_code=$statusCode")
                    error("Failed to get models: ${msg ?: "status_code=$statusCode"}")
                }
                val errMsg = (bodyJson["error"] as? JsonObject)?.get("message")
                    ?.jsonPrimitive?.contentOrNull
                if (errMsg != null) {
                    logListModelsFailure(providerSetting, request, 200, errMsg)
                    error("Failed to get models: $errMsg")
                }
                if (baseUrl.contains("api.minimax.io", ignoreCase = true)) {
                    AppLogger.w(
                        TAG,
                        "listModels: using Minimax fallback model list snapshot " +
                            "$MINIMAX_FALLBACK_LIST_SNAPSHOT_DATE; check the official " +
                            "models page if a listed model is rejected.",
                    )
                    return@withContext MINIMAX_FALLBACK_MODELS
                }
                logListModelsFailure(
                    providerSetting,
                    request,
                    200,
                    "response has no `data` field and no error detail",
                )
                error(
                    "Failed to get models: response has no `data` field and no error detail " +
                        "(HTTP 200 with an empty model list is not a usable answer)",
                )
            }

            data.mapNotNull { modelJson ->
                val modelObj = modelJson.jsonObject
                val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val displayName = modelObj["display_name"]?.jsonPrimitive?.contentOrNull ?: id

                Model(
                    modelId = id,
                    displayName = displayName,
                    // 与 OpenAI 兼容通道一致：用注册表推断能力，未登记保持默认
                    inputModalities = ModelRegistry.MODEL_INPUT_MODALITIES.getData(id),
                    outputModalities = ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(id),
                    abilities = ModelRegistry.MODEL_ABILITIES.getData(id),
                )
            }
        }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> {
        error("Claude provider does not support image generation")
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = withContext(Dispatchers.IO) {
        generateClaudeWithPauseTurn(messages, params.model) { requestMessages ->
            generateTextOnce(providerSetting, requestMessages, params)
        }
    }

    private suspend fun generateTextOnce(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val baseUrl = ProviderKeyRefs.expand(providerSetting.baseUrl)
        val requestBody = buildMessageRequest(providerSetting, messages, params)
        val request = Request.Builder()
            .url("${baseUrl}/messages")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .configureReferHeaders(baseUrl)
            .configureSessionHeaders(baseUrl, params.sessionId)
            .build()

        if (Logging.isDebugLoggingEnabled()) {
            AppLogger.i(TAG, "generateText: ${json.encodeToString(redactSecrets(requestBody))}")
        }

        val response = client.newCall(request).await()
        val bodyStr = response.body.string()
        if (!response.isSuccessful) {
            throw response.errorAsHttpException(bodyStr)
        }
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject

        // 从 JsonObject 中提取必要的信息
        val id = bodyJson["id"]?.jsonPrimitive?.contentOrNull ?: ""
        val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: ""
        val content = bodyJson["content"]?.jsonArray ?: JsonArray(emptyList())
        val stopReason = bodyJson["stop_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        val usage = parseTokenUsage(bodyJson)

        return TextGenerationResult(
            id = id,
            model = model,
            message = parseMessage(content),
            finishReason = stopReason,
            usage = usage
        )
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = streamClaudeWithPauseTurn(messages, params.model) { requestMessages ->
        streamTextOnce(providerSetting, requestMessages, params)
    }

    private fun streamTextOnce(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = callbackFlow {
        val baseUrl = ProviderKeyRefs.expand(providerSetting.baseUrl)
        val requestBody = buildMessageRequest(providerSetting, messages, params, stream = true)
        val request = Request.Builder()
            .url("${baseUrl}/messages")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .post(json.encodeToString(requestBody).toRequestBody("application/json".toMediaType()))
            .addHeader("x-api-key", keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()))
            .addHeader("anthropic-version", ANTHROPIC_VERSION)
            .addHeader("Content-Type", "application/json")
            .configureReferHeaders(baseUrl)
            .configureSessionHeaders(baseUrl, params.sessionId)
            .build()

        if (Logging.isDebugLoggingEnabled()) {
            AppLogger.i(TAG, "streamText: ${json.encodeToString(redactSecrets(requestBody))}")

            requestBody["messages"]?.jsonArray?.forEach {
                AppLogger.i(TAG, "streamText: ${redactSecrets(it)}")
            }
        }

        val decoder = ClaudeStreamDecoder()

        fun sendChunks(chunks: Iterable<StreamChunk>) {
            chunks.forEach { chunk ->
                trySend(chunk).onFailure { e ->
                    AppLogger.w(TAG, "onEvent: chunk dropped (${e?.message})")
                }
            }
        }

        // 采样门：每个事件流一个，首条必记、其后每 100 条记 1 条。
        val eventSampling = SamplingGate(100)

        val listener = object : EventSourceListener() {
            override fun onEvent(
                eventSource: EventSource,
                id: String?,
                type: String?,
                data: String
            ) {
                // SSE event payloads carry model output / tool arguments / thinking
                // verbatim: only log the full text on debug builds; release builds
                // get type + length so no user content reaches logcat.
                // Release 下每事件 1 条摘要行仍太多（一次长回答几百上千条）：采样
                // 只记首条与每 100 条 1 条，debug 全量记。
                if (Logging.isDebugLoggingEnabled()) {
                    AppLogger.d(TAG, "onEvent: type=$type, data=$data")
                } else if (eventSampling.shouldLog()) {
                    AppLogger.d(TAG, "onEvent: type=$type, len=${data.length}")
                }
                try {
                    val result = decoder.accept(SseEvent(id = id, event = type, data = data))
                    sendChunks(result.chunks)
                    if (result.completed) close()
                } catch (e: HttpException) {
                    close(e)
                } catch (e: Throwable) {
                    // A single malformed/unparseable chunk must not escape this callback:
                    // an uncaught exception here propagates through OkHttp's SSE reader and
                    // aborts the whole stream instead of just skipping this one line.
                    AppLogger.w(TAG, "onEvent: skipping malformed chunk (${e.message})", e)
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                var exception = t
                var bodyParseError: Throwable? = null

                val bodyRaw = response?.body?.stringSafe()
                try {
                    if (!bodyRaw.isNullOrBlank()) {
                        val bodyElement = Json.parseToJsonElement(bodyRaw)
                        // 错误体只在 debug 下记全文：release 下它可能含全量错误体。
                        if (Logging.isDebugLoggingEnabled()) {
                            AppLogger.d(TAG, "onFailure: error body $bodyElement")
                        }
                        exception = bodyElement.parseErrorDetail(response?.code, response?.retryAfterMs())
                    }
                } catch (e: Throwable) {
                    // 解析失败时不记 body 原文：只在汇总行里留一句。
                    bodyParseError = e
                } finally {
                    if (response != null && !response.isSuccessful) {
                        exception = response.sseErrorAsHttpException(bodyRaw)
                    }
                    // 一次流失败只留 1 条：HTTP 状态 + 最终异常摘要。汇总行必须在
                    // close() 之前落盘：close 会唤醒收集端，写在它之后汇总行可能
                    // 晚于流终止到达。
                    AppLogger.e(
                        TAG,
                        "onFailure: HTTP ${response?.code ?: "?"}: " +
                            "${exception?.logSafeMessage() ?: "Stream failed"}" +
                            if (bodyParseError != null) " (error body unparseable: ${bodyParseError.logSafeMessage()})" else "",
                        exception ?: bodyParseError,
                    )
                    // No throwable and no error body: still fail the flow instead of
                    // closing it normally, otherwise the failure looks like completion.
                    close(exception ?: Exception("Stream failed"))
                }
            }

            override fun onClosed(eventSource: EventSource) {
                sendChunks(decoder.onClosed())
                close()
            }
        }

        val eventSource = EventSources.createFactory(client)
            .newEventSource(request, listener)

        awaitClose {
            AppLogger.d(TAG, "Closing eventSource")
            eventSource.cancel()
        }
        // trySend 在缓冲满时会静默丢弃 delta，导致回复中间缺字 (#1295)，因此缓冲必须无界
    }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)

    private fun buildMessageRequest(
        providerSetting: ProviderSetting.Claude,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        stream: Boolean = false
    ): JsonObject {
        return buildJsonObject {
            put("model", params.model.modelId)
            put(
                "messages",
                buildMessages(messages, providerSetting.promptCaching, providerSetting.promptCacheTtl)
            )
            put("max_tokens", params.maxTokens ?: 64_000)

            // 顶层 cache_control: 让 Anthropic 自动管理缓存断点
            if (providerSetting.promptCaching) {
                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
            }

            if (params.temperature != null && !params.reasoningLevel.isEnabled) put(
                "temperature",
                params.temperature
            )
            if (params.topP != null) put("top_p", params.topP)

            put("stream", stream)

            // system prompt
            val systemMessage = messages.firstOrNull { it.role == MessageRole.SYSTEM }
            val systemTextParts = systemMessage?.parts?.filterIsInstance<UIMessagePart.Text>().orEmpty()
            if (systemTextParts.isNotEmpty()) {
                put("system", buildJsonArray {
                    systemTextParts.forEachIndexed { index, part ->
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", part.text)
                            if (providerSetting.promptCaching && index == systemTextParts.lastIndex) {
                                put("cache_control", cacheControlEphemeral(providerSetting.promptCacheTtl))
                            }
                        })
                    }
                })
            }

            // 处理 thinking：模式按模型代际选。Adaptive thinking
            // (`type: "adaptive"` + `output_config.effort`) 只在 Claude 4.6 及之后
            // 的模型上可用；更早的推理模型只接受手动模式
            // (`type: "enabled"` + `budget_tokens`)，发 adaptive 会返回 400。
            if (params.model.abilities.contains(ModelAbility.REASONING)) {
                when (params.reasoningLevel) {
                    ReasoningLevel.OFF -> {
                        put("thinking", buildJsonObject { put("type", "disabled") })
                    }

                    else -> if (claudeSupportsAdaptiveThinking(params.model.modelId)) {
                        put("thinking", buildJsonObject {
                            put("type", "adaptive")
                            put("display", "summarized")
                        })
                        if (params.reasoningLevel != ReasoningLevel.AUTO) {
                            put("output_config", buildJsonObject {
                                put("effort", params.reasoningLevel.effort)
                            })
                        }
                    } else {
                        val maxTokens = params.maxTokens ?: 64_000
                        // 手动模式没有 AUTO 档：用 HIGH 的预算；budget_tokens 至少
                        // 1024 且必须小于 max_tokens。
                        // max_tokens ≤ 1024 时不存在合法预算：不发 thinking（手动模式模型默认不思考），
                        // 而不是擅自抬高用户设的输出上限。
                        if (maxTokens > 1_024) {
                            val budget = when (params.reasoningLevel) {
                                ReasoningLevel.AUTO -> ReasoningLevel.HIGH.budgetTokens
                                else -> params.reasoningLevel.budgetTokens
                            }.coerceIn(1_024, maxOf(1_024, maxTokens - 1_024))
                            put("thinking", buildJsonObject {
                                put("type", "enabled")
                                put("budget_tokens", budget)
                            })
                        }
                    }
                }
            }

            // 处理工具
            val useFunctionTools =
                params.model.abilities.contains(ModelAbility.TOOL) && params.tools.isNotEmpty()
            val toolDefinitions = buildList {
                if (useFunctionTools) {
                    params.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", json.encodeToJsonElement(tool.parameters()))
                        })
                    }
                }
                params.model.tools.forEach { builtInTool ->
                    when (builtInTool) {
                        BuiltInTools.Search -> add(buildJsonObject {
                            put("type", "web_search_20250305")
                            put("name", "web_search")
                        })
                        BuiltInTools.UrlContext,
                        BuiltInTools.ImageGeneration,
                            -> Unit
                    }
                }
            }
            if (toolDefinitions.isNotEmpty()) {
                putJsonArray("tools") {
                    toolDefinitions.forEachIndexed { index, definition ->
                        if (providerSetting.promptCaching && index == toolDefinitions.lastIndex) {
                            add(JsonObject(
                                definition + mapOf(
                                    "cache_control" to cacheControlEphemeral(providerSetting.promptCacheTtl)
                                )
                            ))
                        } else {
                            add(definition)
                        }
                    }
                }
            }
        }.mergeCustomBody(params.customBody)
    }

    private fun cacheControlEphemeral(promptCacheTtl: ClaudePromptCacheTtl) = buildJsonObject {
        put("type", "ephemeral")
        promptCacheTtl.apiValue?.let { put("ttl", it) }
    }

    private fun buildMessages(
        messages: List<UIMessage>,
        promptCaching: Boolean,
        promptCacheTtl: ClaudePromptCacheTtl
    ) = buildJsonArray {
        val filteredMessages = messages.filter { it.isValidToUpload() && it.role != MessageRole.SYSTEM }
        val retainedImages = retainedHistoryImages(filteredMessages)
        filteredMessages.forEach { message ->
            if (message.role == MessageRole.ASSISTANT) {
                addAssistantMessage(message, retainedImages)
            } else {
                addUserMessage(message, retainedImages)
            }
        }
    }.let { messagesArray ->
        if (!promptCaching) return@let messagesArray
        insertMessagesCacheControl(messagesArray, promptCacheTtl)
    }

    /**
     * 在倒数第二条非 tool_result 的 user message 的最后一个 content block 上插入 cache_control
     */
    private fun insertMessagesCacheControl(
        messages: JsonArray,
        promptCacheTtl: ClaudePromptCacheTtl
    ): JsonArray {
        // 找出所有非 tool_result 的 user message 的索引
        val realUserIndices = messages.mapIndexedNotNull { index, msg ->
            val obj = msg.jsonObject
            if (obj["role"]?.jsonPrimitive?.contentOrNull == "user") {
                val content = obj["content"]?.jsonArray
                val isToolResult = content?.any {
                    it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "tool_result"
                } == true
                if (!isToolResult) index else null
            } else null
        }

        // 取倒数第二条
        val targetIndex = if (realUserIndices.size >= 2) {
            realUserIndices[realUserIndices.size - 2]
        } else return messages

        // 在目标 message 的最后一个 content block 上添加 cache_control
        return JsonArray(messages.mapIndexed { index, msg ->
            if (index == targetIndex) {
                val obj = msg.jsonObject
                val content = obj["content"]?.jsonArray ?: return@mapIndexed msg
                val newContent = JsonArray(content.mapIndexed { contentIndex, block ->
                    if (contentIndex == content.lastIndex) {
                        JsonObject(
                            block.jsonObject + mapOf("cache_control" to cacheControlEphemeral(promptCacheTtl))
                        )
                    } else block
                })
                JsonObject(obj + mapOf("content" to newContent))
            } else msg
        })
    }

    private fun JsonArrayBuilder.addAssistantMessage(
        message: UIMessage,
        retainedImages: Set<UIMessagePart.Image>,
    ) {
        val groups = groupPartsByToolBoundary(message.parts)
        val contentBuffer = mutableListOf<JsonObject>()

        for (group in groups) {
            when (group) {
                is PartGroup.Content -> {
                    group.parts.toContentBlocks(retainedImages).forEach { contentBuffer.add(it) }
                }

                is PartGroup.Tools -> {
                    // 添加 tool_use 到内容缓冲
                    group.tools.forEach { contentBuffer.add(it.toToolUseBlock()) }

                    // 输出 assistant 消息
                    add(buildJsonObject {
                        put("role", "assistant")
                        putJsonArray("content") { contentBuffer.forEach { add(it) } }
                    })
                    contentBuffer.clear()

                    // 紧跟 tool_result
                    add(buildJsonObject {
                        put("role", "user")
                        putJsonArray("content") {
                            group.tools.forEach { add(it.toToolResultBlock(retainedImages)) }
                        }
                    })
                }
            }
        }

        // 输出剩余内容
        if (contentBuffer.isNotEmpty()) {
            add(buildJsonObject {
                put("role", "assistant")
                putJsonArray("content") { contentBuffer.forEach { add(it) } }
            })
        }
    }

    private fun JsonArrayBuilder.addUserMessage(
        message: UIMessage,
        retainedImages: Set<UIMessagePart.Image>,
    ) {
        add(buildJsonObject {
            put("role", message.role.name.lowercase())
            putJsonArray("content") {
                message.parts.flatMap { it.toContentBlocks(retainedImages) }.forEach { add(it) }
            }
        })
    }

    private fun UIMessagePart.toContentBlocks(
        retainedImages: Set<UIMessagePart.Image>,
    ): List<JsonObject> = when (this) {
        is UIMessagePart.ServerTool -> serverToolContentBlocks()
        else -> listOfNotNull(toContentBlock(retainedImages))
    }

    /**
     * 解析后 server tool 的 call/result 会合并到同一个 part。回放连续 server tool 时
     * 按原始 content block index 还原顺序；旧消息没有 index 时回退为先 calls、后 results。
     */
    private fun List<UIMessagePart>.toContentBlocks(
        retainedImages: Set<UIMessagePart.Image>,
    ): List<JsonObject> = buildList {
        val serverTools = mutableListOf<UIMessagePart.ServerTool>()

        fun flushServerTools() {
            val calls = mutableListOf<Pair<JsonObject, Int?>>()
            val results = mutableListOf<Pair<JsonObject, Int?>>()
            serverTools.forEach { tool ->
                val blocks = tool.serverToolContentBlocks()
                val metadata = tool.metadataAs<ServerToolMetadata>()
                blocks.firstOrNull()?.let { calls.add(it to metadata?.callIndex) }
                blocks.getOrNull(1)?.let { results.add(it to metadata?.resultIndex) }
            }
            val blocks = calls + results
            val orderedBlocks = if (blocks.all { it.second != null }) {
                blocks.sortedBy { it.second }
            } else {
                blocks
            }
            orderedBlocks.forEach { add(it.first) }
            serverTools.clear()
        }

        for (part in this@toContentBlocks) {
            if (part is UIMessagePart.ServerTool) {
                serverTools.add(part)
            } else {
                flushServerTools()
                addAll(part.toContentBlocks(retainedImages))
            }
        }
        flushServerTools()
    }

    private fun UIMessagePart.ServerTool.serverToolContentBlocks(): List<JsonObject> {
        val metadata = metadataAs<ServerToolMetadata>()
        val protocol = metadata?.protocol
        if (protocol != null && protocol != ServerToolProtocol.ANTHROPIC_MESSAGES) return emptyList()

        return buildList {
            val rawCall = metadata?.call.takeIf { protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            add(rawCall?.let {
                if (input == null) it else JsonObject(it + mapOf("input" to input))
            } ?: buildJsonObject {
                    put("type", "server_tool_use")
                    put("id", toolCallId)
                    put("name", toolName)
                    input?.let { put("input", it) }
                })
            val rawResult = metadata?.result.takeIf { protocol == ServerToolProtocol.ANTHROPIC_MESSAGES }
            if (isFinished && (output != null || rawResult != null)) {
                add(rawResult ?: buildJsonObject {
                    put("type", "${toolName}_tool_result")
                    put("tool_use_id", toolCallId)
                    output?.let { put("content", it) }
                })
            }
        }
    }

    private fun UIMessagePart.toContentBlock(
        retainedImages: Set<UIMessagePart.Image>,
    ): JsonObject? = when (this) {
        is UIMessagePart.Text -> buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        is UIMessagePart.Image -> buildJsonObject {
            if (this@toContentBlock !in retainedImages) {
                put("type", "text")
                put("text", OMITTED_HISTORY_IMAGE_PLACEHOLDER)
            } else {
                encodeBase64(withPrefix = false).onSuccess { encoded ->
                    put("type", "image")
                    put("source", buildJsonObject {
                        put("type", "base64")
                        put("media_type", encoded.mimeType)
                        put("data", encoded.base64)
                    })
                }.onFailure {
                    AppLogger.w(TAG, "encode image failed: $url", it)
                    put("type", "text")
                    put("text", "Error: Failed to encode image to base64")
                }
            }
        }

        is UIMessagePart.Reasoning -> {
            val metadata = metadataAs<ClaudeReasoningMetadata>()
            val redactedData = metadata?.redactedData
            if (redactedData != null) {
                // Redacted thinking 按原样回放：加密的 `data` 以独立的块类型
                // 发回，绝不能当成思考文本。
                buildJsonObject {
                    put("type", "redacted_thinking")
                    put("data", redactedData)
                }
            } else {
                val signature = metadata?.signature
                if (signature == null) {
                    // 没有签名的思考块无法回放：API 会拒绝未签名的思考块，
                    // 直接丢掉该块，而不是发出注定失败的请求。
                    null
                } else {
                    buildJsonObject {
                        put("type", "thinking")
                        put("thinking", reasoning)
                        put("signature", signature)
                    }
                }
            }
        }

        else -> null
    }

    private fun UIMessagePart.Tool.toToolUseBlock() = buildJsonObject {
        put("type", "tool_use")
        put("id", toolCallId)
        put("name", toolName)
        put("input", inputAsJson())
    }

    private fun UIMessagePart.Tool.toToolResultBlock(
        retainedImages: Set<UIMessagePart.Image>,
    ) = buildJsonObject {
        put("type", "tool_result")
        put("tool_use_id", toolCallId)
        putJsonArray("content") {
            output.mapNotNull { it.toContentBlock(retainedImages) }.forEach { add(it) }
        }
    }

    internal fun parseMessage(content: JsonArray): UIMessage {
        val parts = mutableListOf<UIMessagePart>()
        val serverToolIndexes = mutableMapOf<String, Int>()

        content.forEachIndexed { blockIndex, contentBlock ->
            val block = contentBlock.jsonObject
            val type = block["type"]?.jsonPrimitive?.contentOrNull

            when (type) {
                "text", "text_delta" -> {
                    val text = block["text"]?.jsonPrimitive?.contentOrNull ?: ""
                    if (text.isNotEmpty()) {
                        parts.add(UIMessagePart.Text(text))
                    }
                }

                "thinking", "thinking_delta", "signature_delta" -> {
                    val thinking = block["thinking"]?.jsonPrimitive?.contentOrNull ?: ""
                    val signature = block["signature"]?.jsonPrimitive?.contentOrNull
                    if (thinking.isNotEmpty() || signature != null) {
                        val reasoning = UIMessagePart.Reasoning(
                            reasoning = thinking,
                            createdAt = Clock.System.now(),
                            finishedAt = null
                        )
                        if (signature != null) {
                            reasoning.metadata = ClaudeReasoningMetadata(signature = signature).toMetadata()
                        }
                        parts.add(reasoning)
                    }
                }

                "redacted_thinking" -> {
                    val data = block["data"]?.jsonPrimitiveOrNull?.contentOrNull
                    // Encrypted thinking blob: only log it on debug builds;
                    // release builds get the length.
                    if (Logging.isDebugLoggingEnabled()) {
                        AppLogger.d(TAG, "redacted_thinking: $data")
                    } else {
                        AppLogger.d(TAG, "redacted_thinking: ${data?.length ?: 0} chars")
                    }
                    // The encrypted blob must survive the round-trip: keep it as a
                    // reasoning part whose metadata carries the data, so the next
                    // request replays it as a redacted_thinking block.
                    if (data != null) {
                        parts.add(
                            UIMessagePart.Reasoning(
                                reasoning = "",
                                createdAt = Clock.System.now(),
                                finishedAt = null,
                                metadata = ClaudeReasoningMetadata(redactedData = data).toMetadata(),
                            )
                        )
                    }
                }

                "tool_use" -> {
                    val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val name = block["name"]?.jsonPrimitive?.contentOrNull ?: ""
                    val input = block["input"]?.jsonObject ?: JsonObject(emptyMap())
                    parts.add(
                        UIMessagePart.Tool(
                            toolCallId = id,
                            toolName = name,
                            input = if (input.isEmpty()) "" else json.encodeToString(input),
                            output = emptyList()
                        )
                    )
                }

                else -> parseServerToolBlock(block, type, blockIndex, parts, serverToolIndexes)
            }
        }

        return UIMessage(
            role = MessageRole.ASSISTANT,
            parts = parts
        )
    }

    private fun parseServerToolBlock(
        block: JsonObject,
        type: String?,
        blockIndex: Int,
        parts: MutableList<UIMessagePart>,
        serverToolIndexes: MutableMap<String, Int>,
    ) {
        if (type.isClaudeServerToolUseType()) {
            val id = block["id"]?.jsonPrimitive?.contentOrNull ?: ""
            serverToolIndexes[id] = parts.size
            parts.add(
                UIMessagePart.ServerTool(
                    toolCallId = id,
                    toolName = block["name"]?.jsonPrimitive?.contentOrNull ?: "",
                    input = block["input"],
                    status = ServerToolStatus.IN_PROGRESS,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                        call = block,
                        callIndex = blockIndex,
                    ).toMetadata(),
                )
            )
        } else if (type == "input_json_delta") {
            val input = block["partial_json"]?.jsonPrimitive?.contentOrNull
            parts.add(
                UIMessagePart.Tool(
                    toolCallId = "",
                    toolName = "",
                    input = input ?: "",
                    output = emptyList()
                )
            )
        } else if (type.isClaudeServerToolResultType()) {
            val id = block["tool_use_id"]?.jsonPrimitive?.contentOrNull ?: ""
            val output = block["content"]
            val status = if (output.isClaudeServerToolError()) {
                ServerToolStatus.FAILED
            } else {
                ServerToolStatus.COMPLETED
            }
            val index = serverToolIndexes[id]
            if (index == null || parts.getOrNull(index) !is UIMessagePart.ServerTool) {
                parts.add(UIMessagePart.ServerTool(
                    toolCallId = id,
                    toolName = type?.removeSuffix("_tool_result") ?: "",
                    output = output,
                    status = status,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                        result = block,
                        resultIndex = blockIndex,
                    ).toMetadata(),
                ))
            } else {
                val tool = parts[index] as UIMessagePart.ServerTool
                parts[index] = tool.copy(
                    output = output,
                    status = status,
                    metadata = ServerToolMetadata(
                        protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                        call = tool.metadataAs<ServerToolMetadata>()?.call,
                        callIndex = tool.metadataAs<ServerToolMetadata>()?.callIndex,
                        result = block,
                        resultIndex = blockIndex,
                    ).toMetadata(),
                )
            }
        }
    }

    private fun parseTokenUsage(bodyJson: JsonObject?): TokenUsage? {
        if (bodyJson == null) return null

        // 回退到标准 usage 字段
        val usageJson = bodyJson["usage"]?.jsonObject
            ?: bodyJson["message"]?.jsonObject?.get("usage")?.jsonObject
            ?: return null
        val inputTokens = usageJson["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val cachedInputTokens = usageJson["cache_read_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val cachedCreationTokens = usageJson["cache_creation_input_tokens"]?.jsonPrimitiveOrNull?.intOrNull ?: 0
        val completionTokens = usageJson["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val promptTokens = inputTokens + cachedInputTokens + cachedCreationTokens
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = promptTokens + completionTokens,
            cachedTokens = cachedInputTokens,
        )
    }
}

internal fun String?.isClaudeServerToolResultType(): Boolean =
    this != null && this != "tool_result" && endsWith("_tool_result")

internal fun String?.isClaudeServerToolUseType(): Boolean =
    this == "server_tool_use" || (this != null && this != "tool_use" && endsWith("_tool_use"))

internal fun JsonElement?.isClaudeServerToolError(): Boolean {
    val content = this as? JsonObject ?: return false
    return content["type"]?.jsonPrimitive?.contentOrNull?.endsWith("_error") == true
}

/**
 * 该模型是否支持 adaptive thinking（Claude 4.6 及之后）。
 *
 * 更早的推理模型（4.5 及之前、3.7）只支持手动模式，`type: "adaptive"` 会
 * 返回 400。模型 id 可能带提供商前缀（`anthropic/claude-sonnet-4-5`）或
 * 日期后缀（`claude-haiku-4-5-20251001`），先归一化再比对代际；无法识别
 * 的 id 按手动模式处理。主副版本号之间两种写法都存在（`claude-opus-4-6`
 * 与 `anthropic/claude-sonnet-4.5`），分隔符按 `-` 或 `.` 都接受。
 */
internal fun claudeSupportsAdaptiveThinking(modelId: String): Boolean {
    val id = modelId.substringAfter("/").lowercase()
    if ("mythos" in id) return true
    val match = CLAUDE_ADAPTIVE_MODEL_ID.find(id) ?: return false
    val major = match.groupValues[1].toIntOrNull() ?: return false
    val minor = match.groupValues[2].toIntOrNull() ?: 0
    return major > 4 || (major == 4 && minor >= 6)
}

// 主/次版本号都只认 1～2 位数字：`claude-sonnet-4-20250514` 里的日期不是次版本号（按 0 处理），
// 旧式 `claude-3-7-sonnet-20250219` 里型号名后的日期也不是主版本号（不匹配，按手动模式）。
private val CLAUDE_ADAPTIVE_MODEL_ID =
    Regex("""claude-(?:opus|sonnet|haiku|fable)-(\d{1,2})(?!\d)(?:[.-](\d{1,2})(?!\d))?""")
