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
import org.robolectric.shadows.ShadowWifiInfo

/**
 * 初始 sticky 广播：不触发工作流，但要预置 lastConnectedSsid。
 * 否则注册时已连着 Wi-Fi X，第一次断开 X 时 wifi_disconnected(ssid=X) 匹配不上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class WifiStickySeedTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private fun networkIntent(detailedState: NetworkInfo.DetailedState): Intent {
        val connected = detailedState == NetworkInfo.DetailedState.CONNECTED
        val info = ShadowNetworkInfo.newInstance(
            detailedState, ConnectivityManager.TYPE_WIFI, 0, true, connected,
        )
        return Intent(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            .putExtra(WifiManager.EXTRA_NETWORK_INFO, info)
    }

    private fun flush() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(500)
    }

    @Test
    fun `initial sticky connected seeds ssid so first disconnect fires ssid-filtered workflow`() {
        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiInfo = ShadowWifiInfo.newInstance()
        Shadows.shadowOf(wifiInfo).setSSID("HOME")
        Shadows.shadowOf(wifiManager).setConnectionInfo(wifiInfo)

        val fired = Collections.synchronizedList(mutableListOf<String>())
        val family = WifiTriggerFamily(context, scope)
        val connectedWf = WorkflowDefinition(
            id = "wf-c", name = "wf-c", trigger = TriggerSpec.WifiConnected(), actions = emptyList(),
        )
        val disconnectedWf = WorkflowDefinition(
            id = "wf-dc", name = "wf-dc", trigger = TriggerSpec.WifiDisconnected(ssid = "HOME"), actions = emptyList(),
        )
        // 注册前就已连着 HOME：sticky 缓存里是 CONNECTED
        context.sendStickyBroadcast(networkIntent(NetworkInfo.DetailedState.CONNECTED))
        runBlocking {
            family.sync(listOf(connectedWf, disconnectedWf), TriggerFireCallback { id, _ -> fired += id })
        }
        flush()
        assertTrue("initial sticky delivery must not fire, got $fired", fired.isEmpty())

        context.sendBroadcast(networkIntent(NetworkInfo.DetailedState.DISCONNECTED))
        flush()
        assertEquals(listOf(disconnectedWf.id), fired.toList())
        runBlocking { family.shutdown() }
    }
}
