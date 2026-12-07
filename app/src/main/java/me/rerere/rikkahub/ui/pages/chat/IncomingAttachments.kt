package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.isAllowedFileType

/**
 * 分享/附件入口成功落盘后的一条待组装附件：本地副本地址 + 来源 mime + 显示名。
 * 三者一一对应——调用方组装时必须按成功顺序对齐，不能拿原列表下标去取 mime，
 * 否则复制失败导致下标错位时会把后一个附件判成前一个的类型。
 */
data class IncomingAttachment(
    val localUrl: String,
    val mimeType: String?,
    val displayName: String,
)

/**
 * 分享带进来的附件处理结果：成功组装的部件 + 类型不支持而未组装的文件名。
 * [unsupportedUrls] 是这些未组装附件已落盘的本地副本地址（与 [unsupportedNames] 一一对应），
 * 没有消息会引用它们，调用方必须删掉，否则变成孤儿文件。
 */
data class IncomingPartsResult(
    val parts: List<UIMessagePart>,
    val unsupportedNames: List<String>,
    val unsupportedUrls: List<String> = emptyList(),
)

/** 分享带进来的附件一次性通知：复制失败 / 类型不支持的文件名，由 ChatPage 消费后清空。 */
data class IncomingFilesNotice(
    val failedNames: List<String>,
    val unsupportedNames: List<String>,
)

/**
 * 把落盘成功的附件映射为消息部件。
 *
 * 图片/视频/音频按 mime 前缀进对应部件；其余走文件选择器同口径
 * [isAllowedFileType] 判定：允许的进 Document，不允许的只记名不组装——
 * 调用方负责向用户提示，不能静默丢掉。
 */
fun buildIncomingParts(attachments: List<IncomingAttachment>): IncomingPartsResult {
    val parts = mutableListOf<UIMessagePart>()
    val unsupported = mutableListOf<String>()
    val unsupportedUrls = mutableListOf<String>()
    attachments.forEach { attachment ->
        val type = attachment.mimeType
        when {
            type?.startsWith("image/") == true ->
                parts.add(UIMessagePart.Image(url = attachment.localUrl))

            type?.startsWith("video/") == true ->
                parts.add(UIMessagePart.Video(url = attachment.localUrl))

            type?.startsWith("audio/") == true ->
                parts.add(UIMessagePart.Audio(url = attachment.localUrl))

            isAllowedFileType(attachment.displayName, type ?: "application/octet-stream") ->
                parts.add(
                    UIMessagePart.Document(
                        url = attachment.localUrl,
                        fileName = attachment.displayName,
                        mime = type ?: "application/octet-stream",
                    )
                )

            else -> {
                unsupported.add(attachment.displayName)
                unsupportedUrls.add(attachment.localUrl)
            }
        }
    }
    return IncomingPartsResult(parts = parts, unsupportedNames = unsupported, unsupportedUrls = unsupportedUrls)
}
