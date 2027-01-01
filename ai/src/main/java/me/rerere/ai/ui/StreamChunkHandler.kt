package me.rerere.ai.ui

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.util.json
import me.rerere.common.log.AppLogger
import kotlin.time.Clock

private const val TAG = "StreamChunkHandler"

/**
 * 将 Provider 产生的通用流事件合并为一条 [UIMessage]。
 *
 * 文本、推理和图片可能交错到达，因此不能只更新最后一个 part。本类会在收到对应的 `Start`
 * 事件时，记录事件 id 在 [UIMessage.parts] 中的位置；后续 `Delta`、`Snapshot` 和 `End`
 * 事件再通过同一 id 定位并更新该 part。工具调用则直接使用
 * [UIMessagePart.Tool.toolCallId] 定位。
 *
 * [handle] 不会修改传入的消息列表，而是返回包含更新后消息的新列表。如果列表末尾不是助手
 * 消息，第一个事件会自动创建一条空的助手消息。收到 [StreamChunk.Finish] 后，会标记消息完成
 * 并清除内部状态。
 *
 * ## 工作过程
 *
 * 1. 接收一个 [StreamChunk]，检查消息列表非空。
 * 2. 如果列表末尾不是助手消息，创建一条带有当前 [model] id 的空助手消息。
 * 3. 根据事件类型更新助手消息：
 *    - `TextStart/Delta/End`：创建、追加并结束文本 part。
 *    - `ReasoningStart/Delta/End`：创建、追加并标记推理 part 的完成时间。
 *    - `ToolCallStart/Delta/End`：按调用 id 创建工具 part，并逐步拼接工具名和输入参数。
 *    - `ServerToolStart/InputDelta/InputEnd/End`：追踪服务端工具的 JSON 输入、结果和状态。
 *    - `ImageStart/Delta/End`：创建图片 part，并逐步追加 Base64 数据。
 *    - `ImageSnapshot`：用最新的完整 Base64 快照替换同 id 图片的旧数据。
 *    - `Annotations`：追加并去重消息注解。
 *    - `Usage`：将本次用量合并到消息已有的 Token 用量中。
 *    - `Finish`：设置消息完成时间，结束尚未关闭的推理 part，并清空事件索引。
 * 4. 使用 [UIMessage.copy] 生成更新后的助手消息，将其替换到列表末尾并返回新列表。
 *
 * 一段文本流的典型调用顺序如下：
 *
 * ```
 * TextStart(id) -> TextDelta(id, ...) -> TextDelta(id, ...) -> TextEnd(id) -> Finish
 * ```
 *
 * [StreamChunk.Finish] 只代表响应流正常结束，并不保证一定到达。网络错误、协议解析失败或上层取消
 * Flow 时，流可能直接异常结束。此时已经合并的内容仍然保留，但消息的 `finishedAt` 可能为空，尚未
 * 收到 `ReasoningEnd` 的推理 part 也不会由本类自动结束。调用方应在 Flow 的完成或异常处理中执行
 * 必要的 UI 收尾，并丢弃当前 handler；不要将它复用于下一条响应流。
 *
 * 该类保存着一次响应流的合并状态，不是无状态转换器。每条并发响应流都必须使用独立实例，且
 * 事件应按 Provider 产生的顺序交给同一实例处理。
 */
class StreamChunkHandler(private val model: Model? = null) {
    // Map 的值是对应 part 在当前助手消息 parts 列表中的下标。
    private val textPartIndexes = mutableMapOf<String, Int>()
    private val reasoningPartIndexes = mutableMapOf<String, Int>()
    private val imagePartIndexes = mutableMapOf<String, Int>()
    private val serverToolInputBuffers = mutableMapOf<String, StringBuilder>()

