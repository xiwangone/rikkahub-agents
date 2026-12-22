package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import java.io.File

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            messages.map { message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = filterIsInstance<UIMessagePart.Document>()
                        if (documents.isNotEmpty()) {
                            documents.forEach { document ->
                                val path = resolveWorkspacePath(document.url)
                                val pathAttr = path?.let { " path=\"$it\"" } ?: ""
                                val prompt = documentPrompt(
                                    document = document,
                                    workspacePath = path,
                                    inlineLimitChars = ctx.settings.displaySetting.attachmentInlineThreshold,
                                    hasReadableFileTool = ctx.hasReadableFileTool,
                                ) ?: """
                                  <UploadFile name="${document.fileName}"$pathAttr>
                                  ```
                                  ${readDocumentContent(document)}
                                  ```
                                  </UploadFile>
                                  """.trimMargin()
                                add(0, UIMessagePart.Text(prompt))
                            }
                        }
                        val images = filterIsInstance<UIMessagePart.Image>()
                        images.forEach { image ->
                            val path = resolveWorkspacePath(image.url) ?: return@forEach
                            val prompt = attachmentUsageReminder(path) + "\n" +
                                "<UploadFile name=\"${File(path).name}\" path=\"$path\" />"
                            add(0, UIMessagePart.Text(prompt))
                        }
                    }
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
     *
     * 退化保护取任务书的 ②+③ 组合：② 按本轮真实工具集 gate（默认阈值 8000 字符本身也偏保守，
     * 兼顾 ①）；③ 保留首尾摘要（见 [excerptOf]），模型至少知道文件大概是什么。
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
     * Plain-text attachments are read with a hard bound instead of `readText()` on the
     * whole file: a several-hundred-MB text attachment must not be loaded into memory
     * just to be excerpted or truncated afterwards.
     *
     * Returns the finished prompt for text documents, or null to fall back to
     * [readDocumentContent] (parser-backed mimes, missing files, read failures).
     * Reference mode only scans the file keeping head/tail excerpts; inline mode keeps
     * at most [MAX_INLINE_TEXT_CHARS] and marks truncation explicitly in the prompt.
     */
    private fun documentPrompt(
        document: UIMessagePart.Document,
        workspacePath: String?,
        inlineLimitChars: Int,
        hasReadableFileTool: Boolean,
    ): String? {
        if (isBinaryDocument(document)) {
            // Binary attachments (archives, packages, unknown types) are never
            // inlined as text. The copy lives in the app-private upload dir;
            // the assistant reads it with the app-side read_file tool at the
            // /upload path, so a remote workspace never needs the upload.
            val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            val sizeBytes = file?.takeIf { it.exists() && it.isFile }?.length()
            return binaryReferencePromptText(document, workspacePath, sizeBytes)
        }
        if (document.mime in PARSER_MIMES) {
            val content = readDocumentContent(document)
            return buildReferencePrompt(
                fileName = document.fileName,
                workspacePath = workspacePath,
                content = content,
                inlineLimitChars = inlineLimitChars,
                hasReadableFileTool = hasReadableFileTool,
            )
        }
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (!file.exists() || !file.isFile) return null
        val pathAttr = workspacePath?.let { " path=\"$it\"" } ?: ""
        return runCatching {
            if (hasReadableFileTool && workspacePath != null) {
                val scan = scanTextFile(file, probeChars = inlineLimitChars.coerceAtLeast(1))
                if (scan.totalChars > inlineLimitChars.coerceAtLeast(1)) {
                    referencePromptText(document.fileName, workspacePath, scan.excerpt())
                } else {
                    inlinePromptText(document.fileName, pathAttr, scan.fullText.orEmpty(), workspacePath)
                }
            } else {
                val bounded = readTextBounded(file, MAX_INLINE_TEXT_CHARS)
                val content = if (bounded.truncated) {
                    bounded.text + "\n[TRUNCATED: attachment exceeds $MAX_INLINE_TEXT_CHARS characters; " +
                        "only the first $MAX_INLINE_TEXT_CHARS are included]"
                } else {
                    bounded.text
                }
                inlinePromptText(document.fileName, pathAttr, content)
            }
        }.getOrNull()
    }

    internal val PARSER_MIMES = setOf(
        "application/pdf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/epub+zip",
    )

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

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

    private fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return runCatching {
            when (document.mime) {
                "application/pdf" -> parsePdfAsText(file)
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                "application/epub+zip" -> parseEpubAsText(file)
                else -> readTextBounded(file, MAX_INLINE_TEXT_CHARS).let { bounded ->
                    if (bounded.truncated) {
                        bounded.text + "\n[TRUNCATED: attachment exceeds $MAX_INLINE_TEXT_CHARS characters]"
                    } else {
                        bounded.text
                    }
                }
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }
}

