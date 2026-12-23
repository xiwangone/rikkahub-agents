package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.AudioContent
import io.modelcontextprotocol.kotlin.sdk.types.BlobResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.EmbeddedResource
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.ResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.ResourceLink
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.TextResourceContents
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.InputSchema
import java.util.concurrent.atomic.AtomicInteger

/**
 * Size and concurrency budgets for the MCP client boundary.
 *
 * A server response is untrusted input: without a cap, one tool result or
 * tool list can be arbitrarily large and lands in memory, on disk, in the
 * persisted settings, and finally in the model context. The budgets here
 * are deliberately generous (well above what the downstream tool-output
 * truncation keeps) and overflow is handled by truncation with an explicit
 * marker, or by an explicit per-item error, never by silently dropping
 * data or rejecting the whole result.
 */
internal object McpBudgets {
    const val MAX_RESULT_BLOCKS = 128
    const val MAX_RESULT_TEXT_BYTES = 512 * 1024
    const val MAX_BLOCK_TEXT_BYTES = 256 * 1024
    const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    const val MAX_RESULT_IMAGE_BYTES = 20 * 1024 * 1024
    const val MAX_STRUCTURED_CONTENT_BYTES = 256 * 1024
    const val MAX_META_BYTES = 16 * 1024

    const val MAX_TOOLS_PER_SERVER = 256
    const val MAX_TOOL_NAME_CHARS = 256
    const val MAX_TOOL_TITLE_CHARS = 256
    const val MAX_TOOL_DESCRIPTION_BYTES = 8 * 1024
    const val MAX_TOOL_SCHEMA_BYTES = 64 * 1024

    /** Total byte budget for one mcp_list_tools response. */
    const val MAX_LIST_TOOLS_OUTPUT_BYTES = 256 * 1024

    const val MAX_CONCURRENT_CALLS_PER_SERVER = 4
    const val MAX_QUEUED_CALLS_PER_SERVER = 16
    const val CALL_QUEUE_TIMEOUT_MS = 30_000L
}

internal data class McpResultBudget(
    val maxBlocks: Int = McpBudgets.MAX_RESULT_BLOCKS,
    val maxTextBytes: Int = McpBudgets.MAX_RESULT_TEXT_BYTES,
    val maxBlockTextBytes: Int = McpBudgets.MAX_BLOCK_TEXT_BYTES,
    val maxImageBytes: Int = McpBudgets.MAX_IMAGE_BYTES,
    val maxTotalImageBytes: Long = McpBudgets.MAX_RESULT_IMAGE_BYTES.toLong(),
    val maxStructuredContentBytes: Int = McpBudgets.MAX_STRUCTURED_CONTENT_BYTES,
    val maxMetaBytes: Int = McpBudgets.MAX_META_BYTES,
)

internal data class McpToolListBudget(
    val maxTools: Int = McpBudgets.MAX_TOOLS_PER_SERVER,
    val maxNameChars: Int = McpBudgets.MAX_TOOL_NAME_CHARS,
    val maxTitleChars: Int = McpBudgets.MAX_TOOL_TITLE_CHARS,
    val maxDescriptionBytes: Int = McpBudgets.MAX_TOOL_DESCRIPTION_BYTES,
    val maxSchemaBytes: Int = McpBudgets.MAX_TOOL_SCHEMA_BYTES,
)

/** Result of truncating [text] to a UTF-8 byte budget. */
internal data class BoundedText(
    val text: String,
    val truncated: Boolean,
    val originalBytes: Long,
    val shownBytes: Long,
) {
    /** The bounded text plus an explicit marker when anything was cut. */
    fun withTruncationMarker(limitBytes: Int): String = if (!truncated) {
        text
    } else {
        text + "\n[truncated: original_bytes=$originalBytes shown_bytes=$shownBytes " +
            "limit_bytes=$limitBytes]"
    }
}

/**
 * Truncate [text] to at most [maxBytes] UTF-8 bytes without splitting a
 * code point. Counts bytes by walking chars, so a huge input is never
 * copied into a byte array just to measure it.
 */
