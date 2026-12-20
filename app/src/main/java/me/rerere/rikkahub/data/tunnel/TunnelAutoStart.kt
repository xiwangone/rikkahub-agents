package me.rerere.rikkahub.data.tunnel

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.common.log.ThrottleGate
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.vault.CredentialResolver
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 隧道会话守护：**跟随 App 生命周期**。
 *
 * 边界：
 * - 连接由开关触发 —— 开 = 建连且落盘、关 = 断开且不再自动接；
 * - 进程被划掉 → 隧道随进程消失；下次启动时若开关仍为开，自动接回（本类开头那段）；
 * - 本进程内掉线仍自愈：每 [HEALTH_POLL_MS] 查一次 native 状态，
 *   按 [TunnelRetryPolicy] 退避重连（5s / 15s / 60s / 300s 封顶），
 *   连续失败达上限后停自动重试，网络变化 / 回前台 / 手动开关时恢复，
 *   避免确定性失败时无限唤醒耗电。
 * - **不做进程保活**（无前台服务）：归后台被系统回收时断，重进再连。
 *
 * ⚠ 冷启动恢复为什么不能靠首帧：`settingsFlow` 首帧是 `Settings.dummy()`，代表不了
 * 用户配置（旧实现据此判断开关，会白等一个轮询周期才建连）→ 先 `awaitInitialized()`。
 */
object TunnelAutoStart {
    private const val TAG = "TunnelAutoStart"
    private const val HEALTH_POLL_MS = 30_000L

    /** 前台恢复观察者只注册一次（start 可能被重复调用）。 */
    private val foregroundObserverRegistered = AtomicBoolean(false)

