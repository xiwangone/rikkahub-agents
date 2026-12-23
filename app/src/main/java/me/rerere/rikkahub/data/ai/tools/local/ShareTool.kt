package me.rerere.rikkahub.data.ai.tools.local

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext

/**
 * 出站分享正文上限：Intent extra 走 Binder 事务（约 1MB 上限且与其它事务共享），
 * 超限时明确报错而不是静默截断用户要分享的内容。
 */
internal const val SHARE_MAX_TEXT_CHARS = 100_000
internal const val SHARE_MAX_SUBJECT_CHARS = 1_000

/** Returns an error message when the share payload exceeds the size budget. */
internal fun validateShareSize(text: String?, url: String?, subject: String?): String? {
    val combinedLength = (text?.length ?: 0) + (url?.length ?: 0) +
        if (text != null && url != null) 1 else 0
    return when {
        combinedLength > SHARE_MAX_TEXT_CHARS ->
            "share text is $combinedLength characters; max is $SHARE_MAX_TEXT_CHARS"
        (subject?.length ?: 0) > SHARE_MAX_SUBJECT_CHARS ->
            "share subject is ${subject?.length} characters; max is $SHARE_MAX_SUBJECT_CHARS"
        else -> null
    }
}

fun shareTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "share",
    description = """
        Open the system share sheet so the user can send text or a URL to another app
        (messages, email, etc.). At least one of text or url must be provided.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "Text content to share")
                })
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "URL to share")
                })
                put("subject", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional subject (e.g., for email)")
                })
            }
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val text = params.optString("text")?.takeIf { s -> s.isNotEmpty() }
        val url = params.optString("url")?.takeIf { s -> s.isNotEmpty() }
        val subject = params.optString("subject")

        if (text == null && url == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = "provide at least one of text or url", hint = "Check the parameter values and retry with corrected arguments.").toString()
                )
            )
        }

        validateShareSize(text, url, subject)?.let { message ->
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "content_too_large",
                        message = message,
                        hint = "Shorten the text or share it as a file instead.",
                    ).toString()
                )
            )
        }

        val combined = listOfNotNull(text, url).joinToString("\n")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, combined)
            if (!subject.isNullOrEmpty()) {
                putExtra(Intent.EXTRA_SUBJECT, subject)
            }
        }
        val chooser = Intent.createChooser(intent, null)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launchFailure = runCatching { context.startActivity(chooser) }.exceptionOrNull()
        if (launchFailure != null) {
            if (launchFailure !is ActivityNotFoundException &&
                launchFailure !is SecurityException
            ) {
                throw launchFailure
            }
            val e = launchFailure
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "share_launch_failed",
                        message = "could not open the system share sheet: " +
                            (e.message ?: e::class.simpleName),
                        hint = "The share sheet was not shown; nothing was sent.",
                    ).toString()
                )
            )
        }

        val payload = buildJsonObject {
            put("success", true)
            put("status", "chooser_opened")
        }
        val shareLabel = combined.take(50)
        streamer.streamIfHeadless(invocationContext, "Share: $shareLabel")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
