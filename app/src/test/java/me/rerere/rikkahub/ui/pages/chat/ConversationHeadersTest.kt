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
                conversation(today, subAgentRun = true),
                conversation(today),
                includeSubAgentHeader = true,
            ),
        )
        assertEquals(
            ConversationListItem.SubAgentHeader,
            header(null, conversation(today, subAgentRun = true), includeSubAgentHeader = true),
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
    fun endOfListNeedsNoHeader() {
        assertNull(header(conversation(today), null))
    }
}
