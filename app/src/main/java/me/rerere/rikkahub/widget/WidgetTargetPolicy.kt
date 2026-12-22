package me.rerere.rikkahub.widget

import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import me.rerere.rikkahub.utils.resolveInitialChatStack
import kotlin.uuid.Uuid

/** A candidate is safe only when it is a valid ID and the repository confirms it still exists. */
internal fun recentConversationTarget(rawId: String?, exists: Boolean): String? =
    rawId?.takeIf { exists && Uuid.parseOrNull(it) != null }

/** Resolves startup chat routes while keeping preference reads lazy for restored and IM stacks. */
internal fun resolveInitialRouteChatIds(
    restoredChatIds: List<String>?,
    imModeOnStart: Boolean,
    deepLinkConversationId: String?,
    createNewOnStart: () -> Boolean,
    lastConversationId: () -> String?,
    widgetConversationId: () -> String?,
    newId: () -> String,
): List<String> = when {
    restoredChatIds != null -> restoredChatIds
    imModeOnStart -> listOfNotNull(
        deepLinkConversationId?.takeIf { Uuid.parseOrNull(it) != null },
    )
    else -> resolveInitialChatStack(
        deepLinkConversationId = deepLinkConversationId,
        createNewOnStart = createNewOnStart(),
        lastConversationId = lastConversationId(),
        newId = newId,
        widgetConversationId = widgetConversationId(),
    )
}

internal data class WidgetDictationRequest(val conversationId: String, val sequence: Long)

/** Tracks singleTop widget dictation intents and exposes observable request state to the chat UI. */
internal class WidgetDictationRequestTracker {
    private val requestState = mutableStateOf<WidgetDictationRequest?>(null)
    val request: WidgetDictationRequest? get() = requestState.value
    private var sequence = 0L

    fun capture(intent: Intent, validConversationId: (String?) -> String?) {
        if (!intent.getBooleanExtra(WidgetActionActivity.EXTRA_START_DICTATION, false)) return
        val conversationId = validConversationId(intent.getStringExtra("conversationId"))
        if (conversationId != null) {
            sequence += 1
            requestState.value = WidgetDictationRequest(conversationId, sequence)
        }
        intent.removeExtra(WidgetActionActivity.EXTRA_START_DICTATION)
    }

    fun consume(sequence: Long) {
        if (request?.sequence == sequence) requestState.value = null
    }
}
