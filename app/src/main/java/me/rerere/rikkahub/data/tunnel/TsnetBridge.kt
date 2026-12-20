package me.rerere.rikkahub.data.tunnel

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.log.AppLog
import tsnetlib.Tsnetlib
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 隧道对外状态：**单一来源** —— 由 [TsnetBridge] 与守护循环写回，UI 只读。
 * 页面不再自己拼状态字符串，也不轮询 native（每次查询是一次 LocalAPI 往返）。
 */
sealed interface TunnelState {
    /** 未开启：进程刚起、用户关掉、或启动失败后回落。 */
    data object Off : TunnelState

    /** 正在建连。 */
    data object Connecting : TunnelState

    /** 已连上，[ip] 为本节点 tailnet 地址。 */
    data class Connected(val ip: String) : TunnelState

    /** 后端掉线，守护正按退避重连。 */
    data object Offline : TunnelState

    /**
     * 启动失败，[reason] 为原因。
     * [retryStopped] 为 true 表示连续失败已达上限、守护已停自动重试，
     * 等网络变化 / 回前台 / 手动开关恢复；设置页据此显示恢复提示。
     */
    data class Failed(val reason: String, val retryStopped: Boolean = false) : TunnelState
}

/**
 * 内嵌 Tailscale（tsnet）隧道的最小封装。
 *
 * 设计边界：
 * - **控制面与认证密钥由调用方传入**，不写死任何服务地址（自建 Headscale / 公共 Tailscale 均可）；
 * - 只做 per-app 代理（把 tailnet 目标映射到 127.0.0.1 端口），**不注册 VpnService**
 *   ⇒ 系统路由与 DNS 完全不动，其他 App 不受影响；
 * - native 库 `libgojni.so` 由 gomobile bind 生成，**不入仓**（见 app/.gitignore）；
 * - Android 上进程枚举不到网络接口，接口列表与默认出口由 [TsnetPathMonitor] 从 Java 层喂给 native。
 *
 * 调用约定：所有方法都是 suspend + Result，失败不抛给 UI 层。
 */
@Suppress("TooManyFunctions")
/**
 * 一次建连所需的全部隧道参数（聚成对象，避免参数列表持续膨胀）。
 * 定义在文件顶层：TunnelAutoStart / 设置页 / 聊天页面板都要构造它。
 */
data class TunnelStartConfig(
    val controlURL: String,
    val authKey: String,
    val hostname: String,
    val acceptRoutes: Boolean = false,
    val exitNode: String = "",
    val advertiseRoutes: String = "",
    val ephemeral: Boolean = false,
    val serve: String = "",
    /** 向官方日志服务上报客户端日志；默认关，下次启动时生效。 */
    val logUploadEnabled: Boolean = false,
)

object TsnetBridge {
    private const val TAG = "TsnetBridge"

    /** native status() 的连接前缀；其余取值（如 "offline"）一律不是可用地址。 */
    private const val CONNECTED_PREFIX = "connected"

    private val _state = MutableStateFlow<TunnelState>(TunnelState.Off)

    /** 供 UI 订阅的实时状态。 */
    val state: StateFlow<TunnelState> = _state

    /** 状态写回（start / stop 与守护循环用）。 */
    internal fun publish(next: TunnelState) {
        _state.value = next
    }

    /**
     * 重试恢复信号：网络变化 / App 回前台 / 手动开关恢复时发出，
     * 守护循环收到后清零连续失败计数并立即重试（或从停重试状态恢复）。
     * 只缓冲 1 条且新信号覆盖旧信号，多个触发源合并成一次恢复。
     */
    private val _retryResetSignal = MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val retryResetSignal: SharedFlow<String> = _retryResetSignal

    /**
     * 请求清零重试计数。仅在失败状态（退避等待或已停自动重试）时才发出，
     * 已连接 / 未开启时直接丢弃，避免信号滞留到下一轮退避被误消费。
     */
    internal fun requestRetryReset(reason: String) {
        if (_state.value is TunnelState.Failed) {
            _retryResetSignal.tryEmit(reason)
        }
    }

    /** 隧道当前是否在运行。 */
    @Volatile
    var isRunning: Boolean = false
        private set

