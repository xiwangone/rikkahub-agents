package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.OpenRouterReasoningMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.ai.util.parseErrorDetail
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonPrimitiveOrNull
import me.rerere.common.log.AppLogger
import kotlin.time.Clock

// 类名 28 字符，超过 23 字符会被 logcat 截断，缩短为 ChatCmplStreamDecoder。
private const val TAG = "ChatCmplStreamDecoder"

internal class ChatCompletionsStreamDecoder : StreamChunkDecoder {
    private val streamState = ChatCompletionsStreamState()
    private val toolIdsByIndex = mutableMapOf<Int, String>()
    private val reasoningDetailsByIndex = linkedMapOf<Int, JsonObject>()
    private var responseId: String? = null
    private var responseModel: String? = null
    private var finishReason: String? = null
    private var finished = false
    // Set by the [DONE] sentinel or a non-null finish_reason. A clean EOF with
    // neither is a truncated stream, not a normal completion.
    private var terminalSeen = false
    // 已下发的正文/推理累积量：部分兼容网关在尾帧用 message 全量快照收尾，
    // 或 delta 本身是累积快照，直接追加会让整段回复重复两遍。
    private val emittedContent = StringBuilder()
    private val emittedReasoning = StringBuilder()

    /** XML tool_call 文本兜底：跨 SSE delta 的未闭合残串缓冲 */
    private val pendingXml = StringBuilder()
    /** 兜底路径是否解析出过 tool call（决定 finish_reason 归一） */
    private var xmlToolCallSeen = false

