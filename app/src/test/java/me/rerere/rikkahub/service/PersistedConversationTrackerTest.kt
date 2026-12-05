package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 落库记录的状态机：新建会话未标记时未落库，查库命中 / 写盘成功后标记，
 * 删会话时清除。覆盖 [ChatService.isConversationPersisted] 不再读
 * `isInitialized` 的核心判定（新建会话初始化时也会被 markInitialized，
 * 旧实现永远返回 true，草稿清理分支走不到）。
 */
class PersistedConversationTrackerTest {

    @Test
    fun `new conversation is not persisted until marked`() {
        val tracker = PersistedConversationTracker()
        val id = Uuid.random()
        assertFalse(tracker.isPersisted(id))
        tracker.markPersisted(id)
        assertTrue(tracker.isPersisted(id))
    }

    @Test
    fun `marking a new conversation not persisted keeps it unpersisted`() {
        val tracker = PersistedConversationTracker()
        val id = Uuid.random()
        tracker.markNotPersisted(id)
        assertFalse(tracker.isPersisted(id))
    }

    @Test
    fun `deleting a persisted conversation clears the record`() {
        val tracker = PersistedConversationTracker()
        val id = Uuid.random()
        tracker.markPersisted(id)
        assertTrue(tracker.isPersisted(id))
        tracker.markNotPersisted(id)
        assertFalse(tracker.isPersisted(id))
    }

    @Test
    fun `records are per conversation`() {
        val tracker = PersistedConversationTracker()
        val first = Uuid.random()
        val second = Uuid.random()
        tracker.markPersisted(first)
        assertTrue(tracker.isPersisted(first))
        assertFalse(tracker.isPersisted(second))
    }
}
