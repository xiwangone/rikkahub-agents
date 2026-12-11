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

    @Test
    fun `keeps the new entry on keystore and serialization failures`() = runBlocking {
        // 回滚本身不该再抛已知的失败模式：调用方在无 handler 的 scope.launch 里，抛出去会崩进程。
        for (failure in listOf<Throwable>(
            java.security.GeneralSecurityException("keystore locked"),
            java.security.ProviderException("keystore provider failed"),
            kotlinx.serialization.SerializationException("datastore payload corrupt"),
        )) {
            var deleteCalled = false
            val deleted = rollbackPartialRename(
                revertReferences = { throw failure },
                deleteNewEntry = { deleteCalled = true },
            )
            assertFalse("must keep new entry on $failure", deleted)
            assertFalse("must not delete on $failure", deleteCalled)
        }
    }

    @Test
    fun `keeps the new entry on unexpected runtime failures`() = runBlocking {
        // 回滚只枚举 7 种已知异常时会漏网：Koin 解析异常、空指针、参数异常、安全异常
        // 等其余 RuntimeException 会从回滚里逃出，在无 handler 的 scope.launch 里崩进程。
        // 除取消外一律兜住，新条目保留、删除不执行。
        for (failure in listOf<Throwable>(
            IllegalArgumentException("bad argument in rename sync"),
            NullPointerException("null reference during revert"),
            SecurityException("permission denied while reverting"),
            RuntimeException("simulated dependency resolution failure"),
        )) {
            var deleteCalled = false
            val deleted = rollbackPartialRename(
                revertReferences = { throw failure },
                deleteNewEntry = { deleteCalled = true },
            )
            assertFalse("must keep new entry on $failure", deleted)
            assertFalse("must not delete on $failure", deleteCalled)
        }
    }
}
