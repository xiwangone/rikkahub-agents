package me.rerere.rikkahub.ui.components.message.tools.generic

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import me.rerere.ai.ui.DocumentMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FileView
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.message.tools.FileContentPreview
import me.rerere.rikkahub.ui.components.message.tools.FileContentSummary
import me.rerere.rikkahub.ui.components.message.tools.ToolIconColor
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRenderer
import me.rerere.rikkahub.ui.components.message.tools.getStringContent
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock

/**
 * Long-attachment reader renderer: `read_document`.
 *
 * The title names the document (from output metadata, so it stays correct
 * after execution) and the search query when present; summary and preview
 * reuse the file-content components other readers use.
 */
object ReadDocumentToolUI : ToolUIRenderer {
    override val toolName: String = "read_document"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.FileView

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.GREEN

    @Composable
    override fun title(context: ToolUIContext): String {
        val name = documentName(context)
        val query = context.arguments.getStringContent("query")?.take(40)?.ifBlank { null }
        val label = when {
            name != null && query != null -> "$name · $query"
            name != null -> name
            query != null -> query
            else -> null
        }
        return if (label != null) {
            stringResource(R.string.tool_ui_read_file, label)
        } else {
            stringResource(R.string.tool_ui_read_file_default)
        }
    }

    private fun documentName(context: ToolUIContext): String? =
        context.tool.output.firstOrNull()
            ?.metadataAs<DocumentMetadata>()
            ?.documentName
            ?.take(80)
            ?.ifBlank { null }

    private fun textOf(context: ToolUIContext): String? =
        context.tool.output
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
            .ifBlank { null }

    override fun hasSummary(context: ToolUIContext): Boolean = textOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        val text = remember(context) { textOf(context) } ?: return
        FileContentSummary(
            text = text,
            path = documentName(context),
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
            HighlightCodeBlock(
                code = "",
                language = "text",
                modifier = Modifier.fillMaxWidth(),
            )
            return
        }
        FileContentPreview(path = documentName(context), code = text)
    }
}