    /**
     * 将一个 [chunk] 合并进消息列表末尾的助手消息，并返回新的消息列表。
     *
     * @throws IllegalArgumentException 当 [messages] 为空时抛出
     */
    fun handle(messages: List<UIMessage>, chunk: StreamChunk): List<UIMessage> {
        require(messages.isNotEmpty()) { "messages must not be empty" }

        val targetMessages = if (messages.last().role != MessageRole.ASSISTANT) {
            messages + UIMessage(modelId = model?.id, role = MessageRole.ASSISTANT, parts = emptyList())
        } else {
            messages
        }
        val updatedMessage = append(targetMessages.last(), chunk)
        return targetMessages.dropLast(1) + updatedMessage
    }

    private fun append(message: UIMessage, chunk: StreamChunk): UIMessage = with(message) {
        when (chunk) {
            is StreamChunk.TextStart -> appendTextStart(chunk)
            is StreamChunk.TextDelta -> appendTextDelta(chunk)
            is StreamChunk.TextEnd -> this.also { textPartIndexes.remove(chunk.id) }
            is StreamChunk.ReasoningStart -> appendReasoningStart(chunk)
            is StreamChunk.ReasoningDelta -> appendReasoningDelta(chunk)
            is StreamChunk.ReasoningEnd -> appendReasoningEnd(chunk)

            is StreamChunk.ToolCallStart -> appendToolCallStart(chunk)
            is StreamChunk.ToolCallDelta -> appendToolCallDelta(chunk)
            is StreamChunk.ToolCallEnd -> this
            is StreamChunk.ServerToolStart -> appendServerToolStart(chunk)
            is StreamChunk.ServerToolInputDelta -> appendServerToolInputDelta(chunk)
            is StreamChunk.ServerToolInputEnd -> appendServerToolInputEnd(chunk)
            is StreamChunk.ServerToolEnd -> appendServerToolEnd(chunk)
            is StreamChunk.ImageStart -> appendImageStart(chunk)
            is StreamChunk.ImageDelta -> appendImageDelta(chunk)
            is StreamChunk.ImageSnapshot -> appendImageSnapshot(chunk)
            is StreamChunk.ImageEnd -> this.also { imagePartIndexes.remove(chunk.id) }
            is StreamChunk.Annotations -> copy(annotations = (annotations + chunk.annotations).distinct())
            is StreamChunk.Usage -> copy(usage = usage.merge(chunk.usage))
            is StreamChunk.Finish -> appendFinish(chunk)

            // ── 服务端富事件（渲染增强）：承载为 UIMessageAnnotation，供附属区渲染 ──
            is StreamChunk.TurnStarted -> this

            is StreamChunk.Phase ->
                if (chunk.label.isBlank()) this
                else copy(annotations = (annotations + UIMessageAnnotation.PhaseIndicator(chunk.label)).distinct())

            is StreamChunk.Notice ->
                if (chunk.text.isBlank()) this
                else copy(annotations = (annotations + UIMessageAnnotation.Notice(chunk.text, chunk.level)).distinct())

            is StreamChunk.CompactionStarted ->
                copy(annotations = annotations + UIMessageAnnotation.CompactionNotice(chunk.trigger))

            is StreamChunk.CompactionDone -> this

            is StreamChunk.ToolProgress -> this

            is StreamChunk.ApprovalRequest ->
                copy(annotations = annotations + UIMessageAnnotation.ApprovalRequest(chunk.id, chunk.tool, chunk.subject))

            is StreamChunk.AskRequest ->
                copy(annotations = annotations + UIMessageAnnotation.AskRequest(chunk.id, chunk.questions))
        }
    }

    private fun UIMessage.appendTextStart(chunk: StreamChunk.TextStart): UIMessage {
        if (chunk.id in textPartIndexes) return this
        return copy(parts = parts + UIMessagePart.Text("", chunk.metadata)).also {
            textPartIndexes[chunk.id] = parts.size
        }
    }

    private fun UIMessage.appendTextDelta(chunk: StreamChunk.TextDelta): UIMessage {
        val index = textPartIndexes[chunk.id]
        // 容忍 Provider 未发送 Start：首次收到 Delta 时直接创建对应 part。
        if (index == null || parts.getOrNull(index) !is UIMessagePart.Text) {
            return copy(parts = parts + UIMessagePart.Text(chunk.text, chunk.metadata)).also {
                textPartIndexes[chunk.id] = parts.size
            }
        }
        return copy(parts = parts.toMutableList().apply {
            val text = get(index) as UIMessagePart.Text
            set(
                index,
                text.copy(
                    text = text.text + chunk.text,
                    metadata = chunk.metadata ?: text.metadata,
                )
            )
        })
    }

