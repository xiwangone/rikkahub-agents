package me.rerere.workspace.sandbox

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** 命令环境里注入的公网主机后缀变量名：链接拼法为 `https://<port>-$SANDBOX_HOST`。 */
const val SANDBOX_HOST_ENV = "SANDBOX_HOST"

/** E2B 官方会话域名后缀（服务未回 domain 时的默认值，只对 E2B 档成立）。 */
const val SANDBOX_E2B_DEFAULT_DOMAIN = "e2b.app"

/** 单个沙箱最多登记的端口映射数，防止声明列表无界增长。 */
const val SANDBOX_MAX_DECLARED_PORTS = 16

private val DNS_LABEL = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")
private val HOSTNAME = Regex(
    "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+",
)

/** 校验用户填写的自有反代/隧道域名后缀；非法时抛错明示，不静默改写。 */
fun requireSandboxPublicHostBase(raw: String): String {
    val normalized = raw.trim().lowercase().removePrefix("https://").removePrefix("http://")
        .trimEnd('/')
    require(HOSTNAME.matches(normalized)) {
        "Invalid sandbox public host base: $raw (expected a hostname like sandbox.example.com)"
    }
    return normalized
}

private fun dnsLabelOf(sessionId: String): String? {
    val label = sessionId.lowercase()
    return label.takeIf { DNS_LABEL.matches(it) }
}

/**
 * 公网主机后缀（不含端口）：链接为 `https://<port>-<host>`。
 *
 * - 云档：`<sessionId>.<domain>`；E2B 档 domain 缺失时用官方后缀，
 *   千问/自定义档 domain 未知时返回 null（不编造地址，等服务回 domain）。
 * - 自托管档：`<sessionId>.<publicHostBase>`，publicHostBase 是用户自有
 *   反代/隧道域名；未配置时返回 null（不产生公网地址）。
 * - [allowPublicTraffic] 关闭时一律返回 null。
 */
fun sandboxPublicHost(
    config: SandboxConfig,
    sessionId: String,
    domain: String? = null,
): String? {
    if (!config.allowPublicTraffic) return null
    val label = dnsLabelOf(sessionId) ?: return null
    return when (config.providerType) {
        SandboxProviderType.SELF_HOSTED ->
            config.publicHostBase?.let { base -> "$label.${requireSandboxPublicHostBase(base)}" }

        SandboxProviderType.E2B -> "$label.${domain ?: SANDBOX_E2B_DEFAULT_DOMAIN}"
        SandboxProviderType.QWEN, SandboxProviderType.CUSTOM ->
            domain?.takeIf { it.isNotBlank() }?.let { "$label.$it" }
    }
}

/** 端口公网链接拼法：`https://<port>-<host>`。端口非法直接抛错。 */
fun sandboxPublicUrl(containerPort: Int, host: String): String {
    require(containerPort in 1..65535) { "Invalid container port: $containerPort" }
    require(host.isNotBlank() && host.none { it.isWhitespace() || it == '/' }) {
        "Invalid sandbox public host: $host"
    }
    return "https://$containerPort-$host"
}

/**
 * 命令环境注入：公网开启且主机后缀已知时注入 [SANDBOX_HOST_ENV]，
 * 其余情况不注入。调用方环境里若已有同名变量：
 * 开启时以真实后缀覆盖（防伪造链接），关闭时剔除（防陈旧地址误导）。
 */
fun sandboxCommandEnv(
    callerEnv: Map<String, String>,
    config: SandboxConfig,
    sessionId: String,
    domain: String? = null,
): Map<String, String> {
    val host = sandboxPublicHost(config, sessionId, domain)
    val base = callerEnv - SANDBOX_HOST_ENV
    return if (host == null) base else base + (SANDBOX_HOST_ENV to host)
}

/** 公网开关改动的生效方式。 */
enum class SandboxPublicTrafficChange {
    /** 与当前值相同，无需动作。 */
    NO_CHANGE,

    /** 热生效：自托管档任意时刻、云档会话尚未创建时（创建时带上新值）。 */
    APPLY_HOT,

    /** 云档会话已创建：开关只在创建时生效，改动须重置会话（删文件）。 */
    REQUIRES_RESET,
}

/**
 * 公网开关语义判定（纯函数）：云档创建时生效、改动需重置删文件；
 * 自托管档映射由本机登记控制，可热开关（关闭即断已有映射）。
 */
