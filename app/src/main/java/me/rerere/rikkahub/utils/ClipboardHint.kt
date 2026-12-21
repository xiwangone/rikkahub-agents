package me.rerere.rikkahub.utils

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri

/** 剪贴板提示的候选内容。只在内存里持有，不落盘、不上传。 */
sealed interface ClipboardHintContent {
    data class Text(val text: String) : ClipboardHintContent
    data class Image(val uri: Uri) : ClipboardHintContent
}

internal fun classifyClipboardText(text: String?): String? {
    val trimmed = text?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val isLink = trimmed.startsWith("http://") || trimmed.startsWith("https://")
    return trimmed.takeIf { isLink || it.length >= CLIPBOARD_HINT_MIN_LENGTH }
}

internal const val CLIPBOARD_HINT_MIN_LENGTH = 80

/**
 * 读取剪贴板候选：图片 URI 优先，其次链接/长文本。
 * 富文本走 ClipData 的文本表示（与输入框现有粘贴处理一致，只取纯文本）；
 * 不读取文件内容，图片只拿 URI 交给现有附件通道。
 */
fun Context.readClipboardHint(): ClipboardHintContent? {
    val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return null
    val clip = manager.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    val item = clip.getItemAt(0) ?: return null
    val mimeTypes = clip.description?.let { description ->
        (0 until description.mimeTypeCount).map { description.getMimeType(it) }
    }.orEmpty()
    val uri = item.uri
    if (uri != null && mimeTypes.any { it.startsWith("image/") }) {
        return ClipboardHintContent.Image(uri)
    }
    if (mimeTypes.any { it == ClipDescription.MIMETYPE_TEXT_HTML }) {
        val markdown = item.htmlText?.let { htmlToMarkdown(it) }
        classifyClipboardText(markdown)?.let { return ClipboardHintContent.Text(it) }
    }
    if (mimeTypes.any { it == ClipDescription.MIMETYPE_TEXT_PLAIN }) {
        val text = item.coerceToText(this)?.toString()
        return classifyClipboardText(text)?.let { ClipboardHintContent.Text(it) }
    }
    return null
}

/** 剪贴板里的 HTML 富文本表示；没有则 null。粘贴转换 Markdown 时用。 */
fun Context.readClipboardHtml(): String? {
    val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return null
    val clip = manager.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0)?.htmlText?.takeIf { it.isNotBlank() }
}