    /**
     * 用户是否已开启隧道（本进程存活期内的期望状态）。
     * 与 [isRunning] 区分：掉线自动重连需先关闭旧 native 实例再重新建连，
     * 期间 [isRunning] 暂时为 false，但 [desiredRunning] 仍为 true，守护协程才能继续按退避周期重试。
     */
    private val _desiredRunning = MutableStateFlow(false)
    val desiredRunningFlow: StateFlow<Boolean> = _desiredRunning

    var desiredRunning: Boolean
        get() = _desiredRunning.value
        private set(value) {
            _desiredRunning.value = value
        }

    /**
     * 供 SSH 拨号解析域名用：由 App 启动后注入，复用 `HostOverrideDns`
     * （tailnet 域名合成 + App 内独立 DoH/DoT，绕开手机系统 DNS）。
     * 未注入时回退到系统 DNS，行为与以前一致。
     */
    @Volatile
    var dnsLookup: ((String) -> List<java.net.InetAddress>)? = null

    /** 本节点在 tailnet 中的 IP（如 100.64.0.5）；未启动时为 null。 */
    @Volatile
    var nodeIp: String? = null
        private set

    /**
     * 是否正在建连握手期间。守护协程据此避让，不把进行中的首次连接误判成掉线重连。
     */
    @Volatile
    var isConnecting: Boolean = false
        private set

    /** 同一目标复用已建的本地代理端口，避免每次连接都新建监听。 */
    private val proxyCache = ConcurrentHashMap<String, Int>()

    /** 串行化 start / stop / resetForReconnect：native 侧是单例，并发进入会互相踩状态。 */
    private val lifecycleMutex = Mutex()

