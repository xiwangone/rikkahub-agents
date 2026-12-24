package me.rerere.rikkahub.ui.pages.chat

import androidx.paging.PagingData
import androidx.paging.insertSeparators
import androidx.paging.map
import me.rerere.rikkahub.data.model.Conversation
import java.time.LocalDate
import java.time.ZoneId

/**
 * Shared grouping for conversation lists: sub-agent runs (drawer only; the
 * drawer queries sort them last so they form one contiguous block with a
 * single header), then pinned, then one header per local date. The drawer and
 * the IM home list share this so both group identically; the home list
 * excludes sub-agent runs in its query and passes [includeSubAgentHeader] = false.
 *
 * Headers must be generated before any collapse filtering: a collapsed group
 * with no surviving item would lose its header and become unrecoverable.
 */
internal fun PagingData<Conversation>.withConversationHeaders(
    sortByCreatedAt: Boolean,
    includeSubAgentHeader: Boolean,
    dateLabel: (LocalDate) -> String,
): PagingData<ConversationListItem> =
    map { ConversationListItem.Item(it) }
        .insertSeparators<ConversationListItem.Item, ConversationListItem> { before, after ->
            conversationHeaderBetween(
                before = before?.conversation,
                after = after?.conversation,
                sortByCreatedAt = sortByCreatedAt,
                includeSubAgentHeader = includeSubAgentHeader,
                dateLabel = dateLabel,
            )
        }

internal fun conversationHeaderBetween(
    before: Conversation?,
    after: Conversation?,
    sortByCreatedAt: Boolean,
    includeSubAgentHeader: Boolean,
    dateLabel: (LocalDate) -> String,
): ConversationListItem? {
    if (after == null) return null
    fun dateHeader(): ConversationListItem.DateHeader {
        val date = after.localDate(sortByCreatedAt)
        return ConversationListItem.DateHeader(date = date, label = dateLabel(date))
    }
    return when {
        // 子代理运行排在最后（查询按 is_sub_agent_run ASC）：进入这一段时插一次标题，
        // 段内不再插日期/置顶标题（否则同一日期会在段内再出一次，撞 Lazy key）。
        includeSubAgentHeader && after.isSubAgentRun ->
            if (before == null || !before.isSubAgentRun) {
                ConversationListItem.SubAgentHeader
            } else {
                null
            }

        // 离开子代理段：同样不插标题（正常排序下不会出现，防御用）。
        includeSubAgentHeader && before?.isSubAgentRun == true -> null

        before == null ->
            if (after.isPinned) ConversationListItem.PinnedHeader else dateHeader()

        before.isPinned && !after.isPinned -> dateHeader()

        !after.isPinned &&
            before.localDate(sortByCreatedAt) != after.localDate(sortByCreatedAt) ->
            dateHeader()

        else -> null
    }
}

/** Local date a conversation groups under (grouping and collapse keys share it). */
internal fun Conversation.localDate(sortByCreatedAt: Boolean = false): LocalDate =
    (if (sortByCreatedAt) createAt else updateAt).atZone(ZoneId.systemDefault()).toLocalDate()
