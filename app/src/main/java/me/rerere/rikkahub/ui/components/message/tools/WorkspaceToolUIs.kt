
package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.metadataAs
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.highlight.CodeHighlightText
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.FileEdit
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Note01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.DiffAddedColor
import me.rerere.rikkahub.ui.components.richtext.DiffRemovedColor
import me.rerere.rikkahub.ui.components.richtext.DiffView
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.ui.components.richtext.parseDiffStats
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import androidx.compose.foundation.layout.heightIn

/** 多区绑定时标题前显示目标工作区 label，审批时一眼看清打到哪台机器。 */
internal fun workspaceTitlePrefix(context: ToolUIContext): String =
    context.arguments.getStringContent("workspace")?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { "[$it] " } ?: ""

/**
 * 工作空间编辑文件: 摘要显示增删统计与精简 diff, 详情为完整 diff view
 */
object EditFileToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_LINES = 10

    override val toolName: String = "workspace_edit_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileEdit

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.GREEN

    @Composable
    override fun title(context: ToolUIContext): String {
        val path = context.arguments.getStringContent("path")
        return if (path !=
            null
        ) {
            workspaceTitlePrefix(context) + stringResource(R.string.tool_ui_edit_file, path)
        } else {
            workspaceTitlePrefix(context) + stringResource(R.string.tool_ui_edit_file_default)
        }
    }

    /**
     * 执行后读取输出部件 metadata 中的全文件 diff;
     * 未执行 (如等待审批) 时基于入参的 old_text/new_text 片段生成预览 diff
     */
    private fun diffOf(context: ToolUIContext): String? {
        if (context.tool.isExecuted) {
            return context.tool.output
                .firstOrNull()
                ?.metadataAs<DiffMetadata>()
                ?.diff
        }
        val path = context.arguments.getStringContent("path") ?: return null
        val oldText = context.arguments.getStringContent("old_text") ?: return null
        val newText = context.arguments.getStringContent("new_text") ?: return null
        return generateUnifiedDiff(oldText, newText, path)
    }

    /** diff 里的新增行（去掉行首 `+`）—— 纯新增场景当正文用。 */
    private fun addedLinesOf(diff: String): String =
        me.rerere.rikkahub.utils.diffAddedLines(diff).joinToString("\n")

    override fun hasSummary(context: ToolUIContext): Boolean = diffOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val diff = remember(context) { diffOf(context) } ?: return
        val stats = remember(diff) { parseDiffStats(diff) }
        // 纯新增（插入/追加，没有删除行）：全绿 diff 没信息量 → 直接渲染新增内容（带语言高亮），
        // 与写文件渲染器同款；有改动的才画 diff。
        if (stats.deletions == 0) {
            val added = remember(diff) { addedLinesOf(diff) }
            if (added.isNotBlank()) {
                FileContentSummary(
                    text = added,
                    path = context.arguments.getStringContent("path"),
                    loading = context.loading,
                )
                return
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "+${stats.additions}",
                style = MaterialTheme.typography.labelSmall,
                color = DiffAddedColor,
            )
            Text(
                text = "-${stats.deletions}",
                style = MaterialTheme.typography.labelSmall,
                color = DiffRemovedColor,
            )
        }
        DiffView(
            diff = diff,
            modifier = Modifier.fillMaxWidth(),
            maxLines = SUMMARY_MAX_LINES,
            showFileHeader = false,
        )
    }

    @Composable
    override fun Preview(
        context: ToolUIContext,
        onDismissRequest: () -> Unit,
    ) {
        val diff = remember(context) { diffOf(context) }
        if (diff == null) {
            DefaultToolPreview(context = context)
            return
        }
        val stats = remember(diff) { parseDiffStats(diff) }
        Column(
            modifier =
                Modifier
                    .heightIn(max = 480.dp)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = context.arguments.getStringContent("path") ?: toolName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "+${stats.additions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = DiffAddedColor,
                )
                Text(
                    text = "-${stats.deletions}",
                    style = MaterialTheme.typography.labelMedium,
                    color = DiffRemovedColor,
                )
            }
            // 详情页正文：优先用结果正文；结果里没有正文（部分编辑调用只有 diff）时退回收到的 diff 新增行。
            // 否则「纯新增」分支会 DiffView 跳过 + body 为空 → 详情页整片空白
            val body =
                remember(context, diff) {
                    context.content.getStringContent("text") ?: addedLinesOf(diff)
                }.takeIf { !it.isNullOrBlank() }
            // 有删除行才画 diff（纯新增的全绿 diff 没信息量）；正文也没有时至少把 diff 给出来
            if (stats.deletions > 0 || body == null) {
                DiffView(
                    diff = diff,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (body != null) {
                HighlightCodeBlock(
                    code = body,
                    language = languageOf(context.arguments.getStringContent("path")),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * 工作空间读取文件: 摘要显示内容首部预览, 详情为带语法高亮的完整内容
 */
object ReadFileToolUI : ToolUIRenderer {
    override val toolName: String = "workspace_read_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileView

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.GREEN

    @Composable
    override fun title(context: ToolUIContext): String {
        val path = context.arguments.getStringContent("path")
        return if (path !=
            null
        ) {
            workspaceTitlePrefix(context) + stringResource(R.string.tool_ui_read_file, path)
        } else {
            workspaceTitlePrefix(context) + stringResource(R.string.tool_ui_read_file_default)
        }
    }

    /** 已执行时从输出 JSON 读取文件内容 */
    private fun textOf(context: ToolUIContext): String? = context.content.getStringContent("text")

    override fun hasSummary(context: ToolUIContext): Boolean = textOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val text = remember(context) { textOf(context) } ?: return
        FileContentSummary(
            text = text,
            path = context.arguments.getStringContent("path"),
            loading = context.loading,
        )
    }

    @Composable
    override fun Preview(
        context: ToolUIContext,
        onDismissRequest: () -> Unit,
    ) {
        val text = remember(context) { textOf(context) }
        if (text == null) {
            DefaultToolPreview(context = context)
            return
        }
        FileContentPreview(path = context.arguments.getStringContent("path"), code = text)
    }
}

/**
 * 工作空间写入文件: 内容取自入参 (未执行也可预览), 摘要为内容首部, 详情为完整内容
 */
/** 写入类工具共用的标题：入参里都有 path */
@Composable
private fun writeLikeTitle(context: ToolUIContext): String {
    val path = context.arguments.getStringContent("path")
    return workspaceTitlePrefix(context) + if (path != null) {
        stringResource(R.string.tool_ui_write_file, path)
    } else {
        stringResource(R.string.tool_ui_write_file_default)
    }
}

object WriteFileToolUI : ToolUIRenderer {
    private const val SUMMARY_MAX_LINES = 10

    override val toolName: String = "workspace_write_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileAdd

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.GREEN

    @Composable
    override fun title(context: ToolUIContext): String = writeLikeTitle(context)

    private fun textOf(context: ToolUIContext): String? = context.arguments.getStringContent("text")

    /**
     * 写入产生的改动 diff（工具执行时读旧内容生成）：新建文件全绿、覆盖写显示红绿。
     * 存 metadata，不随工具结果发给模型、不占上下文。
     */
    private fun diffOf(context: ToolUIContext): String? =
        context.tool.output.firstOrNull()?.metadataAs<DiffMetadata>()?.diff?.takeIf { it.isNotBlank() }

    override fun hasSummary(context: ToolUIContext): Boolean =
        diffOf(context) != null || textOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val diff = remember(context) { diffOf(context) }
        // 纯新增（无删除行，如新建文件 / 追加）时全绿 diff 没有信息量 → 走内容渲染（下方 FileContentSummary 分支）
        if (diff != null && parseDiffStats(diff).deletions > 0) {
            val stats = remember(diff) { parseDiffStats(diff) }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "+${stats.additions}",
                        style = MaterialTheme.typography.labelSmall,
                        color = DiffAddedColor,
                    )
                    Text(
                        text = "-${stats.deletions}",
                        style = MaterialTheme.typography.labelSmall,
                        color = DiffRemovedColor,
                    )
                }
                DiffView(
                    diff = diff,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = SUMMARY_MAX_LINES,
                    showFileHeader = false,
                )
            }
            return
        }
        val text = remember(context) { textOf(context) } ?: return
        FileContentSummary(
            text = text,
            path = context.arguments.getStringContent("path"),
            loading = context.loading,
        )
    }

    @Composable
    override fun Preview(
        context: ToolUIContext,
        onDismissRequest: () -> Unit,
    ) {
        val diff = remember(context) { diffOf(context) }
        if (diff != null) {
            val stats = remember(diff) { parseDiffStats(diff) }
            Column(
                modifier =
                    Modifier
                        .heightIn(max = 480.dp)
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = context.arguments.getStringContent("path") ?: toolName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "+${stats.additions}",
                        style = MaterialTheme.typography.labelMedium,
                        color = DiffAddedColor,
                    )
                    Text(
                        text = "-${stats.deletions}",
                        style = MaterialTheme.typography.labelMedium,
                        color = DiffRemovedColor,
                    )
                }
                DiffView(
                    diff = diff,
                    modifier = Modifier.fillMaxWidth(),
                    showFileHeader = true,
                )
                // 详情页同时给出文件内容（可复制/可选词），不只显示差异
                val body = remember(context) { textOf(context) }
                if (body != null) {
                    HighlightCodeBlock(
                        code = body,
                        language = languageOf(context.arguments.getStringContent("path")),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            return
        }
        val text = remember(context) { textOf(context) }
        if (text == null) {
            DefaultToolPreview(context = context)
            return
        }
        FileContentPreview(path = context.arguments.getStringContent("path"), code = text)
    }
}

