package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

fun toastTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "show_toast",
    description = """
        Show a brief toast popup over whatever is currently on screen.
        Use sparingly — toasts are intrusive and only useful for short, momentary feedback.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The text to display in the toast")
                })
                put("long", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Use long duration toast (default false)")
                })
            },
            required = listOf("text")
        )
    },
    needsApproval = { true },
    execute = {
        wakeScreenIfNeeded(context)
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val text = params.optString("text")
            ?: error("text is required")
        val long = params.optBoolean("long") ?: false
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                context,
                text,
                if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
        val payload = buildJsonObject { put("success", true) }
        streamer.streamIfHeadless(invocationContext, "ShowToast: ${text.take(50)}")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