    private fun UIMessage.appendReasoningStart(chunk: StreamChunk.ReasoningStart): UIMessage {
        if (chunk.id in reasoningPartIndexes) return this
        return copy(parts = parts + UIMessagePart.Reasoning(
            reasoning = "",
            createdAt = Clock.System.now(),
            finishedAt = null,
            metadata = chunk.metadata,
            reasoningType = chunk.reasoningType,
        )).also { reasoningPartIndexes[chunk.id] = parts.size }
    }

    private fun UIMessage.appendReasoningDelta(chunk: StreamChunk.ReasoningDelta): UIMessage {
        val index = reasoningPartIndexes[chunk.id]
        if (index == null || parts.getOrNull(index) !is UIMessagePart.Reasoning) {
            // 诊断：Start 未到、或 ReasoningEnd 之后迟到的增量都会在这里新建一个 part。
            // 「思考少字」可疑点之一就是迟到增量另起了 part（前面的已关闭），出现即会看到这行。
            AppLogger.w(TAG, "reasoning delta without start: id=${chunk.id} text=${chunk.text.take(24)}")
            return copy(parts = parts + UIMessagePart.Reasoning(
                reasoning = chunk.text,
                createdAt = Clock.System.now(),
                finishedAt = null,
                metadata = chunk.metadata,
                reasoningType = chunk.reasoningType,
            )).also { reasoningPartIndexes[chunk.id] = parts.size }
        }
        return copy(parts = parts.toMutableList().apply {
            val reasoning = get(index) as UIMessagePart.Reasoning
            set(index, reasoning.copy(
                reasoning = reasoning.reasoning + chunk.text,
                metadata = chunk.metadata ?: reasoning.metadata,
                reasoningType = chunk.reasoningType,
            ))
        })
    }

    private fun UIMessage.appendReasoningEnd(chunk: StreamChunk.ReasoningEnd): UIMessage {
        val index = reasoningPartIndexes.remove(chunk.id)
        if (index == null || parts.getOrNull(index) !is UIMessagePart.Reasoning) return this
        // 诊断：关闭时的落库字数。与 decoder 侧「关闭时已累计的字数」对比即可判定丢在哪一层。
        (parts[index] as? UIMessagePart.Reasoning)?.let { closed ->
            AppLogger.i(TAG, "reasoning end: id=${chunk.id} chars=${closed.reasoning.length}")
        }
        return copy(parts = parts.toMutableList().apply {
            val reasoning = get(index) as UIMessagePart.Reasoning
            set(index, reasoning.copy(
                finishedAt = Clock.System.now(),
                metadata = chunk.metadata ?: reasoning.metadata,
            ))
        })
    }

    private fun UIMessage.appendToolCallStart(chunk: StreamChunk.ToolCallStart): UIMessage {
        if (parts.any { it is UIMessagePart.Tool && it.toolCallId == chunk.id }) return this
        return copy(parts = parts + UIMessagePart.Tool(
            toolCallId = chunk.id,
            toolName = chunk.toolName,
            input = "",
            metadata = chunk.metadata,
        ))
    }

