package me.rerere.workspace.sandbox

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 沙箱服务提供方类型。SELF_HOSTED 跑在用户自有机器上，其余为外部服务预留档位。 */
enum class SandboxProviderType {
    SELF_HOSTED,
    E2B,
    QWEN,
    CUSTOM,
}

/** 沙箱配置缺失或解析失败。调用方必须明示给用户，不回退到其他工作区类型。 */
class SandboxConfigException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * 沙箱工作区的持久化配置，以 JSON 存在 workspaces.sandbox_config 列。
 *
 * [apiKeyRef] 只存凭证库引用名（`$$NAME` 形式），不存明文：本列随备份导出，
 * 明文进列等于每份备份都变成凭据副本。建连时由调用方经凭证库解析。
 * [allowPublicTraffic] 默认关：开启后沙箱内服务端口可被公网直达，
 * 链接无鉴权、知道地址即可访问，必须由用户显式开启。
 */
@Serializable
data class SandboxConfig(
    val providerType: SandboxProviderType = SandboxProviderType.SELF_HOSTED,
    /** 外部服务的控制面地址；SELF_HOSTED 不用（走既有 SSH 连接配置），CUSTOM 必填。 */
    val endpoint: String? = null,
    /** 模板/镜像名：SELF_HOSTED 时为容器镜像名，外部服务时为模板 id。 */
    val template: String? = null,
    /** 闲置多少秒后暂停会话；0 表示不自动暂停。 */
    val idleTimeoutSeconds: Int = DEFAULT_IDLE_TIMEOUT_SECONDS,
    val allowPublicTraffic: Boolean = false,
    /** 凭证库引用名（`$$NAME`），外部服务必填；SELF_HOSTED 不用。 */
    val apiKeyRef: String? = null,
    /**
     * 是否允许把凭证库的值注入沙箱命令环境。默认禁：外部沙箱跑在第三方
     * 机房，注入等于把密钥送进别人机器。开启后仍走既有 env 注入审批
     * （会话授权 + 目的地绑定），本开关只是先决条件、不是放行本身。
     */
    val credentialInjectionAllowed: Boolean = false,
    /**
     * 自托管档的自有反代/隧道域名后缀（如 `sandbox.example.com`）：
     * 公网开启时链接为 `https://<port>-<sessionId>.<publicHostBase>`，
     * 经用户自有机器反代到会话端口，数据不出自有机器。
     * 未配置时自托管档不产生公网地址（不编造链接）。云档不用此字段。
     */
    val publicHostBase: String? = null,
    /** 已声明的端口映射（详情页列表与链接来源），最多 [SANDBOX_MAX_DECLARED_PORTS] 个。 */
    val declaredPorts: List<Int> = emptyList(),
) {
    init {
        require(idleTimeoutSeconds in 0..MAX_IDLE_TIMEOUT_SECONDS) {
            "idleTimeoutSeconds out of range: $idleTimeoutSeconds"
        }
        endpoint?.let {
            // https 任意主机；明文 http 只放行回环/私网，公网必须 https
            // （API key 以请求头发送，明文过公网等于公开）。校验失败抛
            // SandboxConfigException 明示，不静默改写用户填写的地址。
            requireSandboxEndpoint(it)
        }
        apiKeyRef?.let {
            require(it.startsWith(VAULT_REF_PREFIX) && it.length > VAULT_REF_PREFIX.length) {
                "Sandbox apiKeyRef must be a vault reference, not a plaintext key"
            }
            require(it.none { ch -> ch.isWhitespace() }) {
                "Sandbox apiKeyRef must not contain whitespace"
            }
        }
        publicHostBase?.let { requireSandboxPublicHostBase(it) }
        require(declaredPorts.size <= SANDBOX_MAX_DECLARED_PORTS) {
            "Too many declared sandbox ports: ${declaredPorts.size}"
        }
        require(declaredPorts.distinct().size == declaredPorts.size) {
            "Declared sandbox ports must be unique"
        }
        declaredPorts.forEach { port ->
            require(port in 1..65535) { "Invalid declared sandbox port: $port" }
        }
        template?.let {
            require(it.isNotBlank() && it.none { ch -> ch.isWhitespace() }) {
                "Sandbox template must not be blank or contain whitespace"
            }
        }
        when (providerType) {
            SandboxProviderType.SELF_HOSTED -> Unit
            SandboxProviderType.E2B ->
                require(apiKeyRef != null) { "E2B sandbox requires an apiKeyRef" }

            SandboxProviderType.QWEN -> {
                require(apiKeyRef != null) { "QWEN sandbox requires an apiKeyRef" }
                // 该平台没有可直接套用的公共模板，模板须用户在平台侧自建后
                // 把模板 id 填进来；缺模板时建档即拒绝，不等创建会话才失败。
                require(template != null) {
                    "QWEN sandbox requires a template id (create the template on the platform first)"
                }
            }

            SandboxProviderType.CUSTOM -> {
                require(endpoint != null) { "CUSTOM sandbox requires an endpoint" }
                require(apiKeyRef != null) { "CUSTOM sandbox requires an apiKeyRef" }
            }
        }
    }

    fun encode(): String = sandboxJson.encodeToString(serializer(), this)

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_SECONDS = 300
        const val MAX_IDLE_TIMEOUT_SECONDS = 86_400

        /** E2B 官方控制面地址（endpoint 留空时的默认值）。 */
        const val E2B_DEFAULT_ENDPOINT = "https://api.e2b.app"

        /** 千问平台控制面地址（北京地域，endpoint 留空时的默认值）。 */
        const val QWEN_DEFAULT_ENDPOINT = "https://sandbox.cn-beijing.aliyuncs.com"

        /** E2B 未填模板时用的公共基础模板。 */
        const val E2B_DEFAULT_TEMPLATE = "base"

        /** 云沙箱会话内的工作目录（文件区根），命令与文件工具都以此为基准。 */
        const val CLOUD_WORKSPACE_DIR = "/home/user"

        private const val VAULT_REF_PREFIX = "\$\$"
    }
}

private val sandboxJson = Json { ignoreUnknownKeys = true }

/**
 * 解析持久化的沙箱配置。失败抛 [SandboxConfigException] 明示，
 * 不回退默认配置——回退会让用户以为在用原配置，实际连去了别处。
 */
fun parseSandboxConfig(json: String?): SandboxConfig {
    if (json.isNullOrBlank()) {
        throw SandboxConfigException("Sandbox config is missing")
    }
    return try {
        sandboxJson.decodeFromString(SandboxConfig.serializer(), json)
    } catch (e: kotlinx.serialization.SerializationException) {
        throw SandboxConfigException("Sandbox config is invalid: ${e.message}", e)
    } catch (e: IllegalArgumentException) {
        throw SandboxConfigException("Sandbox config is invalid: ${e.message}", e)
    }
}