internal fun truncateUtf8(text: String, maxBytes: Int): BoundedText {
    val limit = maxBytes.coerceAtLeast(0)
    var totalBytes = 0L
    var cutIndex = text.length
    var shownBytes = 0L
    var index = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        val byteCount = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        totalBytes += byteCount
        if (totalBytes <= limit) {
            shownBytes = totalBytes
            cutIndex = index + Character.charCount(codePoint)
        }
        index += Character.charCount(codePoint)
    }
    if (totalBytes <= limit) {
        return BoundedText(text, truncated = false, originalBytes = totalBytes, shownBytes = totalBytes)
    }
    return BoundedText(
        text = text.substring(0, cutIndex),
        truncated = true,
        originalBytes = totalBytes,
        shownBytes = shownBytes,
    )
}

/** Exact UTF-8 byte count of [text], counted without copying it. */
internal fun utf8ByteCount(text: String): Long = truncateUtf8(text, Int.MAX_VALUE).originalBytes

/**
 * Approximate serialized size of a JSON element in bytes, walked
 * iteratively so deeply nested input cannot overflow the stack. Used for
 * budget decisions only; the count is close to, not exactly, the encoded
 * length (string escaping is not modelled).
 */
internal fun jsonElementBytes(element: JsonElement): Long {
    var total = 0L
    val stack = ArrayDeque<JsonElement>()
    stack.addLast(element)
    while (stack.isNotEmpty()) {
        when (val node = stack.removeLast()) {
            is JsonObject -> {
                total += 2
                for ((key, value) in node) {
                    total += utf8ByteCount(key) + 4
                    stack.addLast(value)
                }
            }
            is JsonArray -> {
                total += 2 + node.size
                node.forEach { stack.addLast(it) }
            }
            is JsonPrimitive -> {
                total += if (node.isString) {
                    utf8ByteCount(node.content) + 2
                } else {
                    node.content.length.toLong()
                }
            }
            JsonNull -> total += 4
        }
        if (total > (1L shl 62)) return total
    }
    return total
}

/** Largest base64 length that can decode to at most [maxDecodedBytes]. */
internal fun maxBase64Chars(maxDecodedBytes: Int): Long =
    ((maxDecodedBytes.toLong() + 2) / 3) * 4

/** Upper bound of the decoded size of a base64 string of [chars] chars. */
internal fun estimatedBase64DecodedBytes(chars: Long): Long = (chars / 4) * 3 + 3

/**
 * Apply the result budget to one tool result: text is truncated with a
 * marker, excess blocks are dropped with a marker, oversized images are
 * replaced by an explicit error block (checked on the base64 length,
 * before any decoding), and binary payloads that have no model-facing
 * rendering become explicit placeholders instead of a raw JSON dump.
 * [CallToolResult.isError] is preserved; interpreting it is the caller's
 * job.
 */
internal fun sanitizeCallToolResult(
    result: CallToolResult,
    budget: McpResultBudget = McpResultBudget(),
): CallToolResult {
    var remainingTextBytes = budget.maxTextBytes
    var remainingImageBytes = budget.maxTotalImageBytes
    val out = mutableListOf<ContentBlock>()
    var droppedBlocks = 0

    fun boundedTextBlock(text: String): TextContent {
        val limit = minOf(budget.maxBlockTextBytes, remainingTextBytes).coerceAtLeast(0)
        val bounded = truncateUtf8(text, limit)
        remainingTextBytes -= bounded.shownBytes.toInt()
        return TextContent(bounded.withTruncationMarker(limit))
    }

    for ((index, block) in result.content.withIndex()) {
        if (out.size >= budget.maxBlocks) {
            droppedBlocks = result.content.size - index
            break
        }
        when (block) {
            is TextContent -> out += boundedTextBlock(block.text)
            is ImageContent -> {
                val (content, remaining) = boundedImageBlock(block, budget, remainingImageBytes)
                remainingImageBytes = remaining
                out += content
            }
            is AudioContent -> out += TextContent(
                "[audio content omitted: mime_type=${block.mimeType} base64_chars=${block.data.length}]"
            )
            is EmbeddedResource -> out += when (val resource = block.resource) {
                is TextResourceContents -> boundedTextBlock(resource.text)
                else -> TextContent(embeddedResourcePlaceholder(resource))
            }
            is ResourceLink -> out += boundedTextBlock(
                buildString {
                    append("[resource link: ").append(block.name).append(' ').append(block.uri)
                    block.description?.takeIf { it.isNotBlank() }?.let { append(" - ").append(it) }
                    append(']')
                }
            )
        }
    }
    if (droppedBlocks > 0) {
        out += TextContent(
            "[truncated: $droppedBlocks content block(s) omitted, limit_blocks=${budget.maxBlocks}]"
        )
    }

    val structured = result.structuredContent?.let {
        boundedJsonObject(it, budget.maxStructuredContentBytes)
    }
    val meta = result.meta?.let { boundedJsonObject(it, budget.maxMetaBytes) }
    return result.copy(content = out, structuredContent = structured, meta = meta)
}

