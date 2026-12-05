package me.rerere.rikkahub.data.ai.mcp.server

import android.Manifest
import android.app.Application
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 审批登记的超时清理与并发同 id 去重回归测试。
 *
 * [LocalApprovalBridge.requireApproval] 超时返回拒绝时，必须把登记从 map 里
 * 移除，否则未完成的 deferred 常驻内存；并发同 id 调用须各占一条登记，
 * 否则后到的覆盖先到的，先到的调用永远等不到决策。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalApprovalBridgeTimeoutTest {

    private fun probeTool(name: String) = Tool(
        name = name,
        description = "probe",
        needsApproval = { true },
        execute = { emptyList() },
    )

    private fun bridge(): LocalApprovalBridge {
        val context = RuntimeEnvironment.getApplication()
        // SDK 34 上发通知前先查 POST_NOTIFICATIONS 权限，未授权直接返回不发通知。
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        return LocalApprovalBridge(context)
    }

    @Test
    fun `timeout removes pending entry and rejects`() = runTest {
        val bridge = bridge()
        val result = async {
            bridge.requireApproval(
                probeTool("timeout_probe_tool"),
                buildJsonObject { put("arg", "v") },
                "req-timeout-1",
            )
        }
        runCurrent()
        assertEquals(1, bridge.pendingCount())

        // 审批等待上限 120 秒：虚拟时间推进超过上限后超时拒绝。
        advanceTimeBy(120_001L)
        assertFalse(result.await())
        assertEquals(0, bridge.pendingCount())
    }

    @Test
    fun `concurrent same request id gets separate entries`() = runTest {
        val bridge = bridge()
        val job1 = launch {
            bridge.requireApproval(
                probeTool("dup_probe_tool"),
                buildJsonObject {},
                "req-dup",
            )
        }
        val job2 = launch {
            bridge.requireApproval(
                probeTool("dup_probe_tool"),
                buildJsonObject {},
                "req-dup",
            )
        }
        runCurrent()
        assertEquals(2, bridge.pendingCount())

        job1.cancelAndJoin()
        job2.cancelAndJoin()
        assertEquals(0, bridge.pendingCount())
    }
}
