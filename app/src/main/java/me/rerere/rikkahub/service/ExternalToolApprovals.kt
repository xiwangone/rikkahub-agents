package me.rerere.rikkahub.service

import java.security.MessageDigest
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * A tool-approval decision that arrived from outside the app UI (for example
 * the Web API). It takes effect only after the user confirms it in the app;
 * a plain rejection needs no confirmation and is applied directly.
 */
data class ExternalToolApprovalRequest(
    val id: String,
    val conversationId: Uuid,
    val toolCallId: String,
    val toolName: String,
    val scope: ChatService.ApprovalScope,
    val reason: String,
    val answer: String?,
    val source: String,
    val createdAtMs: Long,
    /**
     * Redacted summary of the pending call's actual arguments, captured
     * when the request was queued, so the confirmation dialog shows what
     * is being approved rather than only the tool name and scope.
     */
    val argumentsSummary: String = "",
    /** SHA-256 of the pending call's raw input at queue time; re-checked on confirm. */
    val inputDigest: String? = null,
)

/** Whether an external decision must be confirmed in the app before it applies. */
internal fun externalApprovalNeedsAppConfirmation(
    approved: Boolean,
    answer: String?,
): Boolean = approved || answer != null

/** SHA-256 hex of a pending call's raw input, binding a queued request to that call. */
internal fun externalApprovalInputDigest(toolInput: String): String =
    MessageDigest.getInstance("SHA-256").digest(toolInput.toByteArray())
        .joinToString("") { "%02x".format(it) }

private val SENSITIVE_ARGUMENT_KEY = Regex(
    "(?i)(password|passwd|secret|token|api[_-]?key|authorization|credential|" +
        "private[_-]?key|cookie|(^|_)auth($|_))",
)

private fun redactArgumentValue(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.mapValues { (key, value) ->
            if (SENSITIVE_ARGUMENT_KEY.containsMatchIn(key)) {
                JsonPrimitive("***")
            } else {
                redactArgumentValue(value)
            }
        },
    )
    is JsonArray -> JsonArray(element.take(20).map { redactArgumentValue(it) })
    is JsonPrimitive -> if (element.isString && element.content.length > 600) {
        JsonPrimitive(element.content.take(600) + "…(${element.content.length} chars)")
    } else {
        element
    }
    else -> element
}

/**
 * Display summary of a pending call's arguments: JSON with sensitive
 * field values masked and long values truncated, so two requests for
 * the same tool with different targets read differently in the dialog.
 */
internal fun externalApprovalArgumentsSummary(toolInput: String?): String {
    val raw = toolInput?.trim().orEmpty()
    if (raw.isEmpty()) return ""
    val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
        ?: return raw.take(600)
    return redactArgumentValue(parsed).toString().take(1600)
}

/**
 * In-memory queue of external approval requests awaiting in-app confirmation.
 * One entry per pending tool call; entries expire after [ttlMs] and the queue
 * is capped at [maxSize] with the oldest dropped first.
 */
class ExternalToolApprovalQueue(
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxSize: Int = DEFAULT_MAX_SIZE,
) {
    private val _pending = MutableStateFlow<List<ExternalToolApprovalRequest>>(emptyList())
    val pending: StateFlow<List<ExternalToolApprovalRequest>> = _pending.asStateFlow()

    fun submit(
        conversationId: Uuid,
        toolCallId: String,
        toolName: String,
        scope: ChatService.ApprovalScope,
        reason: String,
        answer: String?,
        source: String,
        toolInput: String? = null,
    ): ExternalToolApprovalRequest {
        val request = ExternalToolApprovalRequest(
            id = Uuid.random().toString(),
            conversationId = conversationId,
            toolCallId = toolCallId,
            toolName = toolName,
            scope = scope,
            reason = reason,
            answer = answer,
            source = source,
            createdAtMs = clock(),
            argumentsSummary = externalApprovalArgumentsSummary(toolInput),
            inputDigest = toolInput?.let { externalApprovalInputDigest(it) },
        )
        _pending.update { current ->
            val kept = live(current).filterNot {
                it.conversationId == conversationId && it.toolCallId == toolCallId
            }
            (kept + request).takeLast(maxSize)
        }
        return request
    }

    /** Removes and returns the request [id] if still queued and not expired. */
    fun take(id: String): ExternalToolApprovalRequest? {
        var taken: ExternalToolApprovalRequest? = null
        _pending.update { current ->
            val live = live(current)
            taken = live.firstOrNull { it.id == id }
            live.filterNot { it.id == id }
        }
        return taken
    }

    /** Drops the request [id] without applying it. */
    fun discard(id: String) {
        _pending.update { current -> live(current).filterNot { it.id == id } }
    }

    /** Drops expired requests. */
    fun pruneExpired() {
        _pending.update { live(it) }
    }

    private fun live(
        list: List<ExternalToolApprovalRequest>,
    ): List<ExternalToolApprovalRequest> {
        val now = clock()
        return list.filter { now - it.createdAtMs < ttlMs }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 10 * 60 * 1000L
        const val DEFAULT_MAX_SIZE: Int = 20
    }
}

/** Process-wide queue shared by external channels (Web API, Telegram) and the confirmation dialog. */
object ExternalToolApprovals {
    const val SOURCE_WEB_API: String = "Web API"
    const val SOURCE_TELEGRAM: String = "Telegram"

    val queue: ExternalToolApprovalQueue = ExternalToolApprovalQueue()
}