fun decideSandboxPublicTrafficChange(
    config: SandboxConfig,
    hasSession: Boolean,
    requested: Boolean,
): SandboxPublicTrafficChange = when {
    requested == config.allowPublicTraffic -> SandboxPublicTrafficChange.NO_CHANGE
    config.providerType == SandboxProviderType.SELF_HOSTED ->
        SandboxPublicTrafficChange.APPLY_HOT

    !hasSession -> SandboxPublicTrafficChange.APPLY_HOT
    else -> SandboxPublicTrafficChange.REQUIRES_RESET
}

/** 自托管端口映射（隧道/反代登记）的状态。 */
enum class SandboxTunnelState {
    DISABLED,
    STARTING,
    ACTIVE,
    STOPPING,
    FAILED,
    EXPIRED,
}

/** 隧道映射状态机：只允许表内转移，其余抛错，避免已断映射又被当活跃用。 */
object SandboxTunnelTransitions {
    private val allowed: Map<SandboxTunnelState, Set<SandboxTunnelState>> = mapOf(
        SandboxTunnelState.DISABLED to setOf(SandboxTunnelState.STARTING),
        SandboxTunnelState.STARTING to setOf(
            SandboxTunnelState.ACTIVE,
            SandboxTunnelState.FAILED,
            SandboxTunnelState.STOPPING,
        ),
        SandboxTunnelState.ACTIVE to setOf(
            SandboxTunnelState.STOPPING,
            SandboxTunnelState.EXPIRED,
            SandboxTunnelState.FAILED,
        ),
        SandboxTunnelState.STOPPING to setOf(SandboxTunnelState.DISABLED),
        SandboxTunnelState.FAILED to setOf(
            SandboxTunnelState.STARTING,
            SandboxTunnelState.STOPPING,
            SandboxTunnelState.DISABLED,
        ),
        SandboxTunnelState.EXPIRED to setOf(
            SandboxTunnelState.STARTING,
            SandboxTunnelState.STOPPING,
            SandboxTunnelState.DISABLED,
        ),
    )

    fun canTransition(from: SandboxTunnelState, to: SandboxTunnelState): Boolean =
        from == to || to in allowed.getValue(from)

    fun requireTransition(from: SandboxTunnelState, to: SandboxTunnelState) {
        require(canTransition(from, to)) { "Invalid sandbox tunnel transition: $from -> $to" }
    }
}

/** 一条自托管端口映射的登记结果。 */
data class SandboxTunnelMapping(
    val sessionId: String,
    val containerPort: Int,
    val state: SandboxTunnelState,
    val publicUrl: String? = null,
    /** 失败/过期原因；非空时必须明示给用户，不静默。 */
    val reason: String? = null,
    val lastActiveAtMs: Long = 0,
)

/**
 * 自托管映射的实际登记面：把端口登记到用户自有机器的反代/隧道上，
 * 数据不出自有机器。实现由 provider 提供（经既有 SSH 通道写登记），
 * 单测用 mock 替换。open 失败抛错，调用方记 FAILED 并明示。
 */
interface SandboxTunnelOpener {
    /** 登记映射并返回公网链接；无链接可给时抛错说明原因。 */
    fun open(sessionId: String, containerPort: Int): String

    /** 撤销登记（关闭即断）。撤销失败抛错，调用方记日志明示。 */
    fun close(sessionId: String, containerPort: Int)
}

/**
 * 自托管端口映射登记表：按 (sessionId, port) 管理状态机。
 *
 * 语义：默认无映射；open 成功才 ACTIVE 并给链接；close/闲置过期/
 * 会话暂停终止/公网开关关闭都撤销登记（链接随即失效）；
 * open 失败记 FAILED 带原因，不假装已映射。
 */
