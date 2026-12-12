package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard
import kotlin.uuid.Uuid

@Serializable
data class McpCommonOptions(
    val enable: Boolean = true,
    val name: String = "",
    val headers: List<Pair<String, String>> = emptyList(),
    val tools: List<McpTool> = emptyList(),
    // Remote OAuth over HTTP can expose credentials; users must explicitly opt in per server.
    val allowInsecureOAuthHttp: Boolean = false,
    val oauth: McpOAuthState? = null,
)

/**
 * OAuth 2.1 授权状态，遵循 MCP 授权规范 (2025-11-25)。
 *
 * 持久化了动态客户端注册结果、授权服务器端点以及令牌，用于对需要
 * OAuth 授权的 MCP Server 注入 `Authorization: Bearer` 请求头并支持刷新。
 */
@Serializable
data class McpOAuthState(
    val enabled: Boolean = false,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val authorizationEndpoint: String? = null,
    val tokenEndpoint: String? = null,
    val registrationEndpoint: String? = null,
    val redirectUri: String? = null,
    val scope: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAt: Long = 0L, // epoch millis, 0 表示未知/不过期
) {
    val isAuthorized: Boolean get() = !accessToken.isNullOrBlank()

    // 脱敏 toString，避免 client_secret / token 随 config 打印到日志
    override fun toString(): String =
        "McpOAuthState(enabled=$enabled, clientId=$clientId, clientSecret=${clientSecret.masked()}, " +
            "authorizationEndpoint=$authorizationEndpoint, tokenEndpoint=$tokenEndpoint, " +
            "registrationEndpoint=$registrationEndpoint, redirectUri=$redirectUri, scope=$scope, " +
            "accessToken=${accessToken.masked()}, refreshToken=${refreshToken.masked()}, expiresAt=$expiresAt)"

    private fun String?.masked(): String = when {
        this == null -> "null"
        isBlank() -> "***"
        else -> "***(${length})"
    }
}

@Serializable
data class McpTool(
    val enable: Boolean = true,
    val name: String = "",
    val description: String? = null,
    val inputSchema: InputSchema? = null,
    // 默认需要审批：新发现工具先弹卡片，用户把开关拨到 false 才放行。
    // 序列化约定（JsonInstant，encodeDefaults=true）：已存 JSON 里该字段是
    // 显式写出的，改默认值不影响存量值；缺失字段的极旧存量落到 true；
    // 用户显式设过 false 的保留 false。
    val needsApproval: Boolean = true
)

@Serializable
sealed class McpServerConfig {
    abstract val id: Uuid
    abstract val commonOptions: McpCommonOptions

    abstract fun clone(
        id: Uuid = this.id,
        commonOptions: McpCommonOptions = this.commonOptions
    ): McpServerConfig

    @Serializable
    @SerialName("sse")
    data class SseTransportServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        val url: String = "",
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }
    }

    @Serializable
    @SerialName("streamable_http")
    data class StreamableHTTPServer(
        override val id: Uuid = Uuid.random(),
        override val commonOptions: McpCommonOptions = McpCommonOptions(),
        val url: String = "",
    ) : McpServerConfig() {
        override fun clone(id: Uuid, commonOptions: McpCommonOptions): McpServerConfig {
            return copy(id = id, commonOptions = commonOptions)
        }
    }
}

/** MCP Server 的连接地址（作为 OAuth 的 canonical resource 标识）。 */
val McpServerConfig.serverUrl: String
    get() = when (this) {
        is McpServerConfig.SseTransportServer -> url
        is McpServerConfig.StreamableHTTPServer -> url
    }

/** MCP Server 名称字符集：英文字母、数字、下划线、连字符（空串不在此判，见保存校验）。 */
fun isValidMcpName(name: String): Boolean =
    name.isEmpty() ||
        name.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-'
        }

/** MCP Server 配置保存校验的失败原因（UI 据此给可见提示，不静默不保存）。 */
enum class McpServerConfigValidationError {
    NAME_BLANK,
    NAME_INVALID,
    URL_INVALID,
}

/**
 * 保存前校验：名称非空且字符集合法，URL 过 [McpUrlGuard]（非空、http/https、
 * 有 host）。UI 交互场景传 headless=false，本机 loopback 地址保持可用。
 * @return 首个失败原因；全部通过返回 null。
 */
fun McpServerConfig.validationError(): McpServerConfigValidationError? = when {
    commonOptions.name.isBlank() -> McpServerConfigValidationError.NAME_BLANK
    !isValidMcpName(commonOptions.name) -> McpServerConfigValidationError.NAME_INVALID
    McpUrlGuard.check(serverUrl, headless = false) is McpUrlGuard.Result.Reject ->
        McpServerConfigValidationError.URL_INVALID
    else -> null
}
