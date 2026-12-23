package me.rerere.rikkahub.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RISK_STATUS_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.network.CleartextApprovalStore
import me.rerere.rikkahub.data.network.cleartextApprovalDisplay
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.data.tunnel.TsnetBridge
import me.rerere.rikkahub.service.debug.DebugApiManager
import me.rerere.rikkahub.utils.showToastOnMainThread
import me.rerere.rikkahub.web.WebServerManager
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

private const val TAG = "RiskStatusNotifier"

/**
 * Snapshot of the switches that widen what the agent or the network can reach:
 * global auto-approve, the Web service, the debug API and the tunnel.
 * Pure value type so the show/hide decision is unit-testable.
 */
data class RiskStatus(
    val yolo: Boolean = false,
    val webServer: Boolean = false,
    val debugApi: Boolean = false,
    val tunnel: Boolean = false,
    /** Public hosts approved for plain http (session and permanent grants). */
    val cleartextHosts: List<String> = emptyList(),
    /** Tools with a persistent always-allow grant. */
    val alwaysAllowTools: Set<String> = emptySet(),
    /** Chat-scope grant keys currently held in memory. */
    val sessionAllowGrants: Set<String> = emptySet(),
    /** Task-scoped authorisations currently registered (pending or active). */
    val taskScopes: Set<String> = emptySet(),
) {
    val anyActive: Boolean
        get() = yolo || webServer || debugApi || tunnel || cleartextHosts.isNotEmpty() ||
            alwaysAllowTools.isNotEmpty() || sessionAllowGrants.isNotEmpty() ||
            taskScopes.isNotEmpty()

    /** True when a bypass turned on or a grant set grew relative to [previous]. */
    fun isExpansionOf(previous: RiskStatus): Boolean =
        (!previous.yolo && yolo) ||
            (!previous.webServer && webServer) ||
            (!previous.debugApi && debugApi) ||
            (!previous.tunnel && tunnel) ||
            alwaysAllowTools.any { it !in previous.alwaysAllowTools } ||
            sessionAllowGrants.any { it !in previous.sessionAllowGrants } ||
            taskScopes.any { it !in previous.taskScopes } ||
            cleartextHosts.any { it !in previous.cleartextHosts }

    /** Stable keys of the active switches, in display order. */
    fun activeKeys(): List<String> = buildList {
        if (yolo) add(KEY_YOLO)
        if (webServer) add(KEY_WEB_SERVER)
        if (debugApi) add(KEY_DEBUG_API)
        if (tunnel) add(KEY_TUNNEL)
    }

    companion object {
        const val KEY_YOLO = "yolo"
        const val KEY_WEB_SERVER = "web_server"
        const val KEY_DEBUG_API = "debug_api"
        const val KEY_TUNNEL = "tunnel"
    }
}

/** What the risk status entry should do after observing a new [RiskStatus]. */
enum class RiskNotice {
    None,
    ShowSilently,
    AnnounceExpanded,
    AnnounceOff,
}

/**
 * Maps a status change to a notice. The first observation never alerts; later
 * alerts fire only when the active set expands or clears completely, never
 * per tool call.
 */
fun riskNoticeFor(previous: RiskStatus?, current: RiskStatus): RiskNotice = when {
    previous == null -> if (current.anyActive) RiskNotice.ShowSilently else RiskNotice.None
    previous == current -> RiskNotice.None
    previous.anyActive && !current.anyActive -> RiskNotice.AnnounceOff
    current.anyActive && (!previous.anyActive || current.isExpansionOf(previous)) ->
        RiskNotice.AnnounceExpanded
    current.anyActive -> RiskNotice.ShowSilently
    else -> RiskNotice.None
}

/**
 * Single visible entry for the switches in [RiskStatus]: while any of them is
 * on, one ongoing notification lists exactly which ones are active and offers
 * a turn-all-off action. The notification only updates when the set changes,
 * never per tool call. It is a reminder surface, not a gate: turning a switch
 * on stays the user's own action, and nothing outside the app can dismiss or
 * alter this notification (the receiver is not exported).
 */
