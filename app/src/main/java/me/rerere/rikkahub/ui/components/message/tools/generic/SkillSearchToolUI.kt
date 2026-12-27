package me.rerere.rikkahub.ui.components.message.tools.generic

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.message.tools.ToolIconColor
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRenderer
import me.rerere.rikkahub.ui.components.message.tools.getStringContent
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

/**
 * Renderer for `skill_search`: title carries the query, summary lists the
 * matched skill names with their enabled state.
 */
object SkillSearchToolUI : ToolUIRenderer {
    override val toolName: String = "skill_search"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Search01

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.PURPLE

    @Composable
    override fun title(context: ToolUIContext): String {
        val query = context.arguments.getStringContent("query")?.take(40)?.ifBlank { null } ?: "?"
        return stringResource(R.string.tool_ui_skill_search_title, query)
    }

    override fun hasSummary(context: ToolUIContext): Boolean =
        resultLines(context).isNotEmpty()

    @Composable
    override fun Summary(context: ToolUIContext) {
        val lines = resultLines(context)
        if (lines.isEmpty()) return
        HighlightCodeBlock(
            code = lines.joinToString("\n"),
            language = "text",
            modifier = Modifier.fillMaxWidth(),
        )
    }

    private fun resultLines(context: ToolUIContext): List<String> {
        val results = context.content?.jsonObjectOrNull?.get("results")?.let {
            runCatching { it.jsonArray }.getOrNull()
        } ?: return emptyList()
        val lines = results.take(8).mapNotNull { element ->
            val obj = element.jsonObjectOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitiveOrNull?.contentOrNull ?: return@mapNotNull null
            val enabled = obj["enabled"]?.jsonPrimitiveOrNull?.contentOrNull == "true"
            if (enabled) name else "$name (disabled)"
        }
        return if (results.size > 8) lines + "… (${results.size})" else lines
    }
}
