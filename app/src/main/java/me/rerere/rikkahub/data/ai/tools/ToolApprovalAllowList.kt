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

    private val perChat: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    private val _grantsFlow = MutableStateFlow<Set<String>>(emptySet())

    /** Live snapshot of every chat-scope grant key, for the risk status entry. */
    val grantsFlow: StateFlow<Set<String>> = _grantsFlow.asStateFlow()

    private fun publish() {
        _grantsFlow.value = perChat.toSet()
    }

    private fun key(conversationId: Uuid, toolName: String) = "${conversationId}::${toolName}"

    /** True iff "Allow for this chat" has been granted for [toolName] in [conversationId]. */
    fun isAllowedForChat(conversationId: Uuid, toolName: String): Boolean =
        perChat.contains(key(conversationId, toolName))

    /** Record an "Allow for this chat" grant. */
    fun grantForChat(conversationId: Uuid, toolName: String) {
        perChat.add(key(conversationId, toolName))
        publish()
    }

    /** Drop every per-chat grant for the given conversation. Used by /new and the fresh-
     *  chat reset path so a new conversation starts with a clean slate. */
    fun clearChat(conversationId: Uuid) {
        val prefix = "${conversationId}::"
        perChat.removeIf { it.startsWith(prefix) }
        publish()
    }

    /** Drop every chat-scope grant across all conversations. Backs the risk
     *  status entry's turn-all-off action. */
    fun clearAll() {
        perChat.clear()
        publish()
    }

    /** Revoke a single (conversation, tool) grant — without blowing away the rest of the
     *  conversation's allow-list. Used by the in-chat "revoke" affordance so the user can
     *  back out of an accidental "Allow for this chat" tap on a destructive tool without
     *  having to start a new conversation and lose context. */
    fun revokeForChat(conversationId: Uuid, toolName: String) {
        perChat.remove(key(conversationId, toolName))
        publish()
    }

    /** Snapshot of every grant for [conversationId]. Used by the "what have I allowed?"
     *  UI surface so it can render one row per active grant + a revoke button. */
    fun listForChat(conversationId: Uuid): List<String> {
        val prefix = "${conversationId}::"
        return perChat.asSequence()
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
            .sorted()
            .toList()
    }
}
