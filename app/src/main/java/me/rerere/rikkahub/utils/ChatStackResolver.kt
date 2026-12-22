package me.rerere.rikkahub.utils

import kotlin.uuid.Uuid

/**
 * Resolves the ordered conversation ids for RouteActivity's initial chat back stack.
 *
 * Pure decision logic extracted out of `RouteActivity.AppRoutes()` so it can be unit-tested
 * without Android. When a notification (e.g. a cron job's "generation done" notification)
 * cold-starts the app with a `conversationId` deep link, the deep-linked conversation is pushed
 * on top of the normal default/home conversation - mirroring `RouteActivity.onNewIntent`'s push
 * semantics - so Back returns to a normal home chat instead of exiting the app. When there is no
 * widget target or deep link, this falls back to the existing `create_new_conversation_on_start` /
 * `lastConversationId` default behavior. A widget target is intentionally the only chat entry on a
 * cold start, avoiding an extra empty default conversation underneath it.
 *
 * @param deepLinkConversationId the `conversationId` launch intent extra, if any.
 *   External input: only a well-formed id is honoured, anything else is dropped
 *   (an arbitrary string would crash `Uuid.parse` when the chat entry composes).
 * @param createNewOnStart the `create_new_conversation_on_start` preference.
 * @param lastConversationId the persisted `lastConversationId` preference, if any.
 * @param newId generates a fresh conversation id (e.g. `Uuid.random().toString()`).
 * @param widgetConversationId trusted internal widget target; valid IDs replace the default entry.
 * @return the conversation ids for the initial back stack, in order (bottom to top).
 */
fun resolveInitialChatStack(
    deepLinkConversationId: String?,
    createNewOnStart: Boolean,
    lastConversationId: String?,
    newId: () -> String,
    widgetConversationId: String? = null,
): List<String> {
    val widgetId = widgetConversationId?.takeIf { Uuid.parseOrNull(it) != null }
    if (widgetId != null) return listOf(widgetId)

    val defaultId = if (createNewOnStart) newId() else lastConversationId ?: newId()
    val deepLinkId = deepLinkConversationId?.takeIf { Uuid.parseOrNull(it) != null }
    return if (deepLinkId != null && deepLinkId != defaultId) {
        listOf(defaultId, deepLinkId)
    } else {
        listOf(defaultId)
    }
}