internal data class SanitizedServerTools(
    val tools: List<Tool>,
    val droppedCount: Int,
    val truncatedDescriptionCount: Int,
    val omittedSchemaCount: Int,
)

private fun toolSchemaBytes(schema: ToolSchema?): Long {
    if (schema == null) return 0
    var total = 32L
    schema.properties?.let { total += jsonElementBytes(it) }
    schema.defs?.let { total += jsonElementBytes(it) }
    schema.required?.forEach { total += utf8ByteCount(it) + 4 }
    return total
}

/**
 * Apply the tool-list budget to a server's discovered tools before they
 * are persisted or shown to the model: count is capped, unusable entries
 * (blank/overlong/duplicate names) are dropped and counted, descriptions
 * are truncated with a marker, and an oversized input schema is replaced
 * by an empty object schema plus an explicit note in the description so
 * the tool stays listed and callable instead of vanishing.
 */
internal fun sanitizeServerTools(
    serverTools: List<Tool>,
    budget: McpToolListBudget = McpToolListBudget(),
): SanitizedServerTools {
    val out = mutableListOf<Tool>()
    val seenNames = mutableSetOf<String>()
    var dropped = 0
    var truncatedDescriptions = 0
    var omittedSchemas = 0

    for ((index, tool) in serverTools.withIndex()) {
        if (out.size >= budget.maxTools) {
            dropped += serverTools.size - index
            break
        }
        if (tool.name.isBlank() || tool.name.length > budget.maxNameChars || !seenNames.add(tool.name)) {
            dropped++
            continue
        }
        var description = tool.description?.let { raw ->
            val bounded = truncateUtf8(raw, budget.maxDescriptionBytes)
            if (bounded.truncated) truncatedDescriptions++
            bounded.withTruncationMarker(budget.maxDescriptionBytes)
        }
        var inputSchema = tool.inputSchema
        val inputBytes = toolSchemaBytes(inputSchema)
        if (inputBytes > budget.maxSchemaBytes) {
            omittedSchemas++
            inputSchema = ToolSchema(properties = JsonObject(emptyMap()), required = emptyList())
            val note = "[input schema omitted: original_bytes=$inputBytes " +
                "limit_bytes=${budget.maxSchemaBytes}]"
            description = if (description.isNullOrBlank()) note else description + "\n" + note
        }
        var outputSchema = tool.outputSchema
        if (toolSchemaBytes(outputSchema) > budget.maxSchemaBytes) {
            omittedSchemas++
            outputSchema = null
        }
        out += tool.copy(
            inputSchema = inputSchema,
            description = description,
            outputSchema = outputSchema,
            title = tool.title?.take(budget.maxTitleChars),
        )
    }
    return SanitizedServerTools(
        tools = out,
        droppedCount = dropped,
        truncatedDescriptionCount = truncatedDescriptions,
        omittedSchemaCount = omittedSchemas,
    )
}

/**
 * Model-facing budget for a stored tool definition. Sync already bounds
 * newly discovered tools; this covers entries persisted before the budget
 * existed so an oversized description or schema cannot reach the model
 * tool list unbounded. Overflow is marked in the description.
 */
