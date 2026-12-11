package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.stream.DecodeResult
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.ClaudeReasoningMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import me.rerere.ai.util.parseErrorDetail

internal class ClaudeStreamDecoder : StreamChunkDecoder {
    private val blocks = mutableMapOf<Int, ClaudeStreamBlock>()
    private var responseId: String? = null
    private var responseModel: String? = null
    private var finishReason: String? = null
    private var finished = false
    // Set by message_stop, the [DONE] sentinel, or a reported stop_reason
    // (message_delta is ordered after every content block, so a stop_reason
    // means no block input is still in flight). Clean EOF with none of these
    // is a truncated stream.
    private var terminalSeen = false

    override fun accept(event: SseEvent): DecodeResult {
        if (finished) return DecodeResult(completed = true)
        if (event.data == "[DONE]") {
            terminalSeen = true
            return DecodeResult(finish(), completed = true)
        }

        val dataJson = json.parseToJsonElement(event.data).jsonObject
        if (event.event == "error") {
            throw (dataJson["error"] ?: dataJson).parseErrorDetail()
        }

        parseMessageHeader(dataJson)

        val chunks = buildList {
            parseTokenUsage(dataJson)?.let { add(StreamChunk.Usage(it)) }
            val index = dataJson["index"]?.jsonPrimitive?.intOrNull
            val contentBlock = dataJson["content_block"]?.jsonObject

            if (event.event == "content_block_start" && index != null && contentBlock != null) {
                handleContentBlockStart(event, index, contentBlock, this)
            }

            if (event.event == "content_block_delta" && index != null) {
                handleContentBlockDelta(dataJson, index, this)
            }

            if (event.event == "content_block_stop" && index != null) {
                handleContentBlockStop(index, this)
            }
        }

        return if (event.event == "message_stop") {
            terminalSeen = true
            DecodeResult(chunks + finish(), completed = true)
        } else {
            DecodeResult(chunks)
        }
    }

    private fun parseMessageHeader(dataJson: JsonObject) {
        dataJson["message"]?.jsonObject?.let { message ->
            responseId = message["id"]?.jsonPrimitive?.contentOrNull ?: responseId
            responseModel = message["model"]?.jsonPrimitive?.contentOrNull ?: responseModel
        }
        dataJson["delta"]?.jsonObject?.get("stop_reason")?.jsonPrimitive?.contentOrNull?.let {
            finishReason = it
            terminalSeen = true
        }
    }

    private fun handleContentBlockStart(
        event: SseEvent,
        index: Int,
        contentBlock: JsonObject,
        chunks: MutableList<StreamChunk>,
    ) {
        val kind = contentBlock["type"]?.jsonPrimitive?.contentOrNull ?: ""
        val blockId = resolveBlockId(contentBlock, index, event)
        val metadata = reasoningMetadata(kind, contentBlock)
        blocks[index] = ClaudeStreamBlock(kind, blockId, metadata)
        when (kind) {
            "text" -> chunks.add(StreamChunk.TextStart(blockId))
            "thinking", "redacted_thinking" -> chunks.add(StreamChunk.ReasoningStart(blockId, metadata))
            "tool_use" -> startToolUseBlock(contentBlock, blockId, chunks)
            else -> startServerToolBlock(kind, contentBlock, index, blockId, chunks)
        }
    }

    private fun resolveBlockId(contentBlock: JsonObject, index: Int, event: SseEvent): String =
        contentBlock["id"]?.jsonPrimitive?.contentOrNull
            ?: contentBlock["tool_use_id"]?.jsonPrimitive?.contentOrNull
            ?: "${responseId ?: event.id ?: "response"}:block-$index"

    private fun reasoningMetadata(kind: String, contentBlock: JsonObject): JsonObject? = when (kind) {
        "thinking" -> contentBlock["signature"]?.jsonPrimitive?.contentOrNull?.let {
            ClaudeReasoningMetadata(signature = it).toMetadata()
        }
        "redacted_thinking" -> contentBlock["data"]?.jsonPrimitive?.contentOrNull?.let {
            ClaudeReasoningMetadata(redactedData = it).toMetadata()
        }
        else -> null
    }

    private fun startToolUseBlock(
        contentBlock: JsonObject,
        blockId: String,
        chunks: MutableList<StreamChunk>,
    ) {
        chunks.add(StreamChunk.ToolCallStart(
            id = blockId,
            toolName = contentBlock["name"]?.jsonPrimitive?.contentOrNull ?: "",
        ))
        val input = contentBlock["input"]?.jsonObject
        if (input != null && input.isNotEmpty()) {
            chunks.add(StreamChunk.ToolCallDelta(
                id = blockId,
                inputDelta = json.encodeToString(input),
            ))
        }
    }