/**
 * App 原生写入工具（write_text_file）：入参是 path + content，不生成 diff。
 * 沿用与 workspace 版一致的内容渲染，避免落到「通用标题 + JSON 详情」的兜底形态。
 */
object WriteTextFileToolUI : ToolUIRenderer {
    override val toolName: String = "write_text_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Note01

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.GREEN

    @Composable
    override fun title(context: ToolUIContext): String = writeLikeTitle(context)

    private fun contentOf(context: ToolUIContext): String? = context.arguments.getStringContent("content")

    override fun hasSummary(context: ToolUIContext): Boolean = contentOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        FileContentSummaryOf(context, remember(context) { contentOf(context) })
    }

    @Composable
    override fun Preview(
        context: ToolUIContext,
        onDismissRequest: () -> Unit,
    ) {
        val text = remember(context) { contentOf(context) }
        if (text == null) {
            DefaultToolPreview(context = context)
            return
        }
        FileContentPreview(path = context.arguments.getStringContent("path"), code = text)
    }
}

/** 文件内容摘要（读/写类工具共用）：入参里都有 path，内容键由调用方给出 */
@Composable
internal fun FileContentSummaryOf(context: ToolUIContext, text: String?) {
    if (text == null) return
    FileContentSummary(
        text = text,
        path = context.arguments.getStringContent("path"),
        loading = context.loading,
    )
}

