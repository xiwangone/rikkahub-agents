package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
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
)

/** Whether an external decision must be confirmed in the app before it applies. */
internal fun externalApprovalNeedsAppConfirmation(
    approved: Boolean,
    answer: String?,
): Boolean = approved || answer != null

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
