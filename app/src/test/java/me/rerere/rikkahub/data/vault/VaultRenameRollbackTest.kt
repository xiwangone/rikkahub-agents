package me.rerere.rikkahub.data.vault

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量改名失败时的回滚判定：新条目已建、源条目还在才删新条目回滚；
 * 源条目已不在时删新条目会把凭证整个丢掉，宁可保留待人工核查。
 */
class VaultRenameRollbackTest {

    @Test
    fun `rollback when both entries remain`() {
        assertTrue(shouldRollbackRename(targetCreated = true, sourceRemains = true, targetRemains = true))
    }

    @Test
    fun `no rollback when the target was never created`() {
        assertFalse(shouldRollbackRename(targetCreated = false, sourceRemains = true, targetRemains = false))
    }

    @Test
    fun `no rollback when the source is already gone`() {
        assertFalse(shouldRollbackRename(targetCreated = true, sourceRemains = false, targetRemains = true))
    }

    @Test
    fun `no rollback when the target is already gone`() {
        assertFalse(shouldRollbackRename(targetCreated = true, sourceRemains = true, targetRemains = false))
    }
}
