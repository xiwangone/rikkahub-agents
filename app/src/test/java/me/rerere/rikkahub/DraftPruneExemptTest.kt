package me.rerere.rikkahub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * 启动清理的豁免规则：上次打开的会话不参与“未落库且超 7 天”的清理，
 * 否则启动时清理与 ChatVM 恢复草稿并发，输入框里的附件可能指向已删文件。
 * 完整 prune + 恢复并发是时序竞态，单测只覆盖豁免判定本身。
 */
class DraftPruneExemptTest {

    @Test
    fun `last conversation is exempt`() {
        val id = Uuid.random()
        assertTrue(isDraftPruneExempt(id, id))
    }

    @Test
    fun `other conversations are not exempt`() {
        assertFalse(isDraftPruneExempt(Uuid.random(), Uuid.random()))
    }

    @Test
    fun `no last conversation means nothing is exempt`() {
        assertFalse(isDraftPruneExempt(Uuid.random(), null))
    }
}