    /**
     * App 回前台时请求清零重试计数：已停自动重试的隧道借此恢复，
     * 退避等待中的也立即重试。观察者注册须在主线程。
     */
    private fun registerForegroundResume() {
        if (!foregroundObserverRegistered.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    TsnetBridge.requestRetryReset("foreground")
                }
            })
        }
    }

    /**
     * 挂起等待重试恢复信号（网络变化 / 回前台 / 手动开关）或用户关掉隧道。
     * 返回恢复原因；用户关掉时返回 null。等待期间零定时唤醒。
     */
    private suspend fun awaitRetryReset(): String? = coroutineScope {
        val reset = async { TsnetBridge.retryResetSignal.first() }
        val turnedOff = async { TsnetBridge.desiredRunningFlow.first { !it } }
        try {
            select {
                reset.onAwait { it }
                turnedOff.onAwait { null }
            }
        } finally {
            reset.cancel()
            turnedOff.cancel()
        }
    }

    // auth key 缺失是配置问题：重试也不会成功，每 30 秒 1 条 w 会刷满缓冲。
    // 首条立即记，其后 1 小时窗口内只计数，放行时在汇总行里带上抑制条数。
    // 本类是 object，门随进程常驻；服务重启不丢节流状态。
    private val authKeyMissingThrottle = ThrottleGate(3_600_000L)

    /**
     * 冷启动恢复：等设置真正加载后再读开关（否则读到 dummy 默认值）。
     * 开关为开且尚未标记时只标记期望运行，实际建连交给 start() 里的退避循环。
     */
    private suspend fun restoreDesiredRunning(settingsStore: SettingsStore) {
        runCatching { settingsStore.awaitInitialized() }
            .onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "restore skipped: settings not initialized: ${it.message}", it)
            }
        val enabled = settingsStore.settingsFlow.value.networkSetting.tailscaleEnabled
        if (enabled && !TsnetBridge.desiredRunning) {
            AppLog.i(TAG, "restore tunnel on app start (enabled=true)")
            TsnetBridge.markDesiredRunning()
        } else {
            // 留痕：区分「开关没落盘」与「已在连」——两者以前都是静默，无法定位。
            AppLog.i(TAG, "restore skipped: enabled=$enabled desired=${TsnetBridge.desiredRunning}")
        }
    }

    /**
     * 一次守护重试失败后的处置：达上限停自动重试并挂起等恢复信号，
     * 未达上限按退避等待（可被恢复信号打断）。
     * 返回 true 表示调用方应清零连续失败计数（已恢复或用户已关掉）。
     */
    private suspend fun onStartFailure(consecutiveFailures: Int, lastFailureMessage: String?): Boolean {
        val retryDelayMs = TunnelRetryPolicy.delayAfterFailure(consecutiveFailures)
        if (retryDelayMs == null) {
            // 达上限：停自动重试，失败状态在设置页可见（retryStopped），
            // 只记这一条汇总；挂起等网络变化 / 回前台 / 手动开关恢复，
            // 等待期间零定时唤醒，不再耗电空转。
            TsnetBridge.publish(
                TunnelState.Failed(
                    reason = lastFailureMessage ?: "start failed",
                    retryStopped = true,
                ),
            )
            AppLog.w(
                TAG,
                "tunnel auto-retry stopped after $consecutiveFailures consecutive " +
                    "failures (last error: $lastFailureMessage); " +
                    "resumes on network change, foreground, or manual toggle",
            )
            val resumeReason = awaitRetryReset()
            if (resumeReason != null) {
                AppLog.i(TAG, "tunnel auto-retry resumed: $resumeReason")
            }
            return true
        }
        // 只记本轮首条失败，其后抑制；达上限与重连成功时各有 1 条汇总/恢复行。
        if (consecutiveFailures == 1) {
            AppLog.w(
                TAG,
                "tunnel reconnect failed, retry in ${retryDelayMs}ms: $lastFailureMessage",
            )
        }
        // 退避等待可被恢复信号打断：网络变化 / 回前台时清零计数立即重试，
        // 不必等满退避；用户关掉隧道时同样立即退出等待（计数由循环顶部清零）。
        val interruptedBy = withTimeoutOrNull(retryDelayMs) { awaitRetryReset() }
        if (interruptedBy != null) {
            AppLog.i(TAG, "tunnel retry backoff interrupted: $interruptedBy")
            return true
        }
        return false
    }

    /** auth key 缺失属配置问题：重试不会成功，只按节流记一条，由调用方进入下一周期。 */
    private suspend fun publishAuthKeyMissing(result: Result<String>) {
        TsnetBridge.publish(
            TunnelState.Failed(result.exceptionOrNull()?.message ?: "auth key unavailable"),
        )
        if (authKeyMissingThrottle.shouldLog()) {
            val suppressed = authKeyMissingThrottle.takeSuppressedCount()
            AppLog.w(
                TAG,
                "tunnel skipped: ${result.exceptionOrNull()?.message}" +
                    if (suppressed > 0) " (+$suppressed suppressed in the last hour)" else "",
            )
        }
    }

    fun start(
        context: Context,
        settingsStore: SettingsStore,
        vaultRepository: CredentialVaultRepository,
    ) {
        val appContext = context.applicationContext
        registerForegroundResume()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // 隧道自启也要过会话授权门（LOCAL_USE 自 df5ad9c71 起必须授权）：自启发生在
            // 应用启动时，若用户尚未完成 vault 授权，`$$` 引用的认证密钥解析失败、
            // 本轮自启按退避重试——这是新语义下的预期行为，不是静默放行。
            val resolver = CredentialResolver(vaultRepository, isAuthorized = { name ->
                me.rerere.rikkahub.data.vault.VaultSessionManager(appContext).hasActiveAuthorization(name)
            })
            restoreDesiredRunning(settingsStore)
            // 连续失败计数：首条失败记 1 条 w，其后抑制；达上限停自动重试时
            // 记 1 条汇总，重连成功时记 1 条恢复行。成功 / 网络变化 / 回前台 /
            // 手动开关都会清零。
            var consecutiveFailures = 0
            var lastFailureMessage: String? = null
            fun resetFailures() {
                consecutiveFailures = 0
                lastFailureMessage = null
            }
            // 隧道恢复：此前有过失败时记 1 条恢复行（无失败时不记），并清零计数。
            fun noteReconnected() {
                if (consecutiveFailures > 0) {
                    AppLog.i(
                        TAG,
                        "tunnel reconnected after $consecutiveFailures failed attempt(s) " +
                            "(last error: $lastFailureMessage)",
                    )
                }
                resetFailures()
            }
            while (true) {
                // 用户没开（或已关、或启动失败回落）：挂起等待期望状态变为 true，平时零定时唤醒。
                if (!TsnetBridge.desiredRunning) {
                    resetFailures()
                    TsnetBridge.desiredRunningFlow.first { it }
                    continue
                }
                if (TsnetBridge.isConnecting) {
                    delay(HEALTH_POLL_MS)
                    continue
                }

                val live = TsnetBridge.status()
                if (live != null && live.startsWith("connected")) {
                    noteReconnected()
                    val ip = live.removePrefix("connected").trim().ifBlank { TsnetBridge.nodeIp.orEmpty() }
                    TsnetBridge.publish(TunnelState.Connected(ip))
                    delay(HEALTH_POLL_MS)
                    continue
                }

                // 掉线或查询失败：先停再按退避重连（native 侧不接受重复 start）。
                TsnetBridge.publish(TunnelState.Offline)
                runCatching { TsnetBridge.resetForReconnect() }
                    .onFailure { AppLog.w(TAG, "reset before reconnect failed: ${it.message}", it) }

                runCatching { settingsStore.awaitInitialized() }
                val network = settingsStore.settingsFlow.value.networkSetting
                val authKeyResult = resolveTunnelAuthKey(resolver, network.tailscaleAuthKey)
                val authKey = authKeyResult.getOrNull()
                if (authKey == null) {
                    publishAuthKeyMissing(authKeyResult)
                    delay(HEALTH_POLL_MS)
                    continue
                }

                val result = TsnetBridge.start(
                    context = appContext,
                    config = TunnelStartConfig(
                        controlURL = network.tailscaleControlUrl.trim(),
                        authKey = authKey,
                        hostname = network.effectiveTunnelHostname,
                        acceptRoutes = network.tailscaleAcceptRoutes,
                        exitNode = network.tailscaleExitNode,
                        advertiseRoutes = network.tailscaleAdvertiseRoutes,
                        ephemeral = network.tailscaleEphemeral,
                        serve = network.tailscaleServe,
                        logUploadEnabled = network.tailscaleLogUploadEnabled,
                    ),
                    keepDesiredOnFailure = true,
                    // 守护重试的失败只由本循环记首条 + 达上限汇总，
                    // 不让桥层每次尝试都记一条 e 刷日志。
                    logFailure = false,
                    signalRetryResetOnSuccess = false,
                )
                if (result.isSuccess) {
                    noteReconnected()
                    delay(HEALTH_POLL_MS)
                    continue
                }
                consecutiveFailures++
                lastFailureMessage = result.exceptionOrNull()?.message
                if (onStartFailure(consecutiveFailures, lastFailureMessage)) {
                    resetFailures()
                }
            }
        }
    }
}