    /**
     * 启动隧道并等待拿到 tailnet IP。
     *
     * @param controlURL 协调服务器地址，如 `https://login.example.com`；空串交给底层默认行为
     * @param authKey preauth key（`tskey-auth-...`）
     * @param hostname 节点在 tailnet 中显示的名字
     * @param acceptRoutes 是否接受对端广播的子网路由（由 native 在启动时应用，tailscale 默认开）
     * @param exitNode 出口节点的 tailnet IP，空串表示不设
     * @param advertiseRoutes 向安全内网发布的网段（逗号分隔 CIDR），空串表示不发布
     * @param ephemeral 临时节点：进程消失后控制面自动移除该设备（首次注册才生效）
     * @param keepDesiredOnFailure 掉线自愈重连时传 true，保留 [desiredRunning] 以便后续退避周期继续重试
     * @param logFailure 失败时是否在本层记 e 日志；守护重试传 false，由守护循环
     *   只记首条失败与达上限汇总，避免每次尝试刷一条
     * @param signalRetryResetOnSuccess 手动启动成功且此前已停自动重试时，通知守护
     *   循环清零计数恢复健康轮询；守护自己的重试传 false，避免信号滞留
     */
    suspend fun start(
        context: Context,
        config: TunnelStartConfig,
        keepDesiredOnFailure: Boolean = false,
        logFailure: Boolean = true,
        signalRetryResetOnSuccess: Boolean = true,
    ): Result<String> = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            val wasRetryStopped = (_state.value as? TunnelState.Failed)?.retryStopped == true
            desiredRunning = true
            isConnecting = true
            try {
                runCatching {
                    nodeIp?.takeIf { isRunning }?.let { return@runCatching it }
                    publish(TunnelState.Connecting)
                    proxyCache.clear()
                    Tsnetlib.touch() // 触发 native 库加载
                    val stateDir = File(context.filesDir, "tsnet").apply { mkdirs() }.absolutePath
                    // 必须在拉起 server 之前开始喂接口：Android 上 native 侧枚举不到任何接口，
                    // 网络监视要靠这里注册的快照回调才能启动。失败只记日志，不影响启动。
                    runCatching { TsnetPathMonitor.start(context) }
                        .onFailure { AppLog.w(TAG, "path monitor start failed: ${it.message}", it) }
                    // 临时节点标记必须在拉起 server 之前写进 native（tsnet 只在注册时读）。
                    runCatching { Tsnetlib.setEphemeral(config.ephemeral) }
                        .onFailure { AppLog.e(TAG, "setEphemeral(${config.ephemeral}) failed: ${it.message}", it) }
                    // 日志上报开关必须在拉起 server 之前写进 native（启动时读）。
                    // 旧 native 库没有该导出时调用会抛 UnsatisfiedLinkError，
                    // 捕获后记日志：开关在重编 native 库前不生效，不阻断建连。
                    runCatching { Tsnetlib.setLogUploadEnabled(config.logUploadEnabled) }
                        .onFailure {
                            AppLog.e(
                                TAG,
                                "setLogUploadEnabled(${config.logUploadEnabled}) failed: ${it.message}",
                                it,
                            )
                        }
                    // 子网路由与出口节点由 native 在启动阶段写进 prefs：tailscale 的 RouteAll
                    // 默认为开，不能等启动回来再改（那样开隧道瞬间就把对端网段接进来了）。
                    val ip = Tsnetlib.start(
                        config.controlURL,
                        config.authKey,
                        config.hostname,
                        config.acceptRoutes,
                        config.exitNode,
                        config.advertiseRoutes,
                        stateDir,
                    )
                    nodeIp = ip
                    // Serve：把本机回环端口暴露到 tailnet（格式 tailnetPort:localPort）。
                    applyServe(config.serve)
                    isRunning = true
                    publish(TunnelState.Connected(ip))
                    if (wasRetryStopped && signalRetryResetOnSuccess) {
                        _retryResetSignal.tryEmit("manual-start")
                    }
                    AppLog.i(TAG, "tunnel up: ip=$ip")
                    ip
                }.onFailure { e ->
                    // native 报 "already running" = 上一次 start 已成功、只是重连流程把 isRunning 重置了。
                    // 不能当失败处理：否则 isRunning 永久停在 false，proxyToBlocking() 会一律
                    // `if (!isRunning) return null` 放行直连，tailnet 目标（100.64.0.0/10）必然超时，
                    // 同时 UI 被 publish(Failed) 显示成"未连接"（隧道其实连着）。
                    // 以底层 status 为准恢复状态。
                    if (e.message?.contains("already running", ignoreCase = true) == true) {
                        // status() 在未连上时返回 "offline"（不是 null）——直接 removePrefix 会把
                        // "offline" 当成 IP，从而 publish(Connected("offline"))、isRunning=true，
                        // 代理随后向死隧道拨号。必须要求前缀确实是 connected 且后面还有地址。
                        val rawStatus = runCatching { Tsnetlib.status() }.getOrNull()?.trim()
                        val ip = rawStatus
                            ?.takeIf { it.length > CONNECTED_PREFIX.length && it.startsWith(CONNECTED_PREFIX, ignoreCase = true) }
                            ?.substring(CONNECTED_PREFIX.length)
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        if (ip != null) {
                            nodeIp = ip
                            isRunning = true
                            publish(TunnelState.Connected(ip))
                            if (wasRetryStopped && signalRetryResetOnSuccess) {
                                _retryResetSignal.tryEmit("manual-start")
                            }
                            AppLog.i(TAG, "tunnel already running, state recovered: ip=$ip")
                            return@onFailure
                        }
                    }
                    // 用户主动开启且确实没连上：回落成"未开启"，守护协程不再空转重试；
                    // 掉线自愈路径（keepDesiredOnFailure）保留期望状态，交给退避周期继续重试。
                    if (!isRunning && !keepDesiredOnFailure) {
                        desiredRunning = false
                    }
                    publish(TunnelState.Failed(e.message ?: e::class.simpleName ?: "start failed"))
                    if (logFailure) {
                        AppLog.e(TAG, "tunnel start failed: ${e.message}", e)
                    }
                }
            } finally {
                isConnecting = false
            }
        }
    }

    /** 解析 "tailnetPort:localPort" 并暴露到 tailnet；空/非法则静默跳过（不阻断建连）。 */
    private fun applyServe(spec: String) {
        val parts = spec.trim().split(":")
        if (parts.size != 2) return
        val tailnetPort = parts[0].trim().toIntOrNull() ?: return
        val localPort = parts[1].trim().toIntOrNull() ?: return
        if (tailnetPort <= 0 || localPort <= 0) return
        runCatching { Tsnetlib.listenForward(tailnetPort.toLong(), localPort.toLong()) }
            .onFailure { AppLog.e(TAG, "serve $tailnetPort->$localPort failed: ${it.message}", it) }
    }

    /**
     * 冷启动恢复：仅标记「期望运行」，建连交给守护循环（它带 authKey 解析与退避）。
     * 与 [start] 的区别：这里不碰隧道状态机，避免与并发建连抢 [lifecycleMutex]。
     */
    internal fun markDesiredRunning() {
        desiredRunning = true
    }

    /**
     * 查询 native 侧的真实连接状态。
     *
     * @return `connected <tailnet IP>` / `offline` / null（未运行或查询失败）
     */
    suspend fun status(): String? = withContext(Dispatchers.IO) {
        if (!isRunning) return@withContext null
        runCatching { Tsnetlib.status() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    /** 用户主动停止隧道：清空期望状态并释放全部本地代理端口缓存。 */
    suspend fun stop(): Result<Unit> = withContext(Dispatchers.IO) {
        // 先落期望状态：即使锁被 start 握手占着，守护循环看到 false 也不会再重连。
        desiredRunning = false
        // stop 等锁上限（3.0.3 核查隐患 #1）：native Tsnetlib.start 握手可长时间阻塞，
        // 无超时的 withLock 会让「停止」按钮感知上无响应。等不到锁就先回 UI。
        val acquired = withTimeoutOrNull(STOP_LOCK_TIMEOUT_MS) { lifecycleMutex.lock() } != null
        try {
            if (acquired) {
                performStop()
            } else {
                // 握手占着锁：立即按「已停」回状态，真正的 native 停止由排队协程
                // 在握手结束后补做（无论握手成败，收尾都归 performStop）。
                proxyCache.clear()
                publish(TunnelState.Off)
                AppLog.i(TAG, "tunnel stop: start handshake holds the lifecycle lock, native stop deferred")
                deferredStopScope.launch { lifecycleMutex.withLock { performStop() } }
            }
            Result.success(Unit)
        } finally {
            if (acquired) lifecycleMutex.unlock()
        }
    }

    /** stop 等锁超时（毫秒）：超过即先回 UI，native 停止转排队补做。 */
    private const val STOP_LOCK_TIMEOUT_MS = 3_000L

    /** 排队停止用的独立作用域：不阻塞调用方（UI），也不依赖调用协程的生命周期。 */
    private val deferredStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 停止的公共收尾（持锁调用）：停探测、停 native、按「已停」清本端状态。 */
    private suspend fun performStop(): Result<Unit> = runCatching {
        proxyCache.clear()
        if (!isRunning) {
            publish(TunnelState.Off)
            return@runCatching
        }
        // 先停探测，避免回调打到正在关闭的 server 上。
        runCatching { TsnetPathMonitor.stop() }
            .onFailure { AppLog.w(TAG, "path monitor stop failed: ${it.message}", it) }
        try {
            Tsnetlib.stop()
        } finally {
            // 停 native 是尽力而为：无论成功与否，本端状态都按"已停"算，
            // 否则 isRunning 残留 true，下次 start 会直接返回旧 IP 而不真建连。
            isRunning = false
            nodeIp = null
        }
        publish(TunnelState.Off)
        AppLog.i(TAG, "tunnel stopped")
    }.onFailure { AppLog.e(TAG, "tunnel stop failed: ${it.message}", it) }

    /**
     * 守护协程掉线重连前的底层复位：保留 [desiredRunning] = true，
     * 仅停止已失效的 native 实例并清空旧本地代理端口缓存。
     */
    internal suspend fun resetForReconnect(): Result<Unit> = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            runCatching {
                proxyCache.clear()
                if (!isRunning) return@runCatching
                runCatching { TsnetPathMonitor.stop() }
                    .onFailure { AppLog.w(TAG, "path monitor stop failed: ${it.message}", it) }
                try {
                    Tsnetlib.stop()
                } finally {
                    // 同 stop()：无论 native 停没停成，本端状态都按"已停"算，
                    // 否则 isRunning 残留 true，守护重连会误判成已在跑。
                    isRunning = false
                    nodeIp = null
                }
                publish(TunnelState.Offline)
            }.onFailure { AppLog.e(TAG, "tunnel resetForReconnect failed: ${it.message}", it) }
        }
    }

    /**
     * 把 tailnet 内的 [host]:[port] 映射成本地端口。
     * 返回本地端口号，调用方连 `127.0.0.1:<port>` 即可；不进隧道时不要去碰这些目标。
     */
    /** 接受 peer 广播的子网路由（Prefs.RouteAll）；默认关，避免把对端 LAN 拉进 tailnet。 */
    suspend fun setAcceptRoutes(on: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { Tsnetlib.setAcceptRoutes(on) }
            .onFailure { AppLog.e(TAG, "setAcceptRoutes($on) failed: ${it.message}", it) }
    }

    /** 临时节点：下次启动时生效（控制面在进程消失后自动移除该设备）。 */
    suspend fun setEphemeral(on: Boolean): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { Tsnetlib.setEphemeral(on) }
            .onFailure { AppLog.e(TAG, "setEphemeral($on) failed: ${it.message}", it) }
    }

    /** 把本机某个回环端口暴露到 tailnet 内（tailnetPort → 127.0.0.1:localPort）。 */
    suspend fun listenForward(tailnetPort: Int, localPort: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { Tsnetlib.listenForward(tailnetPort.toLong(), localPort.toLong()) }
            .onFailure { AppLog.e(TAG, "listenForward($tailnetPort->$localPort) failed: ${it.message}", it) }
    }

    /** 出口节点：传 peer 的 Tailscale IP，空串关闭；LAN 直连保持可用。 */
    suspend fun setExitNode(ip: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { Tsnetlib.setExitNode(ip) }
            .onFailure { AppLog.e(TAG, "setExitNode($ip) failed: ${it.message}", it) }
    }

    /** 节点与 peer 列表（JSON）：running / IP / 域名 / peers / acceptRoutes / exitNodeIP。 */
    suspend fun statusJson(): String? = withContext(Dispatchers.IO) {
        runCatching { Tsnetlib.statusJSON() }
            .onFailure { AppLog.e(TAG, "statusJSON failed: ${it.message}", it) }
            .getOrNull()
    }

    /**
     * 对尾网地址发一次 TSMP Ping，返回往返时延（毫秒）。
     * 阻塞调用（Go 侧 10 秒预算），调用方须自行包 withTimeoutOrNull。
     */
    suspend fun pingPeerBlocking(ip: String): Result<Long> = withContext(Dispatchers.IO) {
        runCatching { Tsnetlib.pingPeer(ip) }
            .onFailure { AppLog.e(TAG, "pingPeer($ip) failed: ${it.message}", it) }
    }

    /** 退出登录：服务端使该节点失效，随后停止隧道。 */
    /**
     * 退出登录：与 [stop] 同口径收尾 —— 必须清掉 desiredRunning，否则守护循环
     * 见它仍为 true 会用 prefs 里的存量密钥 30 秒内重新 start()，用户点的登出被静默抵消。
     */
    suspend fun logout(): Result<Unit> = withContext(Dispatchers.IO) {
        lifecycleMutex.withLock {
            desiredRunning = false
            runCatching {
                proxyCache.clear()
                if (isRunning) {
                    runCatching { TsnetPathMonitor.stop() }
                        .onFailure { AppLog.w(TAG, "path monitor stop failed: ${it.message}", it) }
                }
                try {
                    Tsnetlib.logout()
                } finally {
                    // 同 stop()：无论 native 注销成没成，本端状态都按"已退"算，
                    // 否则 isRunning 残留 true，下次 start 会直接返回旧 IP。
                    isRunning = false
                    nodeIp = null
                }
                publish(TunnelState.Off)
            }.onFailure { AppLog.e(TAG, "logout failed: ${it.message}", it) }
        }
    }

    suspend fun proxyTo(host: String, port: Int): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            check(isRunning) { "tunnel not running" }
            val key = "${host.trim().lowercase()}:$port"
            proxyCache[key]?.let { return@runCatching it }
            Tsnetlib.startProxy(host.trim(), port.toLong()).toInt().also { proxyCache[key] = it }
        }.onFailure { AppLog.e(TAG, "proxy $host:$port failed: ${it.message}", it) }
    }

    suspend fun stopProxy(localPort: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            proxyCache.entries.removeIf { it.value == localPort }
            Tsnetlib.stopProxy(localPort.toLong())
        }.onFailure { AppLog.e(TAG, "stopProxy $localPort failed: ${it.message}", it) }
    }

    /**
     * 目标是否属于 Tailnet 路由范围：
     * - Tailscale IPv4 CGNAT：`100.64.0.0/10`（`100.(64..127).(0..255).(0..255)`）
     * - Tailscale IPv6 ULA：`fd7a:115c:a1e0::/48`
     * - Tailscale MagicDNS 域名：`*.ts.net` 或 `*.beta.tailscale.net`
     */
    fun isTailnetAddress(host: String): Boolean {
        val clean = host.trim().removeSurrounding("[", "]").trimEnd('.').lowercase()
        if (clean.isEmpty()) return false
        if (isTailnetMagicDnsHost(clean)) return true
        if (clean.startsWith("fd7a:115c:a1e0:")) return true
        val parts = clean.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        val c = parts[2].toIntOrNull() ?: return false
        val d = parts[3].toIntOrNull() ?: return false
        return a == 100 && b in 64..127 && c in 0..255 && d in 0..255
    }


    /**
     * 同步版代理（供 JSch 与 OkHttp [TsnetSocketFactory] 调用）：隧道未运行时返回 null。
     */
    fun proxyToBlocking(host: String, port: Int): Int? {
        if (!isRunning) return null
        val cleanHost = host.trim().removeSurrounding("[", "]")
        val key = "${cleanHost.lowercase()}:$port"
        proxyCache[key]?.let { return it }
        return runCatching {
            Tsnetlib.startProxy(cleanHost, port.toLong()).toInt().also { proxyCache[key] = it }
        }.getOrNull()
    }

    /**
     * 把隧道能力接到 workspace 的 SSH 层（App 启动时调一次）。
     * 只有「隧道在跑 + 目标是 tailnet 网段/域名」才接管，其余一律原样放行。
     */
    fun installSshRouter() {
        me.rerere.workspace.ssh.TunnelRouter.install { host, port ->
            if (!isRunning) return@install null
            // 与 HTTP 侧（[TsnetSocketFactory]）走**同一个**判定入口，避免两套逻辑漂移。
            val target = tailnetDialTarget(host)
            if (target != null) {
                proxyToBlocking(target, port)?.let { local -> "127.0.0.1" to local }
            } else {
                null
            }
        }
    }
}

