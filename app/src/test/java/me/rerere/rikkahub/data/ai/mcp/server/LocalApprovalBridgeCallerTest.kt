package me.rerere.rikkahub.data.ai.mcp.server

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 审批通知带调用方回归测试。
 *
 * [LocalApprovalBridge.requireApproval] 收到调用方地址时，通知正文须展示
 * 出来，供用户分辨是本机 Backend 还是局域网里的别人；没传调用方时不展示。
 * 期望文案直接取资源，避免测试写死某一语言。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LocalApprovalBridgeCallerTest {

    private val probeTool = Tool(
        name = "caller_probe_tool",
        description = "probe",
        needsApproval = { true },
        execute = { emptyList() },
    )

    private fun notificationText(context: Context): String {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val posted = shadowOf(nm).allNotifications
        assertEquals(1, posted.size)
        val extras = posted.single().extras
        return extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""
    }

    @Test
    fun `approval notification shows caller`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val bridge = LocalApprovalBridge(context)
        val job = launch {
            bridge.requireApproval(
                probeTool,
                buildJsonObject { put("arg", "v") },
                "req-caller-1",
                remoteHost = "203.0.113.10",
            )
        }
        runCurrent()

        val text = notificationText(context)
        assertTrue(text.contains(context.resources.getString(R.string.mcp_approval_caller, "203.0.113.10")))

        job.cancelAndJoin()
    }

    @Test
    fun `approval notification without caller omits caller line`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val bridge = LocalApprovalBridge(context)
        val job = launch {
            bridge.requireApproval(
                probeTool,
                buildJsonObject { put("arg", "v") },
                "req-caller-2",
            )
        }
        runCurrent()

        val text = notificationText(context)
        assertFalse(text.contains(context.resources.getString(R.string.mcp_approval_caller, "203.0.113.10")))

        job.cancelAndJoin()
    }
}
