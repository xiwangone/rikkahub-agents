package me.rerere.rikkahub.ui.components.vault

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 改名同步中途失败的回滚：先改回引用，成功才删新条目；改不回去就保留新条目。 */
class SecretRefRollbackTest {

    @Test
    fun `reverts references before deleting the new entry`() = runBlocking {
        val calls = mutableListOf<String>()
        val deleted = rollbackPartialRename(
            revertReferences = { calls += "revert" },
            deleteNewEntry = { calls += "delete" },
        )
        assertTrue(deleted)
        assertEquals(listOf("revert", "delete"), calls)
    }

    @Test
    fun `keeps the new entry when references cannot be reverted`() = runBlocking {
        var deleteCalled = false
        val deleted = rollbackPartialRename(
            revertReferences = { error("settings write failed") },
            deleteNewEntry = { deleteCalled = true },
        )
        assertFalse(deleted)
        assertFalse(deleteCalled)
    }

    @Test
    fun `cancellation during revert propagates`() = runBlocking {
        try {
            rollbackPartialRename(
                revertReferences = { throw CancellationException("cancelled") },
                deleteNewEntry = { fail("must not delete after cancellation") },
            )
            fail("CancellationException must propagate")
        } catch (_: CancellationException) {
        }
    }
}
