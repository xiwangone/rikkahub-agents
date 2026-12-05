package me.rerere.rikkahub.workflow.trigger

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.os.Looper
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkInfo

/**
 * C6 regression: sticky broadcasts and intermediate Wi-Fi states.
 *
 * - ACTION_HEADSET_PLUG and NETWORK_STATE_CHANGED_ACTION are both sticky in
 *   AOSP, so registering the receiver replays the last state as an "initial"
 *   delivery. That replay is not a transition and must not fire workflows.
 * - A Wi-Fi broadcast also fires for intermediate states (CONNECTING,
 *   AUTHENTICATING, OBTAINING_IPADDR, DISCONNECTING, ...); only a terminal
 *   DISCONNECTED state counts as a disconnect.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BroadcastTriggersTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private fun workflow(id: String, trigger: TriggerSpec) =
        WorkflowDefinition(id = id, name = id, trigger = trigger, actions = emptyList())

    private fun networkIntent(detailedState: NetworkInfo.DetailedState): Intent {
        // 直接 new NetworkInfo(...) 在 Robolectric 下构造即崩：框架类的静态
        // stateMap 字段在测试运行时为 null。走 shadow 工厂建实例：
        // isConnected 由最后一个参数决定，detailedState 原样保留。
        val connected = detailedState == NetworkInfo.DetailedState.CONNECTED
        val info = ShadowNetworkInfo.newInstance(
            detailedState, ConnectivityManager.TYPE_WIFI, 0, true, connected,
        )
        return Intent(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            .putExtra(WifiManager.EXTRA_NETWORK_INFO, info)
    }

    @Test
    fun `CONNECTING is not a disconnect`() {
        val family = WifiTriggerFamily(context, scope)
        val wf = workflow("wf-wifi-dc", TriggerSpec.WifiDisconnected())
        assertTrue(family.matchEvent(networkIntent(NetworkInfo.DetailedState.CONNECTING), listOf(wf)).isEmpty())
    }

    @Test
    fun `AUTHENTICATING and OBTAINING_IPADDR are not disconnects`() {
        val family = WifiTriggerFamily(context, scope)
        val wf = workflow("wf-wifi-dc", TriggerSpec.WifiDisconnected())
        for (state in listOf(
            NetworkInfo.DetailedState.AUTHENTICATING,
            NetworkInfo.DetailedState.OBTAINING_IPADDR,
            NetworkInfo.DetailedState.DISCONNECTING,
            NetworkInfo.DetailedState.SCANNING,
        )) {
            assertTrue("$state must not fire wifi_disconnected", family.matchEvent(networkIntent(state), listOf(wf)).isEmpty())
        }
    }

    @Test
    fun `DISCONNECTED fires wifi_disconnected`() {
        val family = WifiTriggerFamily(context, scope)
        val wf = workflow("wf-wifi-dc", TriggerSpec.WifiDisconnected())
        assertEquals(
            listOf(wf.id to wf.trigger),
            family.matchEvent(networkIntent(NetworkInfo.DetailedState.DISCONNECTED), listOf(wf)),
        )
    }

    @Test
    fun `CONNECTED fires wifi_connected and not wifi_disconnected`() {
        val family = WifiTriggerFamily(context, scope)
        val connected = workflow("wf-wifi-c", TriggerSpec.WifiConnected())
        val disconnected = workflow("wf-wifi-dc", TriggerSpec.WifiDisconnected())
        val matches = family.matchEvent(networkIntent(NetworkInfo.DetailedState.CONNECTED), listOf(connected, disconnected))
        assertEquals(listOf(connected.id to connected.trigger), matches)
    }

    @Test
    fun `headset plug and unplug still match real transitions`() {
        val family = HeadphoneTriggerFamily(context, scope)
        val plugged = workflow("wf-hp-in", TriggerSpec.HeadphonesPlugged)
        val unplugged = workflow("wf-hp-out", TriggerSpec.HeadphonesUnplugged)
        val plug = Intent(Intent.ACTION_HEADSET_PLUG).putExtra("state", 1)
        val unplug = Intent(Intent.ACTION_HEADSET_PLUG).putExtra("state", 0)
        assertEquals(listOf(plugged.id to plugged.trigger), family.matchEvent(plug, listOf(plugged, unplugged)))
        assertEquals(listOf(unplugged.id to unplugged.trigger), family.matchEvent(unplug, listOf(plugged, unplugged)))
    }

    /**
     * The initial sticky delivery on registration must not fire. The second
     * half proves the harness itself delivers: a fresh (non-sticky) broadcast
     * for the same state must fire exactly once — so silence in the first
     * half cannot be a delivery failure.
     */
    @Test
    fun `initial sticky headset broadcast does not fire`() {
        val fired = Collections.synchronizedList(mutableListOf<String>())
        val family = HeadphoneTriggerFamily(context, scope)
        val wf = workflow("wf-hp-sticky", TriggerSpec.HeadphonesPlugged)
        // Seed the sticky cache before the receiver registers.
        context.sendStickyBroadcast(Intent(Intent.ACTION_HEADSET_PLUG).putExtra("state", 1))
        runBlocking {
            family.sync(listOf(wf), TriggerFireCallback { id, _ -> fired += id })
        }
        // 广播投递走主 looper，Robolectric 里主 looper 默认暂停，
        // Thread.sleep 不会泵它，投递永远到不了 receiver。显式 idle 主 looper
        // 把注册时重放的粘性广播刷出来，再断言它被跳过；下面的新鲜广播同理。
        // 回调走 Dispatchers.IO（真实线程），刷完 looper 后仍需短暂等待它跑完。
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(500)
        assertTrue("initial sticky delivery must not fire, got $fired", fired.isEmpty())

        context.sendBroadcast(Intent(Intent.ACTION_HEADSET_PLUG).putExtra("state", 1))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(500)
        assertEquals(listOf(wf.id), fired)
        runBlocking { family.shutdown() }
    }
}
