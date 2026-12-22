package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.Flow

data class ChatCompletionContext(
    val text: String,
    val selection: TextRange,
    val category: ChatCompletionCategory = ChatCompletionCategory.FILES,
) {
    val cursor: Int = selection.max
    val hasSelection: Boolean = selection.min != selection.max
}

data class ChatCompletionList(
    val providerId: String,
    val replacementRange: TextRange,
    val items: List<ChatCompletionItem>,
    val category: ChatCompletionCategory = ChatCompletionCategory.FILES,
    /** False by default so existing slash/extension providers keep their original popup UI. */
    val showCategories: Boolean = false,
)

/** @ 菜单的分类固定顺序；文件是默认展开项。 */
enum class ChatCompletionCategory {
    FILES,
    ASSISTANTS,
    MODELS,
    TOOLS,
    CREDENTIALS,
}

data class ChatCompletionItem(
    val label: String,
    val insertText: String,
    val detail: String? = null,
    val icon: ImageVector? = null,
    val sortScore: Int = 0,
    /** 用于助手/模型/工具等本地动作；不含秘密值。 */
    val actionKey: String? = null,
    /** Non-null only for actionable slash commands; ordinary completions insert text. */
    val commandId: String? = null,
)

interface ChatCompletionProvider {
    val id: String

    suspend fun complete(context: ChatCompletionContext): ChatCompletionList?
}

/** Optional refresh events for providers that return stale results while re-indexing. */
interface ChatCompletionRefreshSource {
    val refreshedContexts: Flow<ChatCompletionContext>
}
internal fun isRefreshStillRelevant(requested: ChatCompletionContext, current: ChatCompletionContext): Boolean =
    requested == current