    private fun startServerToolBlock(
        kind: String,
        contentBlock: JsonObject,
        index: Int,
        blockId: String,
        chunks: MutableList<StreamChunk>,
    ) {
        if (kind.isClaudeServerToolUseType()) {
            chunks.add(StreamChunk.ServerToolStart(
                id = blockId,
                toolName = contentBlock["name"]?.jsonPrimitive?.contentOrNull ?: "",
                input = contentBlock["input"],
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                    call = contentBlock,
                    callIndex = index,
                ).toMetadata(),
            ))
        } else if (kind.isClaudeServerToolResultType()) {
            val output = contentBlock["content"]
            chunks.add(StreamChunk.ServerToolEnd(
                id = blockId,
                output = output,
                status = if (output.isClaudeServerToolError()) {
                    ServerToolStatus.FAILED
                } else {
                    ServerToolStatus.COMPLETED
                },
                metadata = ServerToolMetadata(
                    protocol = ServerToolProtocol.ANTHROPIC_MESSAGES,
                    result = contentBlock,
                    resultIndex = index,
                ).toMetadata(),
            ))
        }
    }

    private fun handleContentBlockDelta(
        dataJson: JsonObject,
        index: Int,
        chunks: MutableList<StreamChunk>,
    ) {
        val block = blocks[index] ?: error("Unknown content block index: $index")
        val delta = dataJson["delta"]?.jsonObject ?: JsonObject(emptyMap())
        when (delta["type"]?.jsonPrimitive?.contentOrNull) {
            "text_delta" -> chunks.add(StreamChunk.TextDelta(
                block.id,
                delta["text"]?.jsonPrimitive?.contentOrNull ?: "",
            ))
            "thinking_delta" -> chunks.add(StreamChunk.ReasoningDelta(
                block.id,
                delta["thinking"]?.jsonPrimitive?.contentOrNull ?: "",
                block.metadata,
            ))
            "signature_delta" -> {
                val metadata = delta["signature"]?.jsonPrimitive?.contentOrNull?.let {
                    ClaudeReasoningMetadata(signature = it).toMetadata()
                }
                blocks[index] = block.copy(metadata = metadata ?: block.metadata)
                chunks.add(StreamChunk.ReasoningDelta(block.id, "", metadata))
            }
            "input_json_delta" -> {
                val partialJson = delta["partial_json"]?.jsonPrimitive?.contentOrNull ?: ""
                if (block.kind.isClaudeServerToolUseType()) {
                    chunks.add(StreamChunk.ServerToolInputDelta(block.id, partialJson))
                } else {
                    chunks.add(StreamChunk.ToolCallDelta(id = block.id, inputDelta = partialJson))
                }
            }
        }
    }

    private fun handleContentBlockStop(index: Int, chunks: MutableList<StreamChunk>) {
        val block = blocks.remove(index) ?: error("Unknown content block index: $index")
        endBlock(block)?.let(chunks::add)
    }

    override fun onClosed(): List<StreamChunk> = finish()

    private fun finish(): List<StreamChunk> {
        if (finished) return emptyList()
        finished = true
        return buildList {
            blocks.values.mapNotNull(::endBlock).forEach(::add)
            blocks.clear()
            add(StreamChunk.Finish(
                finishReason ?: if (terminalSeen) "stop" else null,
                responseId,
                responseModel,
                truncated = !terminalSeen,
            ))
        }
    }

    private fun endBlock(block: ClaudeStreamBlock): StreamChunk? = when (block.kind) {
        "text" -> StreamChunk.TextEnd(block.id)
        "thinking", "redacted_thinking" -> StreamChunk.ReasoningEnd(block.id, block.metadata)
        "tool_use" -> StreamChunk.ToolCallEnd(block.id)
        else -> if (block.kind.isClaudeServerToolUseType()) {
            StreamChunk.ServerToolInputEnd(block.id)
        } else {
            null
        }
    }

    private fun parseTokenUsage(bodyJson: JsonObject): TokenUsage? {
        val usageJson = bodyJson["usage"]?.jsonObject
            ?: bodyJson["message"]?.jsonObject?.get("usage")?.jsonObject
            ?: return null
        val inputTokens = usageJson["input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val cachedInputTokens = usageJson["cache_read_input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val cachedCreationTokens = usageJson["cache_creation_input_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val completionTokens = usageJson["output_tokens"]?.jsonPrimitive?.intOrNull ?: 0
        val promptTokens = inputTokens + cachedInputTokens + cachedCreationTokens
        return TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            totalTokens = promptTokens + completionTokens,
            cachedTokens = cachedInputTokens,
        )
    }

    private data class ClaudeStreamBlock(
        val kind: String,
        val id: String,
        val metadata: JsonObject? = null,
    )
}