/** Result of a bounded plain-text read: at most the requested chars are retained. */
internal data class BoundedText(val text: String, val truncated: Boolean)

internal fun readTextBounded(file: File, maxChars: Int): BoundedText {
    val out = StringBuilder(minOf(maxChars, 8192))
    var truncated = false
    file.bufferedReader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(8192)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            val remaining = maxChars - out.length
            if (read <= remaining) {
                out.append(buffer, 0, read)
                continue
            }
            if (remaining > 0) out.append(buffer, 0, remaining)
            truncated = true
            break
        }
    }
    return BoundedText(out.toString(), truncated)
}

/** Head/tail scan of a text file: full text only retained while within [probeChars]. */
internal data class TextScan(
    val totalChars: Long,
    val fullText: String?,
    val head: String,
    val tail: String,
) {
    fun excerpt(): String =
        if (totalChars <= EXCERPT_CHARS_PER_SIDE * 2L) fullText.orEmpty() else "$head\n...\n$tail"
}

internal fun scanTextFile(file: File, probeChars: Int): TextScan {
    // Retain enough to serve both the inline decision and a short-file excerpt.
    val retainChars = maxOf(probeChars, EXCERPT_CHARS_PER_SIDE * 2)
    val full = StringBuilder(minOf(retainChars, 8192))
    val head = StringBuilder(EXCERPT_CHARS_PER_SIDE)
    val tail = StringBuilder(EXCERPT_CHARS_PER_SIDE)
    var total = 0L
    file.bufferedReader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(8192)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            total += read
            if (full.length < retainChars) {
                full.append(buffer, 0, minOf(read, retainChars - full.length))
            }
            if (head.length < EXCERPT_CHARS_PER_SIDE) {
                head.append(buffer, 0, minOf(read, EXCERPT_CHARS_PER_SIDE - head.length))
            }
            tail.append(buffer, 0, read)
            if (tail.length > EXCERPT_CHARS_PER_SIDE) {
                tail.delete(0, tail.length - EXCERPT_CHARS_PER_SIDE)
            }
        }
    }
    return TextScan(
        totalChars = total,
        fullText = if (total <= retainChars) full.toString() else null,
        head = head.toString(),
        tail = tail.toString(),
    )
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

/**
 * Text-like documents keep the inline/reference text path; everything else
 * (archives, packages, unknown binary) is reference-only.
 */
internal fun isBinaryDocument(document: UIMessagePart.Document): Boolean {
    val mime = document.mime.lowercase()
    if (mime in DocumentAsPromptTransformer.PARSER_MIMES) return false
    if (mime.startsWith("text/")) return false
    if (mime in TEXT_LIKE_MIMES) return false
    val extension = document.fileName.substringAfterLast('.', "").lowercase()
    return extension !in TEXT_LIKE_EXTENSIONS
}

private val TEXT_LIKE_MIMES = setOf(
    "application/json",
    "application/javascript",
    "application/xml",
    "application/x-yaml",
    "application/yaml",
    "application/toml",
    "application/x-sh",
)

private val TEXT_LIKE_EXTENSIONS = setOf(
    "txt", "md", "markdown", "mdx", "csv", "json", "xml", "html", "htm", "css",
    "js", "jsx", "mjs", "cjs", "ts", "tsx", "py", "rb", "lua", "sql", "java",
    "kt", "kts", "go", "rs", "c", "h", "cpp", "cc", "hpp", "cs", "php", "swift",
    "dart", "sh", "bash", "zsh", "fish", "bat", "cmd", "ps1", "toml", "ini",
    "env", "yaml", "yml", "properties", "gradle", "proto", "graphql", "gql",
    "patch", "diff", "vue", "svelte", "log",
)