internal fun McpTool.withinModelBudget(): McpTool {
    var description = description?.let { raw ->
        truncateUtf8(raw, McpBudgets.MAX_TOOL_DESCRIPTION_BYTES)
            .withTruncationMarker(McpBudgets.MAX_TOOL_DESCRIPTION_BYTES)
    }
    var schema = inputSchema
    val schemaBytes = (schema as? InputSchema.Obj)?.let { jsonElementBytes(it.properties) } ?: 0L
    if (schemaBytes > McpBudgets.MAX_TOOL_SCHEMA_BYTES) {
        schema = InputSchema.Obj(properties = JsonObject(emptyMap()), required = emptyList())
        val note = "[input schema omitted: original_bytes=$schemaBytes " +
            "limit_bytes=${McpBudgets.MAX_TOOL_SCHEMA_BYTES}]"
        description = if (description.isNullOrBlank()) note else description + "\n" + note
    }
    return if (description == this.description && schema === inputSchema) {
        this
    } else {
        copy(description = description, inputSchema = schema)
    }
}

/**
 * Per-server concurrency gate for tool calls. At most [maxConcurrent]
 * calls run at once; further calls queue for up to [queueTimeoutMs] and
 * at most [maxQueued] may wait. A call that cannot start in time, or
 * arrives when the queue is full, gets the caller's explicit busy result
 * instead of being silently dropped or piling up without bound.
 */
internal class McpCallGate(
    val maxConcurrent: Int = McpBudgets.MAX_CONCURRENT_CALLS_PER_SERVER,
    val maxQueued: Int = McpBudgets.MAX_QUEUED_CALLS_PER_SERVER,
    val queueTimeoutMs: Long = McpBudgets.CALL_QUEUE_TIMEOUT_MS,
) {
    private val semaphore = Semaphore(maxConcurrent)
    private val queued = AtomicInteger(0)

    suspend fun <T> withPermit(onBusy: () -> T, block: suspend () -> T): T {
        if (!semaphore.tryAcquire()) {
            if (queued.incrementAndGet() > maxQueued) {
                queued.decrementAndGet()
                return onBusy()
            }
            val acquired = try {
                withTimeoutOrNull(queueTimeoutMs) {
                    semaphore.acquire()
                    true
                }
            } finally {
                queued.decrementAndGet()
            }
            if (acquired != true) return onBusy()
        }
        try {
            return block()
        } finally {
            semaphore.release()
        }
    }
}

/** Image block under the per-image and remaining-total budgets; returns block to remaining bytes. */
private fun boundedImageBlock(
    block: ImageContent,
    budget: McpResultBudget,
    remainingImageBytes: Long,
): Pair<ContentBlock, Long> {
    val base64Chars = block.data.length.toLong()
    val estimatedBytes = estimatedBase64DecodedBytes(base64Chars)
    return when {
        base64Chars > maxBase64Chars(budget.maxImageBytes) -> TextContent(
            "[image content omitted: base64_chars=$base64Chars exceeds " +
                "limit_bytes=${budget.maxImageBytes}; ask the server for a smaller image]"
        ) to remainingImageBytes
        estimatedBytes > remainingImageBytes -> TextContent(
            "[image content omitted: estimated_bytes=$estimatedBytes exceeds the " +
                "remaining result image budget of $remainingImageBytes bytes]"
        ) to remainingImageBytes
        else -> block to (remainingImageBytes - estimatedBytes)
    }
}

private fun embeddedResourcePlaceholder(resource: ResourceContents): String =
    when (resource) {
        is BlobResourceContents ->
            "[embedded resource omitted: uri=${resource.uri} " +
                "mime_type=${resource.mimeType ?: "unknown"} base64_chars=${resource.blob.length}]"
        else ->
            "[embedded resource omitted: uri=${resource.uri} " +
                "mime_type=${resource.mimeType ?: "unknown"}]"
    }

/** [value] unchanged within [limitBytes], else an explicit truncation marker object. */
private fun boundedJsonObject(value: JsonObject, limitBytes: Int): JsonObject {
    val bytes = jsonElementBytes(value)
    if (bytes <= limitBytes) return value
    return JsonObject(
        mapOf(
            "truncated" to JsonPrimitive(true),
            "original_bytes" to JsonPrimitive(bytes),
            "limit_bytes" to JsonPrimitive(limitBytes),
        )
    )
}
