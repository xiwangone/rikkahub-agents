package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.DOCUMENT_PARSER_MIMES
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.DocumentSnapshotResult
import me.rerere.rikkahub.data.files.DocumentTextSnapshot
import me.rerere.rikkahub.data.files.documentShortId
import java.io.File

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        val reader = DocumentReader(ctx.context.cacheDir)
        return withContext(Dispatchers.IO) {
            messages.map { message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = filterIsInstance<UIMessagePart.Document>()
                        documents.forEach { document ->
                            val path = resolveWorkspacePath(document.url)
                            val prompt = documentPrompt(
                                document = document,
                                workspacePath = path,
                                inlineLimitChars = ctx.settings.displaySetting.attachmentInlineThreshold,
                                hasReadableFileTool = ctx.hasReadableFileTool,
                                canReadDocuments = ctx.canReadDocuments,
                                reader = reader,
                            )
                            add(0, UIMessagePart.Text(prompt))
                        }
                        val images = filterIsInstance<UIMessagePart.Image>()
                        images.forEach { image ->
                            val path = resolveWorkspacePath(image.url) ?: return@forEach
                            val prompt = attachmentUsageReminder(path) + "\n" +
                                "<UploadFile name=\"${File(path).name}\" path=\"$path\" />"
                            add(0, UIMessagePart.Text(prompt))
                        }
                    },
                )
            }
        }
    }

    /**
     * 大附件的**引用式**呈现：正文长度超过 [inlineLimitChars] 且本轮确实能按 path 读文件时，
     * 不再内联正文，只给 `name` + `path` + 首尾摘要 + 一行取用指令（对齐图片 part 的写法）。
     *
     * 返回 null = 不满足引用条件，调用方按原样整篇内联。以下三种情况**必须**保持内联，
     * 否则模型既拿不到正文、也没有任何工具能把正文取回来：
     *  - 阈值内的小附件（零行为变化）；
     *  - 本轮没有可读取文件的工作区工具（纯聊天 provider / 工作区未就绪）；
     *  - `path` 解析不出来（不在 filesDir/upload 下，模型无从按路径读取）。
     */
    internal fun buildReferencePrompt(
        fileName: String,
        workspacePath: String?,
        content: String,
        inlineLimitChars: Int,
        hasReadableFileTool: Boolean,
    ): String? {
        if (!hasReadableFileTool || workspacePath == null) return null
        if (content.length <= inlineLimitChars.coerceAtLeast(1)) return null
        return referencePromptText(fileName, workspacePath, excerptOf(content))
    }

    /**
     * Attachment prompt assembly. Content sniffing decides text versus binary,
     * parser formats come from the cached extraction, and a long document is
     * reduced to a preview only when this turn really carries a tool that can
     * read the rest back (`read_document`, or a file tool plus a usable path).
     * Otherwise the text stays inline, bounded with an explicit truncation
     * marker instead of being loaded whole.
     */
    private fun documentPrompt(
        document: UIMessagePart.Document,
        workspacePath: String?,
        inlineLimitChars: Int,
        hasReadableFileTool: Boolean,
        canReadDocuments: Boolean,
        reader: DocumentReader,
    ): String {
        val limit = inlineLimitChars.coerceAtLeast(1)
        val canReference = canReadDocuments || (hasReadableFileTool && workspacePath != null)
        val retainChars = if (canReference) limit else MAX_INLINE_TEXT_CHARS
        return when (val result = reader.snapshot(document, retainChars)) {
            DocumentSnapshotResult.Binary -> {
                val file = runCatching { document.url.toUri().toFile() }.getOrNull()
                val sizeBytes = file?.takeIf { it.exists() && it.isFile }?.length()
                binaryReferencePromptText(document, workspacePath, sizeBytes)
            }
            is DocumentSnapshotResult.Unreadable -> inlinePromptText(
                fileName = document.fileName,
                pathAttr = workspacePath?.let { " path=\"$it\"" } ?: "",
                content = result.reason,
                workspacePath = workspacePath,
            )
            is DocumentSnapshotResult.Text -> textPrompt(
                document = document,
                workspacePath = workspacePath,
                snapshot = result.snapshot,
                inlineLimitChars = limit,
                hasReadableFileTool = hasReadableFileTool,
                canReadDocuments = canReadDocuments,
            )
        }
    }

    private fun textPrompt(
        document: UIMessagePart.Document,
        workspacePath: String?,
        snapshot: DocumentTextSnapshot,
        inlineLimitChars: Int,
        hasReadableFileTool: Boolean,
        canReadDocuments: Boolean,
    ): String {
        val pathAttr = workspacePath?.let { " path=\"$it\"" } ?: ""
        return when {
            snapshot.totalChars <= inlineLimitChars -> inlinePromptText(
                fileName = document.fileName,
                pathAttr = pathAttr,
                content = snapshot.fullText.orEmpty(),
                workspacePath = workspacePath,
            )
            canReadDocuments -> documentReferencePromptText(document, workspacePath, snapshot)
            hasReadableFileTool && workspacePath != null -> referencePromptText(
                fileName = document.fileName,
                workspacePath = workspacePath,
                excerpt = snapshot.excerpt,
            )
            else -> {
                val content = if (snapshot.totalChars > MAX_INLINE_TEXT_CHARS) {
                    snapshot.retainedText +
                        "\n[TRUNCATED: attachment exceeds $MAX_INLINE_TEXT_CHARS characters; " +
                        "only the first $MAX_INLINE_TEXT_CHARS are included]"
                } else {
                    snapshot.retainedText
                }
                inlinePromptText(
                    fileName = document.fileName,
                    pathAttr = pathAttr,
                    content = content,
                    workspacePath = workspacePath,
                )
            }
        }
    }

    internal val PARSER_MIMES: Set<String> = DOCUMENT_PARSER_MIMES

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(url: String): String? {
        val file = runCatching { url.toUri().toFile() }.getOrNull() ?: return null
        return resolveWorkspacePathForFile(file)
    }

    // 纯函数, 不依赖 android.net.Uri, 以便单元测试覆盖 upload 目录网关判断
    internal fun resolveWorkspacePathForFile(file: File): String? {
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }
}

