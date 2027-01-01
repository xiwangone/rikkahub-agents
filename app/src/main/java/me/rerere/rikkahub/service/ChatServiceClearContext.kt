package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.ai.GenerationRunTracker
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.ChatDraft
import kotlin.uuid.Uuid

private const val CLEAR_CONTEXT_TAG = "ChatService"

/** Keeps clear-context coordination outside ChatService while preserving its lock order. */
internal suspend fun ChatService.clearConversationContextImpl(conversationId: Uuid) {
    val sendLock = sendLockFor(conversationId)
    synchronized(sendLock) {
        if (!clearingConversations.add(conversationId)) return
    }
    try {
        auxJobs.cancelAllAndJoin(conversationId)
        GenerationRunTracker.markCancelled(conversationId.toString(), "context_clear")
        sessions[conversationId]?.cancelJobs().orEmpty().forEach { it.join() }
        runCatching { cancelBackendGenerationIfNeeded(conversationId) }
            .onFailure {
                if (it is CancellationException) throw it
                AppLog.w(CLEAR_CONTEXT_TAG, "clearConversationContext: backend cancel failed for $conversationId", it)
            }

        // Hydration must finish before taking sessionMutex. The init gate is released
        // before sessionMutex acquisition, avoiding reverse lock order with stop/edit paths.
        ensureHydrated(conversationId)
        val session = getOrCreateSession(conversationId)
        session.initMutex.withLock { session.markInitialized() }
        mutexFor(conversationId).withLock {
            val current = getConversationFlow(conversationId).value
            val cleared = current.copy(
                messageNodes = emptyList(),
                chatSuggestions = emptyList(),
                updateAt = java.time.Instant.now(),
                preview = "",
                skippedNodeCount = 0,
            )
            writeMutexFor(conversationId).withLock {
                conversationRepo.clearConversationContext(cleared)
            }

            session.state.value = cleared
            session.markInitialized()
            messageQueues[conversationId]?.clear()
            runCatching {
                draftStore.discard(
                    conversationId,
                    current = ChatDraft(),
                )
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.w(CLEAR_CONTEXT_TAG, "clearConversationContext: draft cleanup failed for $conversationId", it)
            }
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.clear(conversationId)
            me.rerere.rikkahub.data.ai.tools.ToolSurfaceSession.clear(conversationId.toString())
            me.rerere.rikkahub.data.vault.VaultExportCleanup.clearAll()
            clearErrorsForConversation(conversationId)
        }
    } finally {
        synchronized(sendLock) { clearingConversations.remove(conversationId) }
    }
}
