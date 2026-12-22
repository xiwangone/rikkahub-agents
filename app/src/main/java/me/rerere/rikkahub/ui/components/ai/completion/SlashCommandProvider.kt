package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange

/** Localized descriptions are supplied by the Compose caller; command names stay stable English. */
data class SlashCommand(
    val name: String,
    val description: String,
) {
    val id: String get() = name.removePrefix("/")
}

/**
 * Offers slash commands through the same completion pipeline used by workspace @ mentions.
 * Only a slash at the beginning of the input or after whitespace opens the command palette.
 */
class SlashCommandProvider(
    commands: List<SlashCommand>,
) : ChatCompletionProvider {
    override val id: String = "slash_commands"
    private val commands = commands.toList()

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        if (context.hasSelection || context.cursor !in 0..context.text.length) return null
        val start = context.text.substring(0, context.cursor).lastIndexOf('/')
        if (start < 0 || (start > 0 && !context.text[start - 1].isWhitespace())) return null
        val query = context.text.substring(start + 1, context.cursor)
        if (query.any(Char::isWhitespace)) return null
        val items = commands.asSequence()
            .filter { it.name.removePrefix("/").startsWith(query, ignoreCase = true) }
            .map { command ->
                ChatCompletionItem(
                    label = command.name,
                    insertText = command.name,
                    detail = command.description,
                    commandId = command.id,
                    sortScore = if (command.name.removePrefix("/").equals(query, ignoreCase = true)) 100 else 0,
                )
            }
            .toList()
        if (items.isEmpty()) return null
        return ChatCompletionList(
            providerId = id,
            replacementRange = TextRange(start, context.cursor),
            items = items,
        )
    }

    companion object {
        fun exactCommand(text: String): String? {
            val normalized = text.trim()
            if (normalized.equals("/clear", ignoreCase = true)) return "clear"
            return commandNames.firstOrNull { it.equals(normalized, ignoreCase = true) }
                ?.removePrefix("/")
        }

        val commandNames: List<String> = listOf(
            "/new", "/model", "/export", "/compact", "/retry", "/stop", "/settings",
        )
    }
}