class RiskStatusNotifier(
    private val context: Context,
    private val scope: CoroutineScope,
    private val toolApprovalPreferences: ToolApprovalPreferences,
    private val webServerManager: WebServerManager,
    private val debugApiManager: DebugApiManager,
    private val cleartextApprovalStore: CleartextApprovalStore,
) {
    fun start() {
        createChannel()
        scope.launch {
            var previous: RiskStatus? = null
            combine(
                combine(
                    toolApprovalPreferences.globalYoloFlow,
                    webServerManager.state,
                    debugApiManager.running,
                    TsnetBridge.desiredRunningFlow,
                    combine(
                        combine(
                            cleartextApprovalStore.alwaysApprovedFlow,
                            cleartextApprovalStore.sessionApproved,
                        ) { always, session -> (always + session).sorted() },
                        combine(
                            toolApprovalPreferences.alwaysAllowFlow,
                            ToolApprovalAllowList.grantsFlow,
                        ) { always, session -> always to session },
                    ) { hosts, grants -> hosts to grants },
                ) { yolo, web, debug, tunnel, hostsAndGrants ->
                    val (cleartextHosts, grants) = hostsAndGrants
                    RiskStatus(
                        yolo = yolo,
                        webServer = web.isRunning,
                        debugApi = debug,
                        tunnel = tunnel,
                        cleartextHosts = cleartextHosts,
                        alwaysAllowTools = grants.first,
                        sessionAllowGrants = grants.second,
                    )
                },
                me.rerere.rikkahub.data.ai.tools.TaskAuthorization.scopesFlow,
            ) { status, taskScopes ->
                status.copy(taskScopes = taskScopes.map { it.taskRunId }.toSet())
            }.distinctUntilChanged().collect { status ->
                when (riskNoticeFor(previous, status)) {
                    RiskNotice.None -> Unit
                    RiskNotice.ShowSilently -> show(status, alert = false)
                    RiskNotice.AnnounceExpanded -> show(status, alert = true)
                    RiskNotice.AnnounceOff -> {
                        cancel()
                        showOff()
                    }
                }
                previous = status
            }
        }
    }

    private fun createChannel() {
        val channel = NotificationChannelCompat
            .Builder(RISK_STATUS_NOTIFICATION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.getString(R.string.notification_channel_risk_status))
            .setVibrationEnabled(false)
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }

    private fun labelFor(key: String): String = context.getString(
        when (key) {
            RiskStatus.KEY_YOLO -> R.string.risk_status_yolo
            RiskStatus.KEY_WEB_SERVER -> R.string.risk_status_web_server
            RiskStatus.KEY_DEBUG_API -> R.string.risk_status_debug_api
            else -> R.string.risk_status_tunnel
        }
    )

    private fun show(status: RiskStatus, alert: Boolean) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            // The reminder cannot appear without notification permission; surface
            // that visibly instead of failing silently.
            AppLog.w(TAG, "risk status active but notifications are disabled; reminder not shown")
            if (alert) {
                // show() runs on a background scope; the toast must be posted
                // to the main thread or it throws and never appears.
                context.showToastOnMainThread(
                    context.getString(R.string.risk_status_notifications_disabled),
                    Toast.LENGTH_LONG,
                ) { AppLog.w(TAG, "show notifications-disabled toast failed: ${it.message}") }
            }
            return
        }
        val labels = buildList {
            addAll(status.activeKeys().map { labelFor(it) })
            if (status.cleartextHosts.isNotEmpty()) {
                add(
                    context.getString(
                        R.string.risk_status_cleartext,
                        status.cleartextHosts.joinToString(", ") { cleartextApprovalDisplay(it) },
                    ),
                )
            }
            if (status.alwaysAllowTools.isNotEmpty()) {
                add(
                    context.getString(
                        R.string.risk_status_always_allow,
                        status.alwaysAllowTools.size,
                    ),
                )
            }
            if (status.sessionAllowGrants.isNotEmpty()) {
                add(
                    context.getString(
                        R.string.risk_status_session_allow,
                        status.sessionAllowGrants.size,
                    ),
                )
            }
            if (status.taskScopes.isNotEmpty()) {
                add(
                    context.getString(
                        R.string.risk_status_task_scope,
                        status.taskScopes.size,
                    ),
                )
            }
        }.joinToString(", ")
        val openIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP }
        val contentPending = openIntent?.let {
            PendingIntent.getActivity(
                context, REQUEST_OPEN, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val turnOffIntent = Intent(context, RiskStatusReceiver::class.java)
            .setAction(RiskStatusReceiver.ACTION_TURN_ALL_OFF)
        val turnOffPending = PendingIntent.getBroadcast(
            context, REQUEST_TURN_OFF, turnOffIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, RISK_STATUS_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
            .setContentTitle(context.getString(R.string.risk_status_title))
            .setContentText(context.getString(R.string.risk_status_active, labels))
            .setOngoing(true)
            .setOnlyAlertOnce(!alert)
            .setShowWhen(false)
            .setContentIntent(contentPending)
            .addAction(0, context.getString(R.string.risk_status_turn_all_off), turnOffPending)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }.onFailure { AppLog.w(TAG, "show risk status failed: ${it.message}") }
    }

    private fun cancel() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    private fun showOff() {
        // 同 show()：没有通知权限时提醒无法显示，直接返回（不去 notify）。
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val notification = NotificationCompat.Builder(context, RISK_STATUS_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
            .setContentTitle(context.getString(R.string.risk_status_title))
            .setContentText(context.getString(R.string.risk_status_all_off))
            .setAutoCancel(true)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(OFF_NOTIFICATION_ID, notification)
        }.onFailure { AppLog.w(TAG, "show risk status off failed: ${it.message}") }
    }

    companion object {
        const val NOTIFICATION_ID = 2002
        private const val OFF_NOTIFICATION_ID = 2003
        private const val REQUEST_OPEN = 20021
        private const val REQUEST_TURN_OFF = 20022
    }
}