/** 内联摘要: 按扩展名语法高亮展示文件内容首部若干行 */
@Composable
internal fun FileContentSummary(
    text: String,
    path: String?,
    loading: Boolean,
) {
    val preview =
        remember(text) {
            text.lineSequence().take(FILE_SUMMARY_MAX_LINES).joinToString("\n")
        }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .shimmer(isLoading = loading),
    ) {
        CodeHighlightText(
            code = preview,
            language = languageOf(path),
            fontSize = 11.sp,
            lineHeight = 14.sp,
            maxLines = FILE_SUMMARY_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** BottomSheet 详情: 文件路径 + 按扩展名语法高亮的完整内容 */
@Composable
internal fun FileContentPreview(
    path: String?,
    code: String,
) {
    Column(
        modifier =
            Modifier
                .heightIn(max = 480.dp)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = path ?: stringResource(R.string.tool_ui_file),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        HighlightCodeBlock(
            code = code,
            language = languageOf(path),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * 工作空间执行 Shell: 有 description 时标题用它, 命令放进摘要; 摘要显示退出状态与输出首部, 详情为命令 + stdout/stderr
 *
 * 单次调用的 description（模型按 schema 填写）只影响显示: 标题优先用它, 审批时命令
 * 仍在摘要里可见。预设文件里每条预设自带的 description 与它无关, 不进工具入参。
 */
internal fun shellDescriptionOf(arguments: JsonElement): String? =
    arguments.getStringContent("description")?.trim()?.takeIf { it.isNotEmpty() }

object ShellToolUI : ToolUIRenderer {
    private const val TITLE_MAX_CHARS = 40
    private const val SUMMARY_MAX_LINES = 8
    private const val SUMMARY_COMMAND_MAX_LINES = 3

    override val toolName: String = "workspace_shell"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.PURPLE

    @Composable
    override fun title(context: ToolUIContext): String {
        shellDescriptionOf(context.arguments)?.let { return workspaceTitlePrefix(context) + it }
        val command =
            context.arguments.getStringContent("command")
                ?: return workspaceTitlePrefix(context) + stringResource(R.string.tool_ui_shell_default)
        val preview = command.replace("\n", " ").trim()
        val truncated = if (preview.length > TITLE_MAX_CHARS) preview.take(TITLE_MAX_CHARS) + "…" else preview
        return workspaceTitlePrefix(context) + stringResource(R.string.tool_ui_shell, truncated)
    }

    // 标题换成 description 后命令要在摘要里露出来, 等待审批时用户才看得到要执行什么
    override fun hasSummary(context: ToolUIContext): Boolean =
        context.content != null || shellDescriptionOf(context.arguments) != null

    /**
     * 命令执行导致的工作区文件改动 diff（由 workspace_shell 工具在执行前后快照对比后写入
     * 输出 metadata）。存 metadata 而非文本，因此不占模型上下文。
     */
    private fun diffOf(context: ToolUIContext): String? =
        context.tool.output.firstOrNull()?.metadataAs<DiffMetadata>()?.diff?.takeIf { it.isNotBlank() }

    @Composable
    override fun Summary(context: ToolUIContext) {
        val content = context.content
        val description = shellDescriptionOf(context.arguments)
        val command =
            context.arguments.getStringContent("command")?.trim()
                .takeIf { description != null && !it.isNullOrEmpty() }
        val changeDiff = remember(context) { diffOf(context) }
        val combined =
            remember(content) {
                listOf(content?.getStringContent("stdout"), content?.getStringContent("stderr"))
                    .filterNot { it.isNullOrBlank() }
                    .joinToString("\n")
                    .trim()
            }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (command != null) {
                Text(
                    text = command,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    maxLines = SUMMARY_COMMAND_MAX_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (content != null) ShellExitStatus(content, MaterialTheme.typography.labelSmall)
            if (combined.isNotEmpty()) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                            .shimmer(isLoading = context.loading),
                ) {
                    Text(
                        text = combined.lineSequence().take(SUMMARY_MAX_LINES).joinToString("\n"),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        maxLines = SUMMARY_MAX_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // 该命令改动了工作区文件 → 显示增删统计与精简 diff（与写/改文件一致的红绿呈现）
            if (changeDiff != null) {
                val stats = remember(changeDiff) { parseDiffStats(changeDiff) }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "+${stats.additions}",
                        style = MaterialTheme.typography.labelSmall,
                        color = DiffAddedColor,
                    )
                    Text(
                        text = "-${stats.deletions}",
                        style = MaterialTheme.typography.labelSmall,
                        color = DiffRemovedColor,
                    )
                }
                DiffView(
                    diff = changeDiff,
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = SUMMARY_MAX_LINES,
                    showFileHeader = false,
                )
            }
        }
    }

    @Composable
    override fun Preview(
        context: ToolUIContext,
        onDismissRequest: () -> Unit,
    ) {
        val content = context.content
        if (content == null) {
            DefaultToolPreview(context = context)
            return
        }
        val changeDiff = remember(context) { diffOf(context) }
        val command = context.arguments.getStringContent("command").orEmpty()
        val cwd = context.arguments.getStringContent("cwd")
        val stdout = content.getStringContent("stdout").orEmpty()
        val stderr = content.getStringContent("stderr").orEmpty()
        Column(
            modifier =
                Modifier
                    .heightIn(max = 480.dp)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = shellDescriptionOf(context.arguments) ?: stringResource(R.string.tool_ui_shell_default),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                ShellExitStatus(content, MaterialTheme.typography.labelMedium)
            }
            HighlightCodeBlock(
                code = if (cwd.isNullOrBlank()) command else "# cwd: $cwd\n$command",
                language = "bash",
                modifier = Modifier.fillMaxWidth(),
            )
            if (stdout.isNotEmpty()) {
                Text(text = stringResource(R.string.tool_ui_stdout), style = MaterialTheme.typography.labelMedium)
                HighlightCodeBlock(
                    code = stdout,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (stderr.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.tool_ui_stderr),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                HighlightCodeBlock(
                    code = stderr,
                    language = "plaintext",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            // 命令导致的工作区文件改动：与写/改文件一致的红绿完整 diff
            if (changeDiff != null) {
                val stats = remember(changeDiff) { parseDiffStats(changeDiff) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tool_ui_shell_changed_files),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "+${stats.additions}",
                        style = MaterialTheme.typography.labelMedium,
                        color = DiffAddedColor,
                    )
                    Text(
                        text = "-${stats.deletions}",
                        style = MaterialTheme.typography.labelMedium,
                        color = DiffRemovedColor,
                    )
                }
                DiffView(
                    diff = changeDiff,
                    modifier = Modifier.fillMaxWidth(),
                    showFileHeader = true,
                )
            }
        }
    }
}

/** Shell 退出状态文本: exit code 为 0 显示绿色, 超时或非零显示错误色 */
@Composable
internal fun ShellExitStatus(
    content: JsonElement,
    style: androidx.compose.ui.text.TextStyle,
) {
    val exitCode = content.int("exitCode")
    val timedOut = content.boolean("timedOut") ?: false
    val ok = !timedOut && exitCode == 0
    Text(
        text =
            when {
                timedOut -> stringResource(R.string.tool_ui_shell_timeout)
                else -> stringResource(R.string.tool_ui_shell_exit, exitCode?.toString() ?: "?")
            },
        style = style,
        color = if (ok) DiffAddedColor else MaterialTheme.colorScheme.error,
    )
}

/** 从工具输出 JSON 读取布尔字段 */
internal fun JsonElement?.boolean(key: String): Boolean? =
    this
        ?.jsonObjectOrNull
        ?.get(key)
        ?.jsonPrimitiveOrNull
        ?.booleanOrNull

/** 从工具输出 JSON 读取整型字段 */
internal fun JsonElement?.int(key: String): Int? =
    this
        ?.jsonObjectOrNull
        ?.get(key)
        ?.jsonPrimitiveOrNull
        ?.intOrNull

/** 从工具输出 JSON 读取长整型字段 */
internal fun JsonElement?.long(key: String): Long? =
    this
        ?.jsonObjectOrNull
        ?.get(key)
        ?.jsonPrimitiveOrNull
        ?.longOrNull

internal const val FILE_SUMMARY_MAX_LINES = 10

private val EXTENSION_LANGUAGE_MAP =
    mapOf(
        "kt" to "kotlin", "kts" to "kotlin",
        "java" to "java",
        "js" to "javascript", "mjs" to "javascript", "cjs" to "javascript",
        "ts" to "typescript", "tsx" to "tsx", "jsx" to "jsx",
        "py" to "python", "rb" to "ruby", "go" to "go", "rs" to "rust",
        "c" to "c", "h" to "c",
        "cpp" to "cpp", "cc" to "cpp", "cxx" to "cpp", "hpp" to "cpp", "hxx" to "cpp",
        "cs" to "csharp", "swift" to "swift", "php" to "php",
        "sh" to "bash", "bash" to "bash", "zsh" to "bash",
        "json" to "json", "xml" to "xml",
        "html" to "html", "htm" to "html",
        "css" to "css", "scss" to "scss",
        "yaml" to "yaml", "yml" to "yaml", "toml" to "toml",
        "md" to "markdown", "markdown" to "markdown",
        "sql" to "sql", "gradle" to "groovy",
    )

/** 由文件扩展名推断语法高亮语言 */
internal fun languageOf(path: String?): String {
    val ext = path?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return EXTENSION_LANGUAGE_MAP[ext] ?: "plaintext"
}