/** 是否为 Tailnet MagicDNS 域名（供 DNS 层在隧道开启时合成占位地址交给 [TsnetSocketFactory] 拨号）。 */
fun isTailnetMagicDnsHost(host: String): Boolean {
    val clean = host.trim().trimEnd('.').lowercase()
    return clean.endsWith(".ts.net") || clean.endsWith(".beta.tailscale.net")
}

/**
 * 把 [host] 解析成 tailnet 内的 IP（`100.64.0.0/10` / `fd7a:115c:a1e0::/48`），解析不到返回 null。
 *
 * 用途：SSH 拨号时判断「这个域名要不要走隧道」。**刻意不按域名后缀白名单** —— 自建控制面
 * （headscale 系，各自的 MagicDNS 后缀不同，如 `<name>.c.<provider-domain>`）写死后换个
 * 服务商 / 加第二个控制面就失效；改成「解析结果落在 tailnet 段才算」，与域名长什么样无关。
 *
 * 纯 IP 字面量不再做 DNS（直接走 [isTailnetAddress]）；解析异常 / 超时一律返回 null，
 * 调用方按原目标直连（fail-open：隧道出问题不能把 SSH 本身拖垮）。
 */
/**
 * 「这个 host 要不要交给隧道」的**唯一**判定入口：HTTP 侧 [TsnetSocketFactory] 与 SSH 侧
 * `TunnelRouter` 共用，避免两处各写一套后漂移。返回实际拨号目标；null = 不接管（直连）。
 */
fun tailnetDialTarget(host: String): String? {
    val clean = host.trim().trimEnd('.').removeSurrounding("[", "]")
    if (clean.isEmpty()) return null
    if (TsnetBridge.isTailnetAddress(clean)) return clean
    if (isTailnetMagicDnsHost(clean)) return clean
    return resolveTailnetTarget(clean)
}

internal fun resolveTailnetTarget(host: String): String? {
    val clean = host.trim().trimEnd('.').removeSurrounding("[", "]")
    if (clean.isEmpty()) return null
    // 只负责「非 IP、非 ts.net」的域名：用 App DNS（HostOverrideDns，含独立 DoH/DoT）解析，
    // 结果落在 tailnet 段才接管 —— 不依赖域名后缀，换控制面 / 加第二个控制面都适用。
    val addrs = TsnetBridge.dnsLookup?.let { fn -> runCatching { fn(clean) }.getOrNull() }
        ?: runCatching { java.net.InetAddress.getAllByName(clean).toList() }.getOrNull()
        ?: return null
    return addrs.firstOrNull { addr ->
        TsnetBridge.isTailnetAddress(addr.hostAddress?.substringBefore('%').orEmpty())
    }?.hostAddress?.substringBefore('%')
}
