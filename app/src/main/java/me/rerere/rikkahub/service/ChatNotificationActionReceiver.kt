package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.security.AppLockManager
import me.rerere.rikkahub.RouteActivity
import org.koin.java.KoinJavaComponent
import kotlin.uuid.Uuid

private fun encodeApprovalSegment(value: String): String =
    java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

/**
 * Unique Intent data for one notification approval action. PendingIntent
 * identity ignores extras, so conversation + tool call + action must live
 * in the data (part of Intent filter equality); otherwise a later call in
 * the same conversation reusing the token with FLAG_UPDATE_CURRENT could
 * retarget an earlier notification action to the new call.
 */
internal fun notificationApprovalData(
    conversationId: String,
    toolCallId: String,
    action: String,
): String = "rikkahub://tool-approval/" +
    "${encodeApprovalSegment(conversationId)}/" +
    "${encodeApprovalSegment(toolCallId)}/" +
    encodeApprovalSegment(action)

/** True when [data] is exactly the approval data for this conversation, call and action. */
internal fun notificationApprovalDataMatches(
    data: String?,
    conversationId: String,
    toolCallId: String,
    action: String?,
): Boolean = action != null &&
    data == notificationApprovalData(conversationId, toolCallId, action)

internal enum class NotificationActionLockDecision { Execute, RequireUnlock }

internal fun notificationActionLockDecision(isLockedNow: Boolean): NotificationActionLockDecision =
    if (isLockedNow) NotificationActionLockDecision.RequireUnlock
    else NotificationActionLockDecision.Execute

/** One quick-reply typed while the app was locked, waiting for unlock to be sent. */
internal data class PendingNotificationReply(
    val conversationId: String,
    val text: String,
    val notificationId: Int,
)

/**
 * In-memory handoff for quick replies typed while locked. The RemoteInput
 * text only exists in the broadcast intent, so it is extracted before the
 * lock check and stashed here under a one-time token; the unlock flow
 * consumes the token and sends exactly once. Re-stashing the identical
 * reply (duplicate broadcast) returns the existing token instead of
 * queueing a second send. Bounded: the oldest entry is evicted past the cap.
 */
internal class NotificationReplyHandoffStore(
    private val tokenProvider: () -> String = { Uuid.random().toString() },
) {
    private val lock = Any()
    private val pending = LinkedHashMap<String, PendingNotificationReply>()

    fun stash(reply: PendingNotificationReply): String = synchronized(lock) {
        pending.entries.firstOrNull { it.value == reply }?.let { return@synchronized it.key }
        while (pending.size >= MAX_PENDING_REPLIES) {
            pending.remove(pending.keys.first())
        }
        val token = tokenProvider()
        pending[token] = reply
        token
    }

    /** Remove and return the reply for [token]; a second consume returns null. */
    fun consume(token: String?): PendingNotificationReply? {
        if (token.isNullOrBlank()) return null
        return synchronized(lock) { pending.remove(token) }
    }

    internal fun pendingCount(): Int = synchronized(lock) { pending.size }

    private companion object {
        const val MAX_PENDING_REPLIES = 8
    }
}

/** Process-wide handoff shared by the receiver and the unlock flow. */
internal object NotificationReplyHandoff {
    private val store = NotificationReplyHandoffStore()

    fun stash(reply: PendingNotificationReply): String = store.stash(reply)

    fun consume(token: String?): PendingNotificationReply? = store.consume(token)
}

/**
 * 通知栏动作入口：审批按钮与完成通知的快捷回复。
 * 接收器不导出，动作只能由本应用发出的通知触发。
 */
class ChatNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.let { Uuid.parseOrNull(it) } ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        // Extract the quick-reply text before the lock check: it only exists
        // in this broadcast, so checking the lock first would discard what
        // the user already typed.
        val replyText = if (intent.action == ACTION_REPLY) {
            RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val appLockManager = runCatching {
            KoinJavaComponent.getKoin().get<AppLockManager>()
        }.getOrElse {
            AppLog.w(TAG, "app lock manager unavailable for notification action", it)
            return
        }
        if (notificationActionLockDecision(appLockManager.isLockedNow()) ==
            NotificationActionLockDecision.RequireUnlock
        ) {
            // A typed reply is stashed under a one-time token and replayed by
            // the unlock flow; approval actions keep the notification so they
            // can be retried after auth.
            val replyToken = replyText?.let { text ->
                NotificationReplyHandoff.stash(
                    PendingNotificationReply(
                        conversationId = conversationId.toString(),
                        text = text,
                        notificationId = notificationId,
                    ),
                )
            }
            context.startActivity(
                Intent(context, RouteActivity::class.java).apply {
                    putExtra(EXTRA_CONVERSATION_ID, conversationId.toString())
                    if (replyToken != null) putExtra(EXTRA_PENDING_REPLY_TOKEN, replyToken)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            return
        }
        val chatService = runCatching {
            KoinJavaComponent.getKoin().get<ChatService>()
        }.getOrElse {
            AppLog.w(TAG, "chat service unavailable for notification action", it)
            return
        }
        when (intent.action) {
            ACTION_APPROVE_ONCE, ACTION_APPROVE_CHAT, ACTION_DENY -> {
                val toolCallId = intent.getStringExtra(EXTRA_TOOL_CALL_ID)
                    ?.takeIf { it.isNotBlank() } ?: return
                // The data URI is the action's identity; extras that do
                // not match it mean the token was retargeted, so refuse.
                if (!notificationApprovalDataMatches(
                        intent.data?.toString(),
                        conversationId.toString(),
                        toolCallId,
                        intent.action,
                    )
                ) {
                    AppLog.w(TAG, "notification approval data mismatch; ignoring action")
                    return
                }
                chatService.handleToolApproval(
                    conversationId = conversationId,
                    toolCallId = toolCallId,
                    approved = intent.action != ACTION_DENY,
                    scope = if (intent.action == ACTION_APPROVE_CHAT) {
                        ChatService.ApprovalScope.ChatScope
                    } else {
                        ChatService.ApprovalScope.Once
                    },
                    toolName = intent.getStringExtra(EXTRA_TOOL_NAME),
                )
            }
            ACTION_REPLY -> {
                val text = replyText ?: return
                chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)), origin = ConversationOrigin.APP)
            }
            else -> return
        }
        if (notificationId != 0) {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }

    companion object {
        private const val TAG = "ChatNotificationAction"
        const val ACTION_APPROVE_ONCE = "me.rerere.rikkahub.action.NOTIF_APPROVE_ONCE"
        const val ACTION_APPROVE_CHAT = "me.rerere.rikkahub.action.NOTIF_APPROVE_CHAT"
        const val ACTION_DENY = "me.rerere.rikkahub.action.NOTIF_DENY"
        const val ACTION_REPLY = "me.rerere.rikkahub.action.NOTIF_REPLY"
        const val EXTRA_CONVERSATION_ID = "conversationId"
        const val EXTRA_NOTIFICATION_ID = "notificationId"
        const val EXTRA_TOOL_CALL_ID = "toolCallId"
        const val EXTRA_TOOL_NAME = "toolName"
        const val EXTRA_PENDING_REPLY_TOKEN = "pendingReplyToken"
        const val KEY_REPLY = "reply_text"
    }
}