    private fun UIMessage.appendToolCallDelta(chunk: StreamChunk.ToolCallDelta): UIMessage =
        copy(parts = parts.map { part ->
            // 工具调用可以并行生成，通过 toolCallId 而不是 part 位置识别目标。
            if (part is UIMessagePart.Tool && part.toolCallId == chunk.id) {
                // 有些流式网关在后续 chunk 里重复下发完整工具名：直接拼接会把名字
                // 拼成 "keyboard_statuskeyboard_status"。整名重复就不再拼，分片名
                // （前缀不同）仍照旧累加。
                val nameDelta =
                    if (chunk.toolNameDelta.isNotEmpty() && chunk.toolNameDelta == part.toolName) {
                        ""
                    } else {
                        chunk.toolNameDelta
                    }
                // 同理：有的网关把整段参数 JSON 在后续 chunk 里重复下发（累加后变成 "{}{}"，
                // 参数解析失败）。整段与现有累加值相同就不再重复累加，正常分片照旧。
                val inputDelta =
                    if (chunk.inputDelta.isNotEmpty() && chunk.inputDelta == part.input) {
                        ""
                    } else {
                        chunk.inputDelta
                    }
                part.copy(
                    toolName = part.toolName + nameDelta,
                    input = part.input + inputDelta,
                    metadata = chunk.metadata ?: part.metadata,
                )
            } else part
        })

    private fun UIMessage.appendServerToolStart(chunk: StreamChunk.ServerToolStart): UIMessage {
        val index = parts.indexOfFirst {
            it is UIMessagePart.ServerTool && it.toolCallId == chunk.id
        }
        if (index < 0) {
            return copy(parts = parts + UIMessagePart.ServerTool(
                toolCallId = chunk.id,
                toolName = chunk.toolName,
                input = chunk.input,
                status = ServerToolStatus.IN_PROGRESS,
                metadata = chunk.metadata,
            ))
        }
        return copy(parts = parts.toMutableList().apply {
            val tool = get(index) as UIMessagePart.ServerTool
            set(index, tool.copy(
                toolName = chunk.toolName.ifBlank { tool.toolName },
                input = chunk.input ?: tool.input,
                metadata = mergeMetadata(tool.metadata, chunk.metadata),
            ))
        })
    }

    private fun UIMessage.appendServerToolInputDelta(chunk: StreamChunk.ServerToolInputDelta): UIMessage {
        val buffer = serverToolInputBuffers.getOrPut(chunk.id) { StringBuilder() }
        buffer.append(chunk.inputDelta)
        return updateServerTool(chunk.id) { tool ->
            tool.copy(metadata = mergeMetadata(tool.metadata, chunk.metadata))
        }
    }

    private fun UIMessage.appendServerToolInputEnd(chunk: StreamChunk.ServerToolInputEnd): UIMessage {
        val input = serverToolInputBuffers.remove(chunk.id)?.toString()?.takeIf { it.isNotBlank() }
            ?.let(::parseServerToolJson)
        if (input == null) return this
        return updateServerTool(chunk.id) { it.copy(input = input) }
    }

    private fun UIMessage.appendServerToolEnd(chunk: StreamChunk.ServerToolEnd): UIMessage {
        val bufferedInput = serverToolInputBuffers.remove(chunk.id)?.toString()?.takeIf { it.isNotBlank() }
            ?.let(::parseServerToolJson)
        val index = parts.indexOfFirst {
            it is UIMessagePart.ServerTool && it.toolCallId == chunk.id
        }
        if (index < 0) {
            return copy(parts = parts + UIMessagePart.ServerTool(
                toolCallId = chunk.id,
                toolName = "",
                input = chunk.input ?: bufferedInput,
                output = chunk.output,
                status = chunk.status,
                metadata = chunk.metadata,
            ))
        }
        return updateServerTool(chunk.id) { tool ->
            tool.copy(
                input = chunk.input ?: bufferedInput ?: tool.input,
                output = chunk.output ?: tool.output,
                status = chunk.status,
                metadata = mergeMetadata(tool.metadata, chunk.metadata),
            )
        }
    }

    private fun UIMessage.appendImageStart(chunk: StreamChunk.ImageStart): UIMessage {
        if (chunk.id in imagePartIndexes) return this
        return copy(parts = parts + UIMessagePart.Image(
            url = "data:${chunk.mimeType};base64,",
            metadata = chunk.metadata,
        )).also { imagePartIndexes[chunk.id] = parts.size }
    }