/**
 * Handles the notification's turn-all-off action. Not exported: only the
 * notification's own PendingIntent (same UID) can reach it, so no other app
 * can switch these off or clear the reminder.
 */
class RiskStatusReceiver : BroadcastReceiver(), KoinComponent {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TURN_ALL_OFF) return
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching {
                    val prefs = get<ToolApprovalPreferences>()
                    prefs.setYolo(false)
                    prefs.revokeAll()
                    ToolApprovalAllowList.clearAll()
                }.onFailure { AppLog.w(TAG, "turn off yolo failed: ${it.message}") }
                runCatching { get<DebugApiManager>().setEnabled(false) }
                    .onFailure { AppLog.w(TAG, "turn off debug api failed: ${it.message}") }
                runCatching {
                    get<SettingsStore>().update { settings ->
                        settings.copy(
                            webServerEnabled = false,
                            networkSetting = settings.networkSetting.copy(tailscaleEnabled = false),
                        )
                    }
                }.onFailure { AppLog.w(TAG, "persist switches off failed: ${it.message}") }
                runCatching {
                    appContext.startService(
                        Intent(appContext, WebServerService::class.java)
                            .setAction(WebServerService.ACTION_STOP)
                    )
                }.onFailure { AppLog.w(TAG, "stop web server failed: ${it.message}") }
                runCatching { TsnetBridge.stop() }
                    .onFailure { AppLog.w(TAG, "stop tunnel failed: ${it.message}") }
                runCatching {
                    val cleartextStore = get<CleartextApprovalStore>()
                    cleartextStore.revokeAllSession()
                    cleartextStore.revokeAllAlways()
                }.onFailure { AppLog.w(TAG, "revoke cleartext approvals failed: ${it.message}") }
                val manager = appContext.getSystemService(NotificationManager::class.java)
                manager?.cancel(RiskStatusNotifier.NOTIFICATION_ID)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TURN_ALL_OFF = "me.rerere.rikkahub.action.RISK_STATUS_TURN_ALL_OFF"
    }
}
