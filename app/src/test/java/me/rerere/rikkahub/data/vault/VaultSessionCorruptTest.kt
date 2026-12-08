package me.rerere.rikkahub.data.vault

import android.app.Application
import android.content.Context
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 会话存储损坏时的行为契约（Robolectric，跑真实 DataStore）：
 * - 损坏的会话 JSON 绝不能在下一次会话更新时被静默清零写回；
 * - 签发新会话是唯一必须继续的路径：损坏的原始值进隔离槽，新会话正常可用；
 * - 其他更新（撤销）跳过写回，原始值原地保留。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class VaultSessionCorruptTest {
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager get() = VaultSessionManager(context)

    /** Pump Android Main while real DataStore work proceeds on IO. No coroutine implementation is mocked. */
    private fun <T> perform(block: suspend () -> T): T {
        val task = workers.async { block() }
        val deadline = System.nanoTime() + 30_000_000_000L
        while (!task.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        check(task.isCompleted) { "VaultSessionManager operation timed out" }
        return runBlocking { task.await() }
    }

    @Before
    fun clearSessions() {
        perform { manager.revoke() }
    }

    /** 截断的 JSON：结构损坏，解码一定失败。 */
    private val corruptJson = "{\"sessions\":[{\"id\":\"broken\""

    private fun corruptStore() {
        perform { manager.overwriteSessionsRawForTest(corruptJson) }
    }

    @Test
    fun `revoke does not wipe a corrupt sessions value`() {
        perform { manager.issueSessionToken(ttlMs = VaultSessionManager.TTL_MS) }
        corruptStore()
        perform { manager.revokeSession("no-such-id") }
        val (raw, quarantined) = perform { manager.readSessionsStoreForTest() }
        assertEquals(corruptJson, raw)
        assertEquals(corruptJson, quarantined)
    }

    @Test
    fun `issuing a session recovers from corruption and quarantines the raw value`() {
        perform { manager.issueSessionToken(ttlMs = VaultSessionManager.TTL_MS) }
        corruptStore()
        val token = perform { manager.issueSessionToken(ttlMs = VaultSessionManager.TTL_MS) }
        assertTrue(perform { manager.verifyToken(token) })
        assertTrue(perform { manager.hasActiveAuthorization() })
        val (raw, quarantined) = perform { manager.readSessionsStoreForTest() }
        assertEquals(corruptJson, quarantined)
        assertNotEquals(corruptJson, raw)
    }
}