    private fun UIMessage.appendImageDelta(chunk: StreamChunk.ImageDelta): UIMessage {
        val index = imagePartIndexes[chunk.id]
        if (index == null || parts.getOrNull(index) !is UIMessagePart.Image) {
            return copy(parts = parts + UIMessagePart.Image(chunk.data, chunk.metadata)).also {
                imagePartIndexes[chunk.id] = parts.size
            }
        }
        return copy(parts = parts.toMutableList().apply {
            val image = get(index) as UIMessagePart.Image
            set(index, image.copy(
                url = image.url + chunk.data,
                metadata = chunk.metadata ?: image.metadata,
            ))
        })
    }

    private fun UIMessage.appendImageSnapshot(chunk: StreamChunk.ImageSnapshot): UIMessage {
        val index = imagePartIndexes[chunk.id]
        if (index == null || parts.getOrNull(index) !is UIMessagePart.Image) {
            return copy(
                parts = parts + UIMessagePart.Image(
                    url = "data:image/png;base64,${chunk.data}",
                    metadata = chunk.metadata,
                )
            ).also { imagePartIndexes[chunk.id] = parts.size }
        }
        return copy(parts = parts.toMutableList().apply {
            val image = get(index) as UIMessagePart.Image
            // Snapshot 是一张完整的可渲染图片，只替换 data URL 的数据部分；
            // 与 ImageDelta 不同，它不会把数据追加到上一帧之后。
            val dataUrlPrefix = image.url.substringBefore(",").takeIf { it.startsWith("data:") }
                ?: "data:image/png;base64"
            set(index, image.copy(
                url = "$dataUrlPrefix,${chunk.data}",
                metadata = chunk.metadata ?: image.metadata,
            ))
        })
    }

    private fun UIMessage.appendFinish(chunk: StreamChunk.Finish): UIMessage =
        copy(
            finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
            finishReason = chunk.finishReason,
            streamTruncated = chunk.truncated,
        ).finishReasoning().also {
            // Finish 同时结束尚未显式结束的 reasoning，并释放本次响应流的索引状态。
            textPartIndexes.clear()
            reasoningPartIndexes.clear()
            imagePartIndexes.clear()
            serverToolInputBuffers.clear()
        }

    private fun UIMessage.updateServerTool(
        id: String,
        transform: (UIMessagePart.ServerTool) -> UIMessagePart.ServerTool,
    ): UIMessage = copy(parts = parts.map { part ->
        if (part is UIMessagePart.ServerTool && part.toolCallId == id) transform(part) else part
    })
}

private fun parseServerToolJson(value: String) = runCatching {
    json.parseToJsonElement(value)
}.getOrElse { JsonPrimitive(value) }

private fun mergeMetadata(old: JsonObject?, new: JsonObject?): JsonObject? = when {
    old == null -> new
    new == null -> old
    else -> JsonObject(old + new)
}

fun List<UIMessage>.handleTextGenerationResult(
    result: TextGenerationResult,
    model: Model? = null,
): List<UIMessage> {
    require(isNotEmpty()) { "messages must not be empty" }
    val incoming = result.message.copy(
        modelId = model?.id,
        modelSnapshot = model?.let { ModelSnapshot(it.modelId, it.displayName) } ?: result.message.modelSnapshot,
        usage = result.usage,
        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
    ).finishReasoning()
    return if (last().role != incoming.role) {
        this + incoming
    } else {
        dropLast(1) + last().appendMessage(incoming).copy(
            modelId = model?.id ?: last().modelId,
            modelSnapshot = model?.let { ModelSnapshot(it.modelId, it.displayName) } ?: last().modelSnapshot,
            usage = last().usage.merge(result.usage ?: TokenUsage()),
            finishedAt = incoming.finishedAt,
        ).finishReasoning()
    }
}

/** 带 Claude thinking 签名或 redacted_thinking 加密数据的推理块（不可与相邻块合并）。 */
private fun UIMessagePart.Reasoning.hasClaudeBlockMetadata(): Boolean {
    val meta = metadataAs<ClaudeReasoningMetadata>() ?: return false
    return meta.signature != null || meta.redactedData != null
}

