package me.rerere.rikkahub.ui.hooks

import android.net.Uri
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft
import kotlin.uuid.Uuid

class ChatInputState {
    val textContent = TextFieldState()
    var messageContent by mutableStateOf(listOf<UIMessagePart>())
    var editingMessage by mutableStateOf<Uuid?>(null)

    /** 要引用回复的文字，显示在输入框上方；[getContents] 时作为 Markdown 引用块拼在正文前面 */
    var quote by mutableStateOf<String?>(null)
        private set

    /** 聊天页输入框的焦点 */
    val focusRequester = FocusRequester()
    private var editingParts by mutableStateOf<List<UIMessagePart>?>(null)
    private var editingAttachmentUrls: Set<String> = emptySet()

    fun clearInput() {
        textContent.setTextAndPlaceCursorAtEnd("")
        messageContent = emptyList()
        quote = null
        editingMessage = null
        editingParts = null
        editingAttachmentUrls = emptySet()
    }

    fun isEditing() = editingMessage != null

    fun quoteText(text: String) {
        quote = text.trim().ifEmpty { null }
    }

    fun clearQuote() {
        quote = null
    }

    /** 退出编辑，保留输入的文字和新加的附件；原消息的附件仍归原消息 */
    fun exitEditing() {
        val original = editingParts.orEmpty()
        messageContent = messageContent.filter { it !in original }
        editingMessage = null
        editingParts = null
        editingAttachmentUrls = emptySet()
    }

    fun toDraft(): ChatDraft = ChatDraft(
        text = textContent.text.toString(),
        parts = messageContent,
        editingMessageId = editingMessage,
        editingParts = editingParts.takeIf { editingMessage != null },
        editingReasoning = null,
        quote = quote,
    )

    fun restoreDraft(draft: ChatDraft) {
        textContent.setTextAndPlaceCursorAtEnd(draft.text)
        messageContent = draft.parts
        quote = draft.quote
        editingMessage = draft.editingMessageId
        editingParts = draft.editingParts
        editingAttachmentUrls = draft.editingParts.orEmpty().mapNotNull { it.attachmentUrlOrNull() }.toSet()
    }

    fun setMessageText(text: String) {
        textContent.setTextAndPlaceCursorAtEnd(text)
    }

    fun appendText(content: String) {
        textContent.setTextAndPlaceCursorAtEnd(textContent.text.toString() + content)
    }

    fun setContents(contents: List<UIMessagePart>) {
        val lastTextIndex = contents.indexOfLast { it is UIMessagePart.Text }
        val text =
            if (lastTextIndex >= 0) {
                (contents[lastTextIndex] as UIMessagePart.Text).text
            } else {
                ""
            }
        textContent.setTextAndPlaceCursorAtEnd(text)
        quote = null
        messageContent = contents.filter { it !is UIMessagePart.Text }
        editingParts = contents
        editingAttachmentUrls = contents.mapNotNull { it.attachmentUrlOrNull() }.toSet()
    }

    fun getContents(): List<UIMessagePart> {
        // 只有引用、没写别的内容不算一条消息
        val quoteBlock = quote?.takeUnless { isEmpty() }?.toMarkdownQuote()
        val text = listOfNotNull(quoteBlock, textContent.text.toString().ifBlank { null }).joinToString("\n\n")
        if (isEditing()) {
            val originalParts = editingParts
            if (originalParts != null) {
                val editedTextIndex = originalParts.indexOfLast { it is UIMessagePart.Text }
                val remainingAttachments = messageContent.toMutableList()
                val merged = mutableListOf<UIMessagePart>()

                originalParts.forEachIndexed { index, part ->
                    when {
                        index == editedTextIndex -> {
                            if (text.isNotBlank()) {
                                merged.add(UIMessagePart.Text(text))
                            }
                        }

                        part is UIMessagePart.Text -> {
                            if (part.text.isNotBlank()) {
                                merged.add(part)
                            }
                        }

                        else -> {
                            val currentIndex = remainingAttachments.indexOf(part)
                            if (currentIndex >= 0) {
                                merged.add(remainingAttachments.removeAt(currentIndex))
                            }
                        }
                    }
                }
                if (editedTextIndex < 0 && text.isNotBlank()) {
                    merged.add(0, UIMessagePart.Text(text))
                }
                // Newly added attachments are appended in insertion order.
                merged.addAll(remainingAttachments)
                return merged
            }
            return if (text.isBlank()) messageContent else listOf(UIMessagePart.Text(text)) + messageContent
        }
        return if (text.isBlank()) messageContent else listOf(UIMessagePart.Text(text)) + messageContent
    }

    fun isEmpty(): Boolean {
        return textContent.text.isBlank() && messageContent.isEmpty()
    }

    fun addImages(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Image(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addVideos(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Video(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addAudios(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Audio(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addFiles(uris: List<UIMessagePart.Document>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach {
            newMessage.add(it)
        }
        messageContent = newMessage
    }

    /**
     * 仅删除当前输入组件临时新增的本地文件。
     * 编辑历史消息时，原有附件不在这里删除，由会话层统一做差异清理。
     */
    fun shouldDeleteFileOnRemove(part: UIMessagePart): Boolean {
        val url = part.attachmentUrlOrNull() ?: return false
        if (!url.startsWith("file:")) return false
        return !isEditing() || url !in editingAttachmentUrls
    }

    private fun String.toMarkdownQuote(): String =
        lines().joinToString("\n") { if (it.isBlank()) ">" else "> $it" }

    private fun UIMessagePart.attachmentUrlOrNull(): String? =
        when (this) {
            is UIMessagePart.Image -> this.url
            is UIMessagePart.Video -> this.url
            is UIMessagePart.Audio -> this.url
            is UIMessagePart.Document -> this.url
            else -> null
        }
}
