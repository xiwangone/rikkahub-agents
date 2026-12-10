package me.rerere.workspace.ssh

import kotlinx.serialization.Serializable
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

enum class SshAuthType {
    PASSWORD,
    PRIVATE_KEY,
    /**
     * 无凭证材料（token 用户名中继等 none 认证场景）：不加载任何身份，
     * 认证方法由 PreferredAuthentications 决定（"none" 在首位）。
     * 工作区目标主机的编辑页不提供该选项（只列口令/私钥），
     * NONE 只由跳板解析（无凭证的已保存主机）在运行时推导出来。
     */
    NONE,
}

/**
 * 按实际凭证材料推导认证类型：有私钥走私钥，有口令走口令，两者都没有是 none 认证
 * （token 用户名中继场景）。工作区跳板解析用它，不能默认落到 PASSWORD——
 * 否则 newJSch 会报“SSH password is required”。
 */
fun authTypeForCredentials(privateKey: String?, password: String?): SshAuthType = when {
    !privateKey.isNullOrBlank() -> SshAuthType.PRIVATE_KEY
    !password.isNullOrBlank() -> SshAuthType.PASSWORD
    else -> SshAuthType.NONE
}

/** 已信任的主机公钥 */
@Serializable
data class SshHostKey(
    /** 算法名, 如 ssh-ed25519 */
    val type: String,
    /** Base64 编码的公钥 blob */
    val key: String,
) {
    /** OpenSSH 风格的 SHA256 指纹；key 不是合法 Base64 时返回占位值而不抛异常，
     * 避免 toString()/异常消息里调用它时掩盖原始错误 */
    val fingerprint: String
        get() {
            val digest = runCatching {
                MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(key))
            }.getOrNull() ?: return "SHA256:invalid"
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        }
}

/**
 * 一台 SSH 服务器的认证凭据（运行时明文，只在这条调用链里存在，不进数据库也不进日志）。
 * 从 [SshConnectionConfig] / [SshJumpHostConfig] 的认证字段收拢而来，避免端点构造参数超限。
 */
data class SshCredentials(
    val authType: SshAuthType,
    val password: String? = null,
    /** OpenSSH / PEM 格式的私钥文本 */
    val privateKey: String? = null,
    val passphrase: String? = null,
) {
    // 不让凭据出现在日志和异常信息里
    override fun toString(): String = "SshCredentials(authType=$authType)"
}

/**
 * 建连用的配置。凭据是运行时的明文, 只在这条调用链里存在, 不进数据库也不进日志;
 * 持久化的是凭证库条目名, 见 app 侧的 SshWorkspaceSettings。
 */
data class SshConnectionConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType,
    val password: String? = null,
    /** OpenSSH / PEM 格式的私钥文本 */
    val privateKey: String? = null,
    val passphrase: String? = null,
    /** 远程工作目录, 必须是绝对路径 */
    val remoteDir: String,
    /** 为 null 时首次连接会抛出 [SshUnknownHostKeyException], 由用户确认指纹后再连 */
    val hostKey: SshHostKey? = null,
    /** 远端系统类型："AUTO" / "LINUX" / "WINDOWS"。只存字符串，workspace 模块按此分叉，不依赖 app 侧的枚举定义 */
    val platform: String = "AUTO",
    /** 不为空时先连这台跳板机，再经它的 direct-tcpip 隧道连目标主机，相当于 OpenSSH 的 ProxyJump */
    val jumpHost: SshJumpHostConfig? = null,
    /**
     * 备用拨号地址（与主地址同一台机器、同一套凭据）。主地址不通时按序尝试，
     * 通一个即用；上限 5 个（见 [MAX_FALLBACK_ADDRESSES]）。跳板机本身只走主地址，
     * 不展开备用地址（嵌套回退的组合太多，失败原因也不好归因）。
     */
    val fallbackAddresses: List<SshFallbackAddress> = emptyList(),
) {
    val address: String
        get() = "$username@$host:$port"

    // 不让凭据出现在日志和异常信息里
    override fun toString(): String =
        "SshConnectionConfig(address=$address, authType=$authType, remoteDir=$remoteDir, " +
            "hostKey=${hostKey?.fingerprint}, jumpHost=$jumpHost)"
}

/**
 * 跳板机。它只负责转发 TCP，目标主机的认证和主机密钥校验照常进行；
 * 跳板机自己的主机密钥单独确认，同样在认证之前校验。
 * 凭据是运行时的明文，只在这条调用链里存在，不进数据库也不进日志。
 */
data class SshJumpHostConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType,
    val password: String? = null,
    /** OpenSSH / PEM 格式的私钥文本 */
    val privateKey: String? = null,
    val passphrase: String? = null,
    /** 为 null 时连接会抛出 [SshUnknownHostKeyException] (jumpHost = true) */
    val hostKey: SshHostKey? = null,
) {
    val address: String
        get() = "$username@$host:$port"

    override fun toString(): String =
        "SshJumpHostConfig(address=$address, authType=$authType, hostKey=${hostKey?.fingerprint})"
}

/** 测试连接的结果 */
data class SshProbeResult(
    val hostKey: SshHostKey,
    val homeDir: String,
    val shell: String,
    val remoteDirExists: Boolean,
    /** 首次连接主机探针结果（平台/系统/架构/CPU/内存/磁盘/工具），测试连接每次重跑刷新。 */
    val hostProbe: SshHostProbeResult? = null,
)

/** 服务器的主机密钥尚未被信任, 需要用户确认 [hostKey] 的指纹; [jumpHost] 表示是跳板机的密钥 */
class SshUnknownHostKeyException(val hostKey: SshHostKey, val jumpHost: Boolean = false) :
    IOException("Unknown SSH ${jumpHost.hostLabel} key ${hostKey.type} ${hostKey.fingerprint}")

/** 服务器的主机密钥与已信任的不一致, 可能遭遇中间人攻击, 也可能是服务器重装过; [jumpHost] 表示是跳板机的密钥 */
class SshHostKeyChangedException(val expected: SshHostKey, val actual: SshHostKey, val jumpHost: Boolean = false) :
    IOException(
        "SSH ${jumpHost.hostLabel} key changed: expected ${expected.fingerprint}, got ${actual.type} ${actual.fingerprint}",
    )

private val Boolean.hostLabel: String
    get() = if (this) "jump host" else "host"