private fun UIMessage.appendMessage(delta: UIMessage): UIMessage {
    var newParts = delta.parts.fold(parts) { acc, deltaPart ->
        when (deltaPart) {
            is UIMessagePart.Text -> {
                if (deltaPart.text.isEmpty()) {
                    acc
                } else {
                    val lastPart = acc.lastOrNull()
                    if (lastPart is UIMessagePart.Text) {
                        acc.dropLast(1) + lastPart.copy(text = lastPart.text + deltaPart.text)
                    } else {
                        acc + deltaPart
                    }
                }
            }

            // 非流式解析已经产出完整可渲染的 URL(data URI 或 http)，
            // 这里每张图片都是独立的完整图片，不能拼接 URL 或补 data 前缀。
            is UIMessagePart.Image -> acc + deltaPart

            is UIMessagePart.Reasoning -> {
                if (deltaPart.reasoning.isEmpty() && deltaPart.metadata == null) {
                    acc
                } else {
                    val lastPart = acc.lastOrNull()
                    // Claude 的 thinking（带 signature）/ redacted_thinking（带 redactedData）
                    // 是各自独立的块，必须原样回传；合并会让一侧的元数据被覆盖、回放时 400。
                    val mergeableLast = (lastPart as? UIMessagePart.Reasoning)?.takeIf {
                        it.reasoningType == deltaPart.reasoningType &&
                            !it.hasClaudeBlockMetadata() &&
                            !deltaPart.hasClaudeBlockMetadata()
                    }
                    if (mergeableLast != null) {
                        acc.dropLast(1) + UIMessagePart.Reasoning(
                            reasoning = mergeableLast.reasoning + deltaPart.reasoning,
                            createdAt = mergeableLast.createdAt,
                            finishedAt = null,
                            metadata = deltaPart.metadata ?: mergeableLast.metadata,
                            reasoningType = mergeableLast.reasoningType,
                        )
                    } else {
                        acc + deltaPart
                    }
                }
            }

            is UIMessagePart.Tool -> {
                if (deltaPart.toolCallId.isBlank()) {
                    val lastTool = acc.lastOrNull { it is UIMessagePart.Tool } as? UIMessagePart.Tool
                    if (lastTool != null) {
                        acc.map { part -> if (part === lastTool) part.merge(deltaPart) else part }
                    } else {
                        acc + deltaPart.copy()
                    }
                } else {
                    val existingPart = acc.find {
                        it is UIMessagePart.Tool && it.toolCallId == deltaPart.toolCallId
                    } as? UIMessagePart.Tool
                    if (existingPart == null) {
                        acc + deltaPart.copy()
                    } else {
                        acc.map { part ->
                            if (part is UIMessagePart.Tool && part.toolCallId == deltaPart.toolCallId) {
                                part.merge(deltaPart)
                            } else {
                                part
                            }
                        }
                    }
                }
            }

            is UIMessagePart.ServerTool -> {
                val existingPart = acc.find {
                    it is UIMessagePart.ServerTool && it.toolCallId == deltaPart.toolCallId
                } as? UIMessagePart.ServerTool
                if (existingPart == null) {
                    acc + deltaPart
                } else {
                    acc.map { part ->
                        if (part is UIMessagePart.ServerTool && part.toolCallId == deltaPart.toolCallId) {
                            part.copy(
                                toolName = deltaPart.toolName.ifBlank { part.toolName },
                                input = deltaPart.input ?: part.input,
                                output = deltaPart.output ?: part.output,
                                status = deltaPart.status,
                                metadata = mergeMetadata(part.metadata, deltaPart.metadata),
                            )
                        } else part
                    }
                }
            }

            else -> acc
        }
    }

    if (parts.filterIsInstance<UIMessagePart.Reasoning>().isNotEmpty() &&
        delta.parts.filterIsInstance<UIMessagePart.Reasoning>().isEmpty()
    ) {
        newParts = newParts.map { part ->
            if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
                part.copy(finishedAt = Clock.System.now())
            } else {
                part
            }
        }
    }

    return copy(
        parts = newParts,
        annotations = delta.annotations.ifEmpty { annotations },
    )
}
