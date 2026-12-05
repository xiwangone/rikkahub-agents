package me.rerere.rikkahub.service

import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 生成中切换模型/助手时取编辑快照的取用点：只有已初始化的会话才返回内存快照，
 * 未初始化的会话返回 null（状态还是新建时的空壳，不能当编辑基准），
 * 已初始化的会话返回实时内存态（不是创建时的一份拷贝）。
 */
class ConversationSessionSnapshotTest {

    @Test
    fun `uninitialized session returns no snapshot`() {
        val scope = TestScope()
        try {
            val session = ConversationSession(
                Uuid.random(),
                Conversation.ofId(Uuid.random()),
                scope,
            ) { _: Uuid -> }
            assertNull(session.initializedSnapshot())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `initialized session returns live memory state`() {
        val scope = TestScope()
        try {
            val id = Uuid.random()
            val session = ConversationSession(id, Conversation.ofId(id), scope) { _: Uuid -> }
            session.markInitialized()
            val newerModelId = Uuid.random()
            session.state.value = session.state.value.copy(chatModelId = newerModelId)
            assertEquals(newerModelId, session.initializedSnapshot()?.chatModelId)
        } finally {
            scope.cancel()
        }
    }
}
