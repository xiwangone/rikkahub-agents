package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID
import kotlinx.serialization.Serializable

/**
 * A saved SSH host the LLM (or user) can reference by name.
 *
 * Identity is the stable [id] (generated once, never changes on rename);
 * [name] is the human/LLM lookup key and stays unique via an index. Keeping
 * the two apart means a rename is a plain row update instead of
 * delete-old-row + insert-new-row, and saving can no longer silently
 * overwrite a different host that happens to share the name.
 *
 * Secrets (password, privateKey, passphrase) are stored as `enc:v1:` AES-GCM ciphertext in
 * Room by [me.rerere.rikkahub.data.repository.SshHostRepository], using an Android Keystore
 * key. Normal repository reads decrypt them; Vault references remain names, not secret values.
 */
@Serializable
@Entity(tableName = "ssh_hosts", indices = [Index(value = ["name"], unique = true)])
data class SshHostEntity(
    /**
     * 稳定身份 id（新建时生成，改名不变）。旧备份 JSON 没有这个字段，
     * 反序列化时走默认值生成新 id，导入合并按 name 对齐已有行。
     */
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    /** Display name; also the lookup key from the LLM. Unique (index), but not identity. */
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String,
    val password: String? = null,
    val privateKey: String? = null,
    val passphrase: String? = null,
    /** 引用 Vault 密钥凭证名（连接时从 Vault 读私钥，不明文存 Room） */
    val vaultCredentialRef: String? = null,
    /** 来源服务器样板名（可选，用于追溯） */
    val templateRef: String? = null,
    /** 备用主机名列表（JSON 数组字符串，如 ["host-b","host-c"]）。主 host 连不上时按序尝试 */
    val fallbackHostsJson: String? = null,
    /** 跳板主机名（saved host 名）。非空时先连跳板再经它连目标（ProxyJump 语义，单层） */
    val jumpHost: String? = null,
    /** 自定义 ssh 选项，每行一个 "键 值"（如 "ConnectTimeout 5"），透传 JSch setConfig */
    val sshOptions: String? = null,
    /** 目标系统类型：AUTO（自动探测）/ LINUX / WINDOWS，空与未知按 AUTO 处理 */
    @ColumnInfo(defaultValue = "AUTO") val platform: String = "AUTO",
    /** 是否允许该主机密钥轮换（默认不允许；开启后密钥变化时重新信任） */
    @ColumnInfo(defaultValue = "0") val allowHostKeyRotation: Boolean = false,
    /** OpenSSH 用户证书文本（`-cert.pub` 文件内容）；公开材料，明文存放 */
    val certificate: String? = null,
    /** 引用 Vault 凭证名（连接时从 Vault 读证书文本，不明文存 Room）；有值时优先于 certificate */
    val vaultCertificateRef: String? = null,
    /**
     * 代理命令（本地拉起做传输，`%h`/`%p` 展开为目标主机/端口，如
     * `cloudflared access ssh --hostname %h`）。只允许设置页 UI 填写，
     * 模型建主机工具不得设置。
     */
    val proxyCommand: String? = null,
    val createdAtMs: Long,
    /**
     * 自定义显示标题（列表与终端页都显示它）。为空时回落显示主机名 [name]；
     * 地址仍在副标题 `user@host:port` 里。`name` 是 LLM 的查找键、改名会断引用，
     * 标题与键分开才敢随便改。
     */
    val title: String? = null,
    /**
     * 备用拨号地址（JSON 数组，如 `[{"host":"64.205.78.70"},{"host":"2606:…","port":2222}]`；
     * 端口缺省取主端口）。与 [fallbackHostsJson]（备用“已保存主机名”，各带自己的
     * 凭据与跳板）不同：这里是同一台机器、同一套凭据，只换条路拨号。
     */
    val fallbackAddressesJson: String? = null,
    /** 最近一次连接尝试的时间戳（成功与连接类失败都记；认证失败不记，不是连通性问题） */
    val lastConnectedAtMs: Long? = null,
    /** 最近一次连接尝试的地址（`host:port`，IPv6 加方括号）；成功与连接类失败都记 */
    val lastConnectedAddress: String? = null,
    /** 最近一次连接尝试是否连通；null = 从未尝试过 */
    val lastConnectionOk: Boolean? = null,
) {
    /** 列表与终端页的显示标题：自定义标题为空时回落主机名。 */
    fun displayTitle(): String = title?.trim()?.takeIf { it.isNotEmpty() } ?: name

    /** 展示用 `user@host:port`：IPv6 主地址加方括号，与备用地址展示同口径。 */
    fun displayEndpoint(): String =
        "$user@" + me.rerere.workspace.ssh.SshFallbackAddress(host, port).displayAddress(port)

    /** 解析后的备用地址列表（损坏当空，不抛错）。 */
    fun fallbackAddresses(): List<me.rerere.workspace.ssh.SshFallbackAddress> =
        me.rerere.workspace.ssh.parseFallbackAddressesJson(fallbackAddressesJson)

    /**
     * 拨号候选顺序：主地址在先，备用地址按序跟后。工具、终端与测试连接共用，
     * 保证三处试的顺序一致。
     */
    fun dialTargets(): List<Pair<String, Int>> =
        me.rerere.workspace.ssh.fallbackAddressTargets(host, port, fallbackAddresses())
}
