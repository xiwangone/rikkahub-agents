package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import kotlin.uuid.Uuid

class ConversationHeadersTest {
    private val today = LocalDate.of(2026, 12, 12)
    private val yesterday = LocalDate.of(2026, 12, 11)

    private fun conversation(
        date: LocalDate,
        pinned: Boolean = false,
        subAgentRun: Boolean = false,
    ) = Conversation(
        id = Uuid.random(),
        assistantId = Uuid.random(),
        title = "t",
        messageNodes = emptyList(),
        isPinned = pinned,
        createAt = date.atStartOfDay(ZoneId.systemDefault()).toInstant(),
        updateAt = date.atStartOfDay(ZoneId.systemDefault()).toInstant(),
        isSubAgentRun = subAgentRun,
    )

    private fun header(
        before: Conversation?,
        after: Conversation?,
        includeSubAgentHeader: Boolean = true,
    ) = conversationHeaderBetween(
        before = before,
        after = after,
        sortByCreatedAt = false,
        includeSubAgentHeader = includeSubAgentHeader,
        dateLabel = { it.toString() },
    )

    @Test
    fun firstPinnedConversationGetsPinnedHeader() {
        assertEquals(
            ConversationListItem.PinnedHeader,
            header(null, conversation(today, pinned = true)),
        )
    }

    @Test
    fun firstConversationGetsDateHeader() {
        assertEquals(
            ConversationListItem.DateHeader(today, today.toString()),
            header(null, conversation(today)),
        )
    }

    @Test
    fun pinnedToUnpinnedBoundaryGetsDateHeader() {
        assertEquals(
            ConversationListItem.DateHeader(yesterday, yesterday.toString()),
            header(conversation(today, pinned = true), conversation(yesterday)),
        )
    }

    @Test
    fun sameDateNeedsNoHeader() {
        assertNull(header(conversation(today), conversation(today)))
    }

    @Test
    fun dateChangeGetsDateHeader() {
        assertEquals(
            ConversationListItem.DateHeader(yesterday, yesterday.toString()),
            header(conversation(today), conversation(yesterday)),
        )
    }

    @Test
    fun pinnedGroupNeedsNoInnerHeader() {
        assertNull(
            header(
                conversation(today, pinned = true),
                conversation(yesterday, pinned = true),
            ),
        )
    }

    @Test
    fun subAgentBoundaryGetsSubAgentHeaderInDrawer() {
        assertEquals(
            ConversationListItem.SubAgentHeader,
            header(
                conversation(today),
                conversation(today, subAgentRun = true),
                includeSubAgentHeader = true,
            ),
        )
        assertEquals(
            ConversationListItem.SubAgentHeader,
            header(null, conversation(today, subAgentRun = true), includeSubAgentHeader = true),
        )
        // 子代理段内部 / 离开该段：不再插标题（避免重复 key）
        assertNull(
            header(
                conversation(today, subAgentRun = true),
                conversation(today, subAgentRun = true),
                includeSubAgentHeader = true,
            ),
        )
        assertNull(
            header(
                conversation(today, subAgentRun = true),
                conversation(today),
                includeSubAgentHeader = true,
            ),
        )
    }

    @Test
    fun homeListNeverEmitsSubAgentHeader() {
        assertEquals(
            ConversationListItem.DateHeader(today, today.toString()),
            header(null, conversation(today, subAgentRun = true), includeSubAgentHeader = false),
        )
    }

    @Test
    fun subAgentRunsSortedLastProduceSingleSubAgentHeader() {
        // 抽屉查询按 is_sub_agent_run ASC 排序（子代理运行排在最后、连成一段），
        // 分隔符回调在这份顺序下只能产出一次 SubAgentHeader；产出两次会让
        // LazyColumn 撞 key 崩溃。
        val conversations = listOf(
            conversation(today),
            conversation(yesterday),
            conversation(today, subAgentRun = true),
            conversation(yesterday, subAgentRun = true),
        )
        val headers = buildList {
            header(before = null, after = conversations.first())?.let(::add)
            for (i in 0 until conversations.lastIndex) {
                header(conversations[i], conversations[i + 1])?.let(::add)
            }
        }
        assertEquals(
            1,
            headers.count { it == ConversationListItem.SubAgentHeader },
        )
        // 普通会话的日期标题不在子代理段内重复出现
        assertEquals(
            2,
            headers.count { it is ConversationListItem.DateHeader },
        )
        assertEquals(
            ConversationListItem.SubAgentHeader,
            header(conversations[1], conversations[2]),
        )
        assertNull(header(conversations[2], conversations[3]))
    }

    @Test
    fun endOfListNeedsNoHeader() {
        assertNull(header(conversation(today), null))
    }
}
