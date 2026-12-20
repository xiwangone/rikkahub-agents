package me.rerere.rikkahub.data.ai

import android.content.Context
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.SecretMasker
import org.koin.java.KoinJavaComponent.getKoin
import java.io.File
import java.io.IOException

/**
 * 工具输出后处理：超长截断（全文落盘、预览回上下文）与敏感信息掩码。
 *
 * 落盘目录经 context 注入；掩码用的 vault 保持经 Koin 获取。
 */
private const val TAG = "ToolOutputProcessor"

// 搜索结果的体积由用户设置的结果数决定，且结果列表 UI 与引用跳转都依赖完整的 JSON 结构，不参与截断
private val TOOLS_WITHOUT_OUTPUT_TRUNCATION = setOf("search_web")

internal class ToolOutputProcessor(
    private val context: Context,
) {

    fun maybeTruncateToolOutput(
        toolCallId: String,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
        maxChars: Int,
        digestKeywords: List<String>? = null,
        toolName: String? = null,
    ): List<UIMessagePart> {
        if (toolName in TOOLS_WITHOUT_OUTPUT_TRUNCATION) return output

        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val totalChars = textParts.sumOf { it.text.length }

        if (totalChars <= maxChars) return output

        AppLog.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output ($totalChars chars, digest=${digestKeywords != null})")

        val fullText = textParts.joinToString("\n") { it.text }
        val digestMode = digestKeywords != null
        val preview =
            fullText.take(
                if (digestMode) TOOL_OUTPUT_DIGEST_PREVIEW_CHARS else TOOL_OUTPUT_PREVIEW_CHARS,
            )

        // toolCallId 来自模型输出，直接拼文件名可能含 ../ 写出目录；只保留安全字符
        val safeId = toolCallId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(64).ifBlank { "tool" }
        val fileName = "$safeId.txt"
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS)
        val outputFile = File(outputDir, fileName)
        // 无 shell 时全文无法落盘给模型二次读取：仍截断（不让超长输出全量进上下文），
        // 摘要里如实说明全文不可用。
        val writeError = if (!hasShellAccess) {
            IOException("No shell access; full output is not saved")
        } else try {
            if (!outputDir.exists() && !outputDir.mkdirs()) {
                throw IOException("Could not create tool output directory")
            }
            outputFile.writeText(fullText)
            null
        } catch (error: IOException) {
            error
        } catch (error: SecurityException) {
            error
        }

        val summary = buildString {
            appendLine("[Tool output truncated: $totalChars characters total]")
            appendLine("Do not re-run the tool for the full text; read the saved file instead.")
            if (writeError == null) {
                appendLine("Full output saved to: /tool_outputs/$fileName (App-private path: read it with the App file tool, NOT via a remote workspace shell).")
                appendLine("Read it: read_file(path=\"/tool_outputs/$fileName\") — page with start_line/end_line or max_bytes.")
                appendLine("Search it: read_file line windows; shell grep works only in a local sandbox that mounts /tool_outputs.")
            } else {
                appendLine("CACHE_WRITE_FAILED (${writeError::class.simpleName}); full output is unavailable, showing preview only.")
            }
            // 关键行预览：省一次「落盘后再 grep」的往返（错误行 + 末尾若干行 + 总行数）。
            // JSON 中转义的换行先展开，再用于摘要行统计。
            val logical = fullText.replace("\\n", "\n").replace("\\r", "")
            val lines = logical.split('\n')
            val keywords = digestKeywords?.takeIf { it.isNotEmpty() } ?: TOOL_OUTPUT_DIGEST_DEFAULT_KEYWORDS
            val hitLimit = if (digestMode) TOOL_OUTPUT_DIGEST_MAX_HITS else 5
            val errorLines = lines.withIndex()
                .filter { (_, line) -> keywords.any { keyword -> line.contains(keyword, ignoreCase = true) } }
                .take(hitLimit)
            appendLine(
                "Total lines: ${lines.size}" +
                    if (errorLines.isEmpty()) "" else " · error-like: ${errorLines.size}",
            )
            errorLines.forEach { (index, line) -> appendLine("  ! line ${index + 1}: ${line.take(160)}") }
            val tail = lines.takeLast(5).filter { it.isNotBlank() }
            if (tail.isNotEmpty()) {
                appendLine("  … last ${tail.size} non-blank line(s):")
                tail.forEach { appendLine("  | ${it.take(160)}") }
            }
            appendLine()
        }

        return applyTruncationPreview(output, preview, summary)
    }

    suspend fun maskToolOutput(parts: List<UIMessagePart>): List<UIMessagePart> {
        val vaultRepo = runCatching { getKoin().get<CredentialVaultRepository>() }.getOrNull()
            ?: return parts
        try {
            SecretMasker.refresh(vaultRepo)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // 掩码规则刷不出来时不能拿过期/空白的表继续输出：凭证明文会直接进模型上下文。
            // 失败要可见（抛给调用方按工具失败处理），而不是静默降级为原样输出。
            AppLog.e(TAG, "SecretMasker refresh failed; refusing to emit unmasked tool output", failure)
            throw failure
        }
        return parts.map { part ->
            if (part is UIMessagePart.Text) {
                UIMessagePart.Text(
                    text = SecretMasker.mask(part.text),
                    metadata = part.metadata, // 保留 metadata（如 DiffMetadata 存 diff 供 UI 渲染红绿）
                )
            } else {
                part
            }
        }
    }
}

/** Put a single preview prefix on the first text part while preserving original part order and metadata. */
internal fun applyTruncationPreview(
    output: List<UIMessagePart>,
    preview: String,
    summary: String,
): List<UIMessagePart> {
    val lastTextIndex = output.indexOfLast { it is UIMessagePart.Text }
    var cursor = 0
    var firstText = true
    return output.mapIndexed { index, part ->
        if (part !is UIMessagePart.Text) {
            part
        } else {
            val start = cursor
            val end = (start + part.text.length).coerceAtMost(preview.length)
            val slice = if (start < preview.length) preview.substring(start, end) else ""
            cursor += part.text.length
            // maybeTruncateToolOutput flattens text with exactly one newline separator.
            if (index != lastTextIndex) cursor += 1
            val prefix = if (firstText) summary.also { firstText = false } else ""
            part.copy(text = prefix + slice)
        }
    }
}

// 工具输出硬上限已统一到设置值（settings.toolOutputMaxChars，默认 8K / 范围 1–32K），
// 不再写死 32K（曾与 diff_files 的 40K 矛盾）。
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
// 摘要模式（助手级名单命中时）：预览更小、关键词命中的行更多 —— 规则化"摘要"，
// 目标是「够用的骨架 + 可检索的全文落盘」，而不是把整段塞回上下文。
private const val TOOL_OUTPUT_DIGEST_PREVIEW_CHARS = 1200
private const val TOOL_OUTPUT_DIGEST_MAX_HITS = 20
