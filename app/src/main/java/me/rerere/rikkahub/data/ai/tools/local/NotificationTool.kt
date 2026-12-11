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
            ?: (System.currentTimeMillis() / 1000).toInt()

        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "permission_denied", message = "notification permission not granted", hint = "Grant the required permission or choose a different target.").toString()
                )
            )
        }

        ensureChannel(context)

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
                put("id", id)
            }
        } catch (_: SecurityException) {
            ToolErrors.envelopeFor(error = "permission_denied", message = "notification permission not granted", hint = "Grant the required permission or choose a different target.")
        }
        streamer.streamIfHeadless(invocationContext, "PostNotification: ${title.take(50)}")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