class SandboxTunnelRegistry(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mappings = ConcurrentHashMap<Pair<String, Int>, SandboxTunnelMapping>()

    fun mapping(sessionId: String, containerPort: Int): SandboxTunnelMapping? =
        mappings[sessionId to containerPort]

    fun mappingsOf(sessionId: String): List<SandboxTunnelMapping> =
        mappings.values.filter { it.sessionId == sessionId }.sortedBy { it.containerPort }

    /** 开启映射。已 ACTIVE 时直接返回现有登记（幂等，不重复登记）。 */
    fun open(
        sessionId: String,
        containerPort: Int,
        opener: SandboxTunnelOpener,
    ): SandboxTunnelMapping {
        require(containerPort in 1..65535) { "Invalid container port: $containerPort" }
        val key = sessionId to containerPort
        val current = mappings[key]
        if (current?.state == SandboxTunnelState.ACTIVE) {
            val touched = current.copy(lastActiveAtMs = clock())
            mappings[key] = touched
            return touched
        }
        val from = current?.state ?: SandboxTunnelState.DISABLED
        SandboxTunnelTransitions.requireTransition(from, SandboxTunnelState.STARTING)
        mappings[key] = SandboxTunnelMapping(
            sessionId = sessionId,
            containerPort = containerPort,
            state = SandboxTunnelState.STARTING,
            lastActiveAtMs = clock(),
        )
        // 登记面失败形态：IO（SSH 通道）与状态类（公网未开/未配域名）。
        // 两类都记 FAILED 带原因明示，不假装已映射；其余异常照常上抛。
        return try {
            val url = opener.open(sessionId, containerPort)
            val active = SandboxTunnelMapping(
                sessionId = sessionId,
                containerPort = containerPort,
                state = SandboxTunnelState.ACTIVE,
                publicUrl = url,
                lastActiveAtMs = clock(),
            )
            mappings[key] = active
            active
        } catch (e: IOException) {
            recordFailure(key, sessionId, containerPort, e)
        } catch (e: IllegalStateException) {
            recordFailure(key, sessionId, containerPort, e)
        }
    }


    private fun recordFailure(
        key: Pair<String, Int>,
        sessionId: String,
        containerPort: Int,
        failure: Exception,
    ): SandboxTunnelMapping {
        val failed = SandboxTunnelMapping(
            sessionId = sessionId,
            containerPort = containerPort,
            state = SandboxTunnelState.FAILED,
            reason = failure.message ?: failure.javaClass.simpleName,
            lastActiveAtMs = clock(),
        )
        mappings[key] = failed
        return failed
    }

    /** 关闭单条映射（关闭即断）。无登记或已禁用时视为已关闭。 */
    fun close(sessionId: String, containerPort: Int, opener: SandboxTunnelOpener) {
        val key = sessionId to containerPort
        val current = mappings[key] ?: return
        if (current.state == SandboxTunnelState.DISABLED) return
        SandboxTunnelTransitions.requireTransition(current.state, SandboxTunnelState.STOPPING)
        mappings[key] = current.copy(state = SandboxTunnelState.STOPPING)
        try {
            opener.close(sessionId, containerPort)
        } finally {
            mappings[key] = current.copy(
                state = SandboxTunnelState.DISABLED,
                publicUrl = null,
                lastActiveAtMs = clock(),
            )
        }
    }

    /** 关闭某会话全部映射（暂停/终止/重置/关公网开关时调用）。返回关闭条数。 */
    fun closeAll(sessionId: String, opener: SandboxTunnelOpener): Int {
        // EXPIRED/DISABLED 已断，不重复撤销登记。
        val targets = mappingsOf(sessionId).filter {
            it.state == SandboxTunnelState.ACTIVE ||
                it.state == SandboxTunnelState.STARTING ||
                it.state == SandboxTunnelState.FAILED
        }
        targets.forEach { close(sessionId, it.containerPort, opener) }
        return targets.size
    }

    /**
     * 闲置过期：ACTIVE 且超过 [idleMillis] 无活动的映射撤销登记并记
     * EXPIRED（链接失效）。返回本轮过期的映射清单供调用方明示/记日志。
     */
    fun expireIdle(
        nowMs: Long,
        idleMillis: Long,
        opener: SandboxTunnelOpener,
    ): List<SandboxTunnelMapping> {
        if (idleMillis <= 0) return emptyList()
        val due = mappings.values.filter {
            it.state == SandboxTunnelState.ACTIVE && nowMs - it.lastActiveAtMs >= idleMillis
        }
        return due.map { mapping ->
            runCatching { opener.close(mapping.sessionId, mapping.containerPort) }
            val expired = mapping.copy(
                state = SandboxTunnelState.EXPIRED,
                publicUrl = null,
                reason = "idle timeout",
                lastActiveAtMs = nowMs,
            )
            mappings[mapping.sessionId to mapping.containerPort] = expired
            expired
        }
    }

    /** 刷新映射活动时间（会话有活动时调用，避免活跃链接被闲置误断）。 */
    fun touch(sessionId: String, nowMs: Long = clock()) {
        mappingsOf(sessionId)
            .filter { it.state == SandboxTunnelState.ACTIVE }
            .forEach { mappings[sessionId to it.containerPort] = it.copy(lastActiveAtMs = nowMs) }
    }
}

/** 进程内共享的自托管映射登记表（provider 实例短命，登记须跨实例存活）。 */
object SandboxTunnels {
    val registry = SandboxTunnelRegistry()
}
