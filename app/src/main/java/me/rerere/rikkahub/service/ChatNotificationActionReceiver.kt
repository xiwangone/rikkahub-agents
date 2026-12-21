package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.log.AppLog
import org.koin.java.KoinJavaComponent
import kotlin.uuid.Uuid

/**
 * 通知栏动作入口：审批按钮与完成通知的快捷回复。
 * 接收器不导出，动作只能由本应用发出的通知触发。
 */
class ChatNotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val conversationId = intent.getStringExtra(EXTRA_CONVERSATION_ID)
            ?.let { Uuid.parseOrNull(it) } ?: return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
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
                val text = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return
                chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)))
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
        const val KEY_REPLY = "reply_text"
    }
}
