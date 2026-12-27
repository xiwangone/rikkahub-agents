package me.rerere.workspace.sandbox

import me.rerere.workspace.WorkspaceCommandResult

/** 沙箱会话状态。LOST 表示服务侧已回收该会话，文件可能已不存在。 */
enum class SandboxSessionState {
    CREATING,
    RUNNING,
    PAUSED,
    TERMINATED,
    LOST,
}

/** 会话实际拿到的隔离级别。降级时 [SandboxSession.degradedReason] 必须写明原因。 */
enum class SandboxIsolation {
    DOCKER,
    PROOT,
    DIRECTORY,
}

data class SandboxSession(
    val id: String,
    val workspaceId: String,
    val state: SandboxSessionState,
    val isolation: SandboxIsolation? = null,
    /** 隔离降级原因；为 null 表示按预期级别运行，不静默降级。 */
    val degradedReason: String? = null,
    val createdAtMs: Long = 0,
    val lastActiveAtMs: Long = 0,
)

/** 端口映射声明。publicUrl 为空表示未对外公开（allowPublicTraffic 关闭时的常态）。 */
data class SandboxPortMapping(
    val containerPort: Int,
    val hostPort: Int? = null,
    val publicUrl: String? = null,
    /** 自托管映射状态（云档为空）；非 ACTIVE 时 publicUrl 为空、reason 明示。 */
    val tunnelState: SandboxTunnelState? = null,
    val reason: String? = null,
) {
    init {
        require(containerPort in 1..65535) { "Invalid container port: $containerPort" }
        hostPort?.let { require(it in 1..65535) { "Invalid host port: $it" } }
    }
}

/**
 * 会话已被服务侧回收（闲置过期、配额清理或宿主侧被删）。
 *
 * 语义：明示给用户、**不自动重跑**——命令可能已执行过一半、文件可能已丢失，
 * 静默新建会话重跑会把「结果未知」伪装成「执行成功」。恢复须由用户显式重置会话。
 */
class SandboxLostException(
    val sessionId: String,
    message: String = "Sandbox session is lost and was not restarted automatically: $sessionId",
) : IllegalStateException(message)

/** 会话状态机：只允许表内转移，其余抛错，避免暂停/终止后又被当运行中用。 */
object SandboxSessionTransitions {
    private val allowed: Map<SandboxSessionState, Set<SandboxSessionState>> = mapOf(
        SandboxSessionState.CREATING to setOf(
            SandboxSessionState.RUNNING,
            SandboxSessionState.TERMINATED,
            SandboxSessionState.LOST,
        ),
        SandboxSessionState.RUNNING to setOf(
            SandboxSessionState.PAUSED,
            SandboxSessionState.TERMINATED,
            SandboxSessionState.LOST,
        ),
        SandboxSessionState.PAUSED to setOf(
            SandboxSessionState.RUNNING,
            SandboxSessionState.TERMINATED,
            SandboxSessionState.LOST,
        ),
        SandboxSessionState.TERMINATED to emptySet(),
        SandboxSessionState.LOST to emptySet(),
    )

    fun canTransition(from: SandboxSessionState, to: SandboxSessionState): Boolean =
        from == to || to in allowed.getValue(from)

    fun requireTransition(from: SandboxSessionState, to: SandboxSessionState) {
        require(canTransition(from, to)) { "Invalid sandbox session transition: $from -> $to" }
    }
}

/**
 * 通用云沙箱接口：会话生命周期 + 文件读写 + 命令执行 + 端口映射声明。
 *
 * 方法都是阻塞 IO，调用方负责切到 IO 线程，与 WorkspaceBackend 同口径。
 * 路径为会话工作目录内的相对路径；越出会话目录的路径必须拒绝。
 * 会话丢失时各方法抛 [SandboxLostException]，不自动新建会话顶替。
 */
interface CloudSandboxProvider {
    val type: SandboxProviderType

    fun createSession(workspaceId: String, config: SandboxConfig): SandboxSession

    /** 暂停会话保文件（停容器/标记暂停），恢复后文件仍在。 */
    fun pauseSession(sessionId: String): SandboxSession

    fun resumeSession(sessionId: String): SandboxSession

    /** 终止会话并删除其文件。会话已不存在时视为已终止，不抛错。 */
    fun terminateSession(sessionId: String)

    fun sessionState(sessionId: String): SandboxSessionState

    fun readFile(sessionId: String, path: String): ByteArray

    fun writeFile(sessionId: String, path: String, bytes: ByteArray)

    fun execute(
        sessionId: String,
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray? = null,
        env: Map<String, String> = emptyMap(),
    ): WorkspaceCommandResult

    /**
     * 声明一个会话内端口的映射。allowPublicTraffic 关闭时只登记声明、
     * 不产生公网地址（publicUrl 为空）；开启时返回可打开的地址。
     */
    fun declarePortMapping(sessionId: String, containerPort: Int): SandboxPortMapping

    /** 关闭会话全部端口映射（暂停/终止/关公网开关时，链接随即失效）。 */
    fun closePortMappings(sessionId: String) = Unit
}