/**
 * 首尾摘要：单边上限 [EXCERPT_CHARS_PER_SIDE] 字符，总长有界（≤ 2×M+省略号）；
 * 头尾相接（正文 ≤ 2M）时给全量、不插省略号。只为让模型知道「文件大致是什么」，
 * 不是正文替代品。
 */
internal fun excerptOf(content: String): String =
    if (content.length <= EXCERPT_CHARS_PER_SIDE * 2) {
        // 不超两侧之和：头与尾已覆盖全文，直接给原文；此处拼接会把重叠中段重复一遍。
        content
    } else {
        val head = content.take(EXCERPT_CHARS_PER_SIDE)
        val tail = content.takeLast(EXCERPT_CHARS_PER_SIDE)
        "$head\n...\n$tail"
    }

// 引用式摘要单边字符数上限。
internal const val EXCERPT_CHARS_PER_SIDE = 1_000

// 无引用式退路时纯文本内联的硬上限：超限显式截断标记，不整份读入内存。
internal const val MAX_INLINE_TEXT_CHARS = 1_000_000

private fun inlinePromptText(
    fileName: String,
    pathAttr: String,
    content: String,
    workspacePath: String? = null,
): String = attachmentUsageReminder(workspacePath) + "\n" + """
    <UploadFile name="$fileName"$pathAttr>
    ```
    $content
    ```
    </UploadFile>
    """.trimMargin()

/**
 * Shared usage reminder injected with every uploaded/shared attachment
 * (document or image, inlined or reference-only): the copy lives in the
 * app-private upload directory and is read with the app-side file tools at
 * its /upload path. A remote workspace never needs the file uploaded.
 * This is the single injection point; do not add per-surface copies.
 */
internal fun attachmentUsageReminder(workspacePath: String?): String =
    "Attachment stored in the app-private upload directory" +
        (workspacePath?.let { " at path `$it`" } ?: "") +
        ". When you need the file itself (full content, binary data, or to " +
        "process it), read it with the app-side file tools (read_file / " +
        "list_files / delete_file) using that /upload path; do not upload it " +
        "to a remote workspace."

private fun referencePromptText(fileName: String, workspacePath: String, excerpt: String): String =
    buildString {
        append(
            "This uploaded file is too large to inline, so its content is NOT included below. " +
                "Read it with the app-side read_file tool at path `$workspacePath` " +
                "(the copy stays in the app-private upload directory; a remote " +
                "workspace does not need it uploaded), or with workspace_read_file " +
                "when the bound workspace is local.\n",
        )
        append("<UploadFile name=\"$fileName\" path=\"$workspacePath\">\n")
        append("```\n")
        append(excerpt)
        append("\n")
        append("```\n")
        append("</UploadFile>")
    }

/**
 * Long-document preview paired with the `read_document` tool: stable id,
 * total size, head/tail excerpt, and the exact call shape for paging/search.
 */
internal fun documentReferencePromptText(
    document: UIMessagePart.Document,
    workspacePath: String?,
    snapshot: DocumentTextSnapshot,
): String = buildString {
    val pathAttr = workspacePath?.let { " path=\"$it\"" } ?: ""
    val pagesAttr = snapshot.pageCount?.let { " pages=\"$it\"" } ?: ""
    append(
        "This uploaded document is too large to inline, so only a preview is included below. " +
            "Read the rest with the read_document tool using file_id=\"${document.documentShortId}\" " +
            "(pass offset to page through it, or query to search it). " +
            "The copy stays in the app-private upload directory" +
            (workspacePath?.let { " at path `$it`" } ?: "") +
            "; do not upload it to a remote workspace.\n",
    )
    append(
        "<UploadFile id=\"${document.documentShortId}\" name=\"${document.fileName}\"" +
            "$pathAttr chars=\"${snapshot.totalChars}\"$pagesAttr>\n",
    )
    append("```\n")
    append(snapshot.excerpt)
    append("\n")
    append("```\n")
    append("</UploadFile>")
}

/**
 * Reference-only prompt for a binary attachment: name, mime, size and the
 * app-private /upload path, with the read instruction. Content is never
 * inlined; the assistant reads the private copy with read_file on demand.
 */
internal fun binaryReferencePromptText(
    document: UIMessagePart.Document,
    workspacePath: String?,
    sizeBytes: Long?,
): String = buildString {
    val pathAttr = workspacePath?.let { " path=\"$it\"" } ?: ""
    val sizeAttr = sizeBytes?.let { " size_bytes=\"$it\"" } ?: ""
    append(
        "This binary attachment is stored in the app-private upload directory and its " +
            "content is NOT included below. Read it with the app-side read_file tool" +
            (workspacePath?.let { " at path `$it`" } ?: "") +
            " whenever you need its contents; do not upload it to a remote workspace.\n",
    )
    append("<UploadFile name=\"${document.fileName}\" mime=\"${document.mime}\"$pathAttr$sizeAttr />")
}