    @Suppress("CyclomaticComplexMethod") // 流式解码各字段平铺直叙；拆分成多段反而不好与既有实现对照
    override fun accept(event: SseEvent): DecodeResult {
        if (finished) return DecodeResult(completed = true)
        if (event.data == "[DONE]") {
            terminalSeen = true
            return DecodeResult(finish(), completed = true)
        }

        val chunks = buildList {
            parsePayloads(event.data).forEach { payload ->
                payload["error"]?.let { throw it.parseErrorDetail() }
                responseId = payload["id"]?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content ?: responseId
                responseModel = payload["model"]?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content ?: responseModel

                payload["choices"]?.jsonArrayOrNull?.firstOrNull()?.jsonObjectOrNull?.let { choice ->
                    (choice["delta"]?.jsonObjectOrNull ?: choice["message"]?.jsonObjectOrNull)?.let { rawMessage ->
                        val message = dedupeSnapshotFields(
                            rawMessage,
                            isSnapshot = choice["delta"]?.jsonObjectOrNull == null,
                        )
                        val messageWithoutTools = JsonObject(message.filterKeys { it != "tool_calls" })
                        val xmlParts = extractXmlToolCallParts(messageWithoutTools)
                        if (xmlParts != null) {
                            // 兜底只接管 content：同 chunk 的 reasoning / images / annotations
                            // 仍须下发，否则思考增量会被整块吞掉
                            addAll(streamState.append(
                                parseMessage(messageWithoutTools, includeContent = false),
                                responseId,
                            ))
                            // Text/Tool 交替时的流开关由逐段喂给 streamState 负责
                            xmlParts.forEach { part ->
                                addAll(streamState.append(
                                    UIMessage(
                                        role = MessageRole.ASSISTANT,
                                        parts = listOf(part),
                                    ),
                                    responseId,
                                ))
                            }
                        } else {
                            addAll(streamState.append(parseMessage(messageWithoutTools), responseId))
                        }

                        message["tool_calls"]?.jsonArrayOrNull?.forEachIndexed { fallbackIndex, element ->
                            val toolCall = element.jsonObjectOrNull ?: return@forEachIndexed
                            val index = toolCall["index"]?.jsonPrimitiveOrNull?.intOrNull ?: fallbackIndex
                            val toolId = toolCall["id"]?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content
                                ?.also { toolIdsByIndex[index] = it }
                                ?: toolIdsByIndex.getOrPut(index) {
                                    "${responseId ?: "response"}:tool-$index"
                                }
                            val function = toolCall["function"]?.jsonObjectOrNull
                            addAll(streamState.append(
                                UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(UIMessagePart.Tool(
                                        toolCallId = toolId,
                                        toolName = function?.get("name")?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content ?: "",
                                        input = function?.get("arguments")?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content ?: "",
                                        output = emptyList(),
                                        metadata = googleThoughtMetadata(toolCall),
                                    )),
                                ),
                                responseId,
                            ))
                        }
                    }
                    choice["finish_reason"]?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content?.let {
                        finishReason = it
                        terminalSeen = true
                    }
                }
                parseUsage(payload["usage"] as? JsonObject)?.let { add(StreamChunk.Usage(it)) }
            }
        }
        return DecodeResult(chunks)
    }

    /**
     * 拆出本条 SSE 事件里的 payload。
     *
     * 先按**整段**解析：部分中转会把一个 JSON 拆成多行（首包含 role / 心跳时常见），
     * 逐行解析会全部失败并被静默跳过 —— 丢掉的是那个 delta 的全部内容，表现成「每段思考开头少几个字」。
     * 整段不是单个对象时再退回逐行（一条事件塞多个 JSON 的正常情形）。
     * 解析失败的行不再静默丢弃：记 W 日志（长度 + 前缀），否则内容丢失无痕、无法归因。
     */
    private fun parsePayloads(rawData: String): List<JsonObject> {
        val data = rawData.trim()
        if (data.isEmpty()) return emptyList()
        runCatching { json.parseToJsonElement(data).jsonObjectOrNull }.getOrNull()?.let { return listOf(it) }
        return data.split("\n").filter(String::isNotBlank).mapNotNull { line ->
            val payload = runCatching { json.parseToJsonElement(line).jsonObjectOrNull }.getOrNull()
            if (payload == null) {
                AppLogger.w(TAG, "unparseable sse data line: len=${line.length} head=${line.take(40)}")
            }
            payload
        }
    }

    override fun onClosed(): List<StreamChunk> = finish()

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        return buildList {
            if (pendingXml.isNotEmpty()) {
                // 流结束仍有未闭合 XML tool_call：按用户可见文本刷出，绝不静默吞掉
                val tail = pendingXml.toString()
                pendingXml.clear()
                addAll(streamState.append(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text(tail)),
                    ),
                    responseId,
                ))
            }
            // 兜底解析出过 tool call 时把 finish_reason 归一为 tool_calls，
            // 与结构化 tool_calls 路径的上层表现保持一致
            val effectiveReason = when {
                xmlToolCallSeen -> "tool_calls"
                finishReason != null -> finishReason
                // Explicit [DONE] with no finish_reason is still a normal end.
                terminalSeen -> "stop"
                else -> null
            }
            addAll(streamState.finish(effectiveReason, responseId, responseModel, truncated = !terminalSeen))
        }
    }

    /**
     * XML tool_call 文本兜底入口：部分 OpenAI 兼容端点的模型把工具调用以 XML 文本
     * 形式混在 content 里返回（不遵守结构化 tool_calls 协议）。仅当 content 含开标签
     * （或其前缀，防跨 delta 切断）或已有未闭合残串时才介入；正常模型的正文不含该
     * 字样，走原解析路径零损耗。
     *
     * 返回 null = 本段无需 XML 拆分；返回 list = 拆分结果（为空表示整段都在
     * pendingXml 里等闭合，流结束时由 [finish] 刷成文本）。
     */
    private fun extractXmlToolCallParts(message: JsonObject): List<UIMessagePart>? {
        val content = message["content"]?.jsonPrimitiveOrNull?.contentOrNull ?: return null
        // 真正的标签必须以 '<' 开头（与 split() 的 `<\s*tag(?=[\s>])` 一致）。
        // 普通文本尾巴被 split 的 remainder 扣住（StreamTraceReplayTest：
        // DeepSeek 回放的 "Compose Multiplatform." 被截成 "Compose Multip"）。
        val mightContainOpenTag = content.contains('<') && (
            content.contains("DSML") ||
                XmlToolCallParser.OPEN_TAGS.any { openTag ->
                    Regex("<\\s*" + Regex.escape(openTag)).containsMatchIn(content) ||
                        content.substringAfterLast('<')
                            .replace(Regex("^\\s+"), "")
                            .let { tail ->
                                tail.isNotEmpty() &&
                                    (openTag.startsWith(tail) || tail.startsWith("\uFF5C") || tail.startsWith("|"))
                            }
                }
            )
        if (!mightContainOpenTag && pendingXml.isEmpty()) return null
        pendingXml.append(content)
        val result = XmlToolCallParser.split(pendingXml.toString())
        pendingXml.clear().append(result.remainder)
        if (result.parts.any { it is UIMessagePart.Tool }) xmlToolCallSeen = true
        return result.parts
    }

    /** 把 tool_call 上的 Google 思考签名转成 part metadata；无签名时返回 null。 */
    private fun googleThoughtMetadata(toolCall: JsonObject): JsonObject? =
        extractGoogleThoughtSignature(toolCall)?.let {
            GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
        }

    /**
     * 把快照式字段折算成增量：message 字段按定义是全量快照，与已下发累积
     * 相同则整段丢弃、以累积为前缀则只留后缀；delta 字段只在严格长于累积
     * 且以累积为前缀（累积快照式网关）时折算，等长重复视为模型真重复保留。
     */
    private fun dedupeSnapshotFields(message: JsonObject, isSnapshot: Boolean): JsonObject {
        var result = message
        result = dedupeField(result, "content", emittedContent, isSnapshot)
        val reasoningKey = when {
            result["reasoning_content"]?.jsonPrimitiveOrNull?.isString == true -> "reasoning_content"
            result["reasoning"]?.jsonPrimitiveOrNull?.isString == true -> "reasoning"
            else -> null
        }
        if (reasoningKey != null) {
            result = dedupeField(result, reasoningKey, emittedReasoning, isSnapshot)
        }
        return result
    }

    private fun dedupeField(
        message: JsonObject,
        key: String,
        emitted: StringBuilder,
        isSnapshot: Boolean,
    ): JsonObject {
        val raw = message[key]?.jsonPrimitiveOrNull?.takeIf { it.isString }?.content ?: return message
        if (raw.isEmpty()) return message
        val accumulated = emitted.toString()
        val effective = when {
            accumulated.isEmpty() -> raw
            isSnapshot && raw == accumulated -> ""
            raw.length > accumulated.length && raw.startsWith(accumulated) ->
                raw.substring(accumulated.length)
            else -> raw
        }
        emitted.append(effective)
        if (effective == raw) return message
        return JsonObject(message + (key to JsonPrimitive(effective)))
    }

    private fun parseMessage(payload: JsonObject, includeContent: Boolean = true): UIMessage {
        val role = MessageRole.fromValueOrNull(payload["role"]?.jsonPrimitiveOrNull?.contentOrNull)
            ?: MessageRole.ASSISTANT
        val parsedContent = parseChatCompletionsContent(payload["content"])
        val content = parsedContent.text
        val reasoning = resolveReasoning(payload)
        val reasoningMetadata = accumulateReasoningDetails(payload["reasoning_details"]?.jsonArrayOrNull)
        val images = payload["images"] as? JsonArray ?: JsonArray(emptyList())

        return UIMessage(
            role = role,
            parts = buildList {
                if (!reasoning.isNullOrEmpty() || reasoningMetadata != null) {
                    add(UIMessagePart.Reasoning(
                        reasoning = reasoning.orEmpty(),
                        createdAt = Clock.System.now(),
                        finishedAt = null,
                        metadata = reasoningMetadata,
                    ))
                }
                if (includeContent && content.isNotEmpty()) add(UIMessagePart.Text(content))
                images.forEach { image ->
                    val imageObject = image.jsonObjectOrNull ?: return@forEach
                    if (imageObject["type"]?.jsonPrimitive?.contentOrNull != "image_url") return@forEach
                    val url = imageObject["image_url"]?.jsonObjectOrNull
                        ?.get("url")?.jsonPrimitive?.contentOrNull ?: return@forEach
                    // Mime-agnostic parse (png/jpeg/webp/...); see parseImageDataUri for why the
                    // old png-hardcoded substring was wrong for other mimes and non-data URLs.
                    val parsed = parseImageDataUri(url) ?: return@forEach
                    add(UIMessagePart.Image(parsed.base64))
                }
            },
            annotations = parseAnnotations(payload["annotations"]?.jsonArrayOrNull ?: JsonArray(emptyList())),
        )
    }

    /**
     * 取本 chunk 的思考文本。
     *
     * `reasoning_content` 优先，但**空串按缺失处理**：部分中转在同一 chunk 里把 `reasoning_content`
     * 置空、真内容放 `reasoning`，直接 `?:` 串联会让空串胜出 → 该段思考整块丢失（表现为「思考开头少字」）。
     * 两者都非空且不一致时记一条诊断（只记长度，不记内容），用于确认中转字段混用的形态。
     */
    private fun resolveReasoning(payload: JsonObject): String? {
        val reasoningContent = payload["reasoning_content"]?.jsonPrimitiveOrNull?.contentOrNull
        val reasoningAlias = payload["reasoning"]?.jsonPrimitiveOrNull?.contentOrNull
        if (!reasoningContent.isNullOrEmpty() && !reasoningAlias.isNullOrEmpty() && reasoningContent != reasoningAlias) {
            AppLogger.w(
                TAG,
                "reasoning fields diverge in one chunk: reasoning_content=${reasoningContent.length} chars, " +
                    "reasoning=${reasoningAlias.length} chars",
            )
        }
        return reasoningContent?.takeIf { it.isNotEmpty() }
            ?: reasoningAlias?.takeIf { it.isNotEmpty() }
            ?: parseChatCompletionsContent(payload["content"]).reasoning
    }

    private fun accumulateReasoningDetails(details: JsonArray?): JsonObject? {
        if (details == null) return null
        details.forEachIndexed { fallbackIndex, element ->
            val incoming = element.jsonObjectOrNull ?: return@forEachIndexed
            val index = incoming["index"]?.jsonPrimitive?.intOrNull ?: fallbackIndex
            reasoningDetailsByIndex[index] = mergeReasoningDetail(reasoningDetailsByIndex[index], incoming)
        }
        return OpenRouterReasoningMetadata(
            reasoningDetails = JsonArray(reasoningDetailsByIndex.toSortedMap().values.toList()),
        ).toMetadata()
    }

    private fun mergeReasoningDetail(existing: JsonObject?, incoming: JsonObject): JsonObject = buildJsonObject {
        existing?.forEach { (key, value) -> put(key, value) }
        incoming.forEach { (key, value) ->
            val delta = value.jsonPrimitiveOrNull?.contentOrNull
            if (existing != null && key in REASONING_DETAIL_DELTA_FIELDS && delta != null) {
                val previous = existing[key]?.jsonPrimitiveOrNull?.contentOrNull.orEmpty()
                put(key, JsonPrimitive(previous + delta))
            } else {
                put(key, value)
            }
        }
    }

    private fun parseAnnotations(array: JsonArray): List<UIMessageAnnotation> = array.mapNotNull { element ->
        val annotation = element.jsonObjectOrNull ?: return@mapNotNull null
        val type = annotation["type"]?.jsonPrimitive?.contentOrNull
        when (type) {
            "url_citation" -> UIMessageAnnotation.UrlCitation(
                title = annotation["url_citation"]?.jsonObjectOrNull
                    ?.get("title")?.jsonPrimitive?.contentOrNull ?: "",
                url = annotation["url_citation"]?.jsonObjectOrNull
                    ?.get("url")?.jsonPrimitive?.contentOrNull ?: "",
            )
            // Unknown annotation types (e.g. a relay forwarding a newer provider
            // type) must not fail the whole chunk: skip the annotation and keep
            // the text / reasoning / tool deltas in the same message.
            else -> {
                AppLogger.w(TAG, "skipping unknown annotation type: $type")
                null
            }
        }
    }

    private fun parseUsage(usage: JsonObject?): TokenUsage? {
        if (usage == null) return null
        return TokenUsage(
            promptTokens = usage["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = usage["completion_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            totalTokens = usage["total_tokens"]?.jsonPrimitive?.intOrNull ?: 0,
            cachedTokens = usage["prompt_tokens_details"]?.jsonObjectOrNull
                ?.get("cached_tokens")?.jsonPrimitive?.intOrNull
                ?: usage["cached_tokens"]?.jsonPrimitive?.intOrNull
                ?: usage["prompt_cache_hit_tokens"]?.jsonPrimitive?.intOrNull
                ?: 0,
        )
    }

    private class ChatCompletionsStreamState {
        private var sequence = 0
        private var textId: String? = null
        private var reasoningId: String? = null
        private var imageId: String? = null
        private val openToolIds = linkedSetOf<String>()
        private var lastToolId: String? = null

        /** tool_call 增量是否需要下发：name/input 任一非空，或本 chunk 带来了 metadata（签名可能单独到达）。 */
        private fun hasToolDeltaPayload(nameDelta: String, input: String, metadata: JsonObject?): Boolean =
            nameDelta.isNotEmpty() || input.isNotEmpty() || metadata != null

        fun append(message: UIMessage, sourceId: String?): List<StreamChunk> = buildList {
            message.parts.forEach { part ->
                when (part) {
                    is UIMessagePart.Text -> if (part.text.isNotEmpty()) {
                        addAll(closeReasoning()); addAll(closeImage()); addAll(closeTools())
                        val id = textId ?: nextId(sourceId, "text").also {
                            textId = it; add(StreamChunk.TextStart(it))
                        }
                        add(StreamChunk.TextDelta(id, part.text))
                    }
                    is UIMessagePart.Reasoning -> if (part.reasoning.isNotEmpty() || part.metadata != null) {
                        addAll(closeText()); addAll(closeImage()); addAll(closeTools())
                        val id = reasoningId ?: nextId(sourceId, "reasoning").also {
                            reasoningId = it; add(StreamChunk.ReasoningStart(it, part.metadata))
                        }
                        add(StreamChunk.ReasoningDelta(id, part.reasoning, part.metadata))
                    }
                    is UIMessagePart.Tool -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeImage())
                        val id = part.toolCallId.ifBlank { lastToolId ?: nextId(sourceId, "tool") }
                        var nameDelta = part.toolName
                        if (openToolIds.add(id)) {
                            nameDelta = ""
                            add(StreamChunk.ToolCallStart(id, part.toolName, part.metadata))
                        }
                        lastToolId = id
                        if (hasToolDeltaPayload(nameDelta, part.input, part.metadata)) {
                            add(StreamChunk.ToolCallDelta(id, nameDelta, part.input, part.metadata))
                        }
                    }
                    is UIMessagePart.Image -> {
                        addAll(closeText()); addAll(closeReasoning()); addAll(closeTools())
                        val id = imageId ?: nextId(sourceId, "image").also {
                            imageId = it; add(StreamChunk.ImageStart(it, metadata = part.metadata))
                        }
                        add(StreamChunk.ImageDelta(id, part.url.substringAfter(";base64,", part.url), part.metadata))
                    }
                    else -> Unit
                }
            }
            if (message.annotations.isNotEmpty()) add(StreamChunk.Annotations(message.annotations))
        }

        fun finish(
            reason: String?,
            responseId: String?,
            model: String?,
            truncated: Boolean,
        ): List<StreamChunk> = buildList {
            addAll(closeText()); addAll(closeReasoning()); addAll(closeImage()); addAll(closeTools())
            add(StreamChunk.Finish(reason, responseId, model, truncated = truncated))
        }

        private fun closeText() = textId?.let { textId = null; listOf(StreamChunk.TextEnd(it)) }.orEmpty()
        private fun closeReasoning() = reasoningId?.let {
            reasoningId = null; listOf(StreamChunk.ReasoningEnd(it))
        }.orEmpty()
        private fun closeImage() = imageId?.let { imageId = null; listOf(StreamChunk.ImageEnd(it)) }.orEmpty()
        private fun closeTools() = openToolIds.toList().map { StreamChunk.ToolCallEnd(it) }.also {
            openToolIds.clear(); lastToolId = null
        }
        private fun nextId(sourceId: String?, kind: String): String =
            "${sourceId?.takeIf(String::isNotBlank)?.let { "$it:" }.orEmpty()}$kind-${++sequence}"
    }

    private companion object {
        val REASONING_DETAIL_DELTA_FIELDS = setOf("text", "summary", "data", "signature")
    }
}
