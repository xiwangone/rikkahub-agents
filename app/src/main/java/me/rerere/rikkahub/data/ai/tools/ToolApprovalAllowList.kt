package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory "Allow for this chat" allow-list. Holds (conversationId, toolName) entries
 * granted by the user clicking "Allow for this chat" on a tool-approval prompt. Resets on:
 *   - /new in Telegram (handleResetCommand calls clearChat)
 *   - Starting a fresh in-app chat (ChatService can call clearChat on new conversation)
 *   - App process restart (this object is process-local)
 *
 * Persistent "Always Allow" grants live in [ToolApprovalPreferences] (DataStore-backed) and
 * are queried separately so the user can revoke them from Settings without losing per-chat
 * grants.
 */
object ToolApprovalAllowList {

    private val perChat = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val _grantsFlow = MutableStateFlow<Set<String>>(emptySet())

    /** Live snapshot of every chat-scope grant key, for the risk status entry. */
    val grantsFlow: StateFlow<Set<String>> = _grantsFlow.asStateFlow()

    private fun publish() {
        _grantsFlow.value = perChat.keys.toSet()
    }

    private fun key(conversationId: Uuid, toolName: String, target: String? = null): String =
        if (target.isNullOrBlank()) {
            "${conversationId}::${toolName}"
        } else {
            "${conversationId}::${toolName}::@${ApprovalTarget.sanitize(target)}"
        }

    /**
     * True iff "Allow for this chat" has been granted for [toolName] in [conversationId].
     * 带 [target] 时只认同目标的授权（防多工作区 / 多主机串台）；无目标的旧授权
     * （非远程工具、回退路径）仍匹配任意目标，保持既有行为。
     * [requirePostTaint] 为 true 时（仅用于 NO_ALWAYS_ALLOW 高敏工具），
     * 若本会话抓过外部网页且授权早于该污染标记，则要求重新确认一次。
     */
    fun isAllowedForChat(
        conversationId: Uuid,
        toolName: String,
        target: String? = null,
        requirePostTaint: Boolean = false,
    ): Boolean {
        val unscopedSeq = perChat[key(conversationId, toolName)]
        val scopedSeq = if (!target.isNullOrBlank()) {
            perChat[key(conversationId, toolName, target)]
        } else {
            null
        }
        val grantedSeq = when {
            unscopedSeq != null && scopedSeq != null -> maxOf(unscopedSeq, scopedSeq)
            unscopedSeq != null -> unscopedSeq
            scopedSeq != null -> scopedSeq
            else -> return false
        }
        if (requirePostTaint) {
            val taintedSeq = ExternalWebTaint.taintedSeq(conversationId)
            if (taintedSeq != null && grantedSeq <= taintedSeq) return false
        }
        return true
    }

    /** Record an "Allow for this chat" grant, optionally scoped to one [target]. */
    fun grantForChat(conversationId: Uuid, toolName: String, target: String? = null) {
        perChat[key(conversationId, toolName, target)] = ExternalWebTaint.nextSeq()
        publish()
    }

    /** Drop every per-chat grant for the given conversation. Used by /new and the fresh-
     *  chat reset path so a new conversation starts with a clean slate. */
    fun clearChat(conversationId: Uuid) {
        val prefix = "${conversationId}::"
        perChat.keys.removeIf { it.startsWith(prefix) }
        ExternalWebTaint.clearChat(conversationId)
        publish()
    }

    /** Drop every chat-scope grant across all conversations. Backs the risk
     *  status entry's turn-all-off action. */
    fun clearAll() {
        perChat.clear()
        ExternalWebTaint.clearAll()
        publish()
    }

    /** Revoke a single (conversation, tool) grant — without blowing away the rest of the
     *  conversation's allow-list. Used by the in-chat "revoke" affordance so the user can
     *  back out of an accidental "Allow for this chat" tap on a destructive tool without
     *  having to start a new conversation and lose context. */
    fun revokeForChat(conversationId: Uuid, toolName: String, target: String? = null) {
        perChat.remove(key(conversationId, toolName, target))
        publish()
    }

    /** One active grant row for the top-bar list: tool plus optional target scope. */
    data class Grant(val toolName: String, val target: String?)

    /** Structured snapshot of every grant for [conversationId], sorted for display. */
    fun listGrantsForChat(conversationId: Uuid): List<Grant> {
        val prefix = "${conversationId}::"
        return perChat.keys.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
            .map { rest ->
                val sep = rest.indexOf("::@")
                if (sep < 0) {
                    Grant(rest, null)
                } else {
                    Grant(rest.substring(0, sep), rest.substring(sep + 3))
                }
            }
            .sortedWith(compareBy({ it.toolName }, { it.target.orEmpty() }))
            .toList()
    }

    /** Snapshot of every grant for [conversationId]. Used by the "what have I allowed?"
     *  UI surface so it can render one row per active grant + a revoke button. */
    fun listForChat(conversationId: Uuid): List<String> {
        val prefix = "${conversationId}::"
        return perChat.keys.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
            .sorted()
            .toList()
    }
}
