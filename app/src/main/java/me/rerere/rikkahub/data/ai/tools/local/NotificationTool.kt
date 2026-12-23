package me.rerere.rikkahub.data.ai.tools.local

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

private const val CHANNEL_ID = "rikkahub_ai_tool"
private const val CHANNEL_NAME = "AI tool notifications"

/**
 * 默认通知 ID 生成器：进程内单调递增，同一秒内的多次调用不重号；
 * 显式传入的 ID 不走这里，保留「同 ID 更新」的语义。
 */
internal class AutoNotificationIdGenerator(seed: Int) {
    private val counter = java.util.concurrent.atomic.AtomicInteger(seed)

    fun next(): Int {
        while (true) {
            val value = counter.incrementAndGet()
            if (value > 0) return value
            // 溢出回绕后从 1 重新开始，避免 0 与负数。
            counter.compareAndSet(value, 0)
        }
    }
}

private val autoNotificationIds = AutoNotificationIdGenerator(
    (System.currentTimeMillis() and 0x3fff_ffffL).toInt()
)

/** 渠道被用户单独关闭（importance=NONE）时 notify() 静默无效果。 */
internal fun isNotificationChannelBlocked(importance: Int?): Boolean =
    importance == NotificationManager.IMPORTANCE_NONE

private fun ensureChannel(context: Context) {
    val channel = NotificationChannelCompat.Builder(
        CHANNEL_ID,
        NotificationManager.IMPORTANCE_DEFAULT
    )
        .setName(CHANNEL_NAME)
        .build()
    NotificationManagerCompat.from(context).createNotificationChannel(channel)
}

fun notificationTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "post_notification",
    description = """
        Post an Android notification on behalf of the user.
        Use sparingly — notifications are intrusive.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Notification title")
                })
                put("body", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional notification body text")
                })
                put("id", buildJsonObject {
                    put("type", "integer")
                    put("description", "Optional notification id; defaults to a fresh auto-generated id")
                })
            },
            required = listOf("title")
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val title = params.optString("title")
            ?: error("title is required")
        val body = params.optString("body")
        val idParam = params.optInt("id")
        val id = idParam?.coerceIn(0, Int.MAX_VALUE)
            ?: autoNotificationIds.next()

        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "permission_denied", message = "notification permission not granted", hint = "Grant the required permission or choose a different target.").toString()
                )
            )
        }

        ensureChannel(context)

        // 应用级开关开着时用户仍可单独关闭本渠道，此时 notify() 不显示任何东西，
        // 不能报成功。已存在的渠道不会被 createNotificationChannel 重置 importance。
        val channelImportance = manager.getNotificationChannel(CHANNEL_ID)?.importance
        if (isNotificationChannelBlocked(channelImportance)) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "channel_blocked",
                        message = "notification channel '$CHANNEL_ID' is turned off by the user",
                        hint = "Ask the user to re-enable the '$CHANNEL_NAME' channel in system notification settings for this app.",
                        extra = ToolErrors.extraOf("channel_id" to CHANNEL_ID),
                    ).toString()
                )
            )
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
            .setAutoCancel(true)
        if (body != null) {
            builder.setContentText(body)
        }

        val payload = try {
            manager.notify(id, builder.build())
            buildJsonObject {
                put("success", true)
                put("status", "submitted")
                put("id", id)
            }
        } catch (_: SecurityException) {
            ToolErrors.envelopeFor(error = "permission_denied", message = "notification permission not granted", hint = "Grant the required permission or choose a different target.")
        }
        streamer.streamIfHeadless(invocationContext, "PostNotification: ${title.take(50)}")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
