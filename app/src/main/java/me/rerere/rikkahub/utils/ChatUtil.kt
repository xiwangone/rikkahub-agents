package me.rerere.rikkahub.utils

import android.content.Context
import android.net.Uri
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.Navigator
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "ChatUtil"

fun navigateToChatPage(
    navigator: Navigator,
    chatId: Uuid = Uuid.random(),
    initText: String? = null,
    initFiles: List<Uri> = emptyList(),
    nodeId: Uuid? = null,
    assistantId: Uuid? = null,
    temporary: Boolean = false,
) {
    AppLog.i(TAG, "navigateToChatPage: navigate to $chatId")
    val screen =
        Screen.Chat(
            id = chatId.toString(),
            text = initText,
            files = initFiles.map { it.toString() },
            nodeId = nodeId?.toString(),
            assistantId = assistantId?.toString(),
            temporary = temporary,
        )
    if (temporary) {
        // Temporary chats stack on top of the current chat so closing one
        // returns to the conversation it was opened from.
        navigator.pushTemporaryChat(screen)
    } else {
        navigator.navigateToChat(screen)
    }
}

fun Context.copyMessageToClipboard(message: UIMessage) {
    this.writeClipboardText(message.toText())
}

private val ALLOWED_MIME_TYPES =
    setOf(
        "application/json",
        "application/javascript",
        "application/pdf",
        "application/msword",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.ms-excel",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.ms-powerpoint",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/epub+zip",
    )

/**
 * Whether a picked file may be attached as a document. Known document MIME
 * types and any text MIME type pass without reading the file; everything else
 * is decided by content via [isTextContent], so a text file is accepted
 * whatever its extension (`.dat`, `.eml`, `.agc`, ...) and binary content is
 * rejected even with a text-like name. The callback is only invoked when the
 * MIME type alone cannot decide.
 */
fun isAllowedFileType(
    mime: String,
    isTextContent: () -> Boolean,
): Boolean {
    val normalized = mime.substringBefore(';').trim().lowercase()
    if (normalized in ALLOWED_MIME_TYPES || normalized.startsWith("text/")) return true
    return isTextContent()
}
