package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshFallbackAddress
import me.rerere.workspace.ssh.SshHostKey

/**
 * SSH 工作区的持久化配置, 以 JSON 存在 workspaces.ssh_config 列。
 *
 * 数据库会随备份导出, 所以这里**一个凭证明文都不放**: 密码/私钥/私钥口令只存
 * `$$凭证名` 形式的[凭证库引用][me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX],
 * 真值留在凭证库, 建连时经 CredentialResolver 取用。
 * 换设备恢复备份后只要把同名凭证导入凭证库即可, 不需要重填凭据。
 */
@Serializable
data class SshWorkspaceSettings(
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType = SshAuthType.PASSWORD,
    /** 远程工作目录, 绝对路径 */
    val remoteDir: String,
    /** 远端系统类型（工作区级显式选择，AUTO 时按已保存主机 > banner 缓存 > 全局默认决议）；旧数据没有这个字段，缺省为 AUTO */
    val platform: SshPlatform = SshPlatform.AUTO,
    /** 用户确认过的主机公钥 */
    val hostKey: SshHostKey? = null,
    /** 密码凭证条目 (`$$NAME`) */
    val passwordRef: String? = null,
    /** 私钥凭证条目 (`$$NAME`) */
    val privateKeyRef: String? = null,
    /** 私钥口令凭证条目 (`$$NAME`), 无口令时为空 */
    val passphraseRef: String? = null,
    /**
     * 凭据来源：true 表示该工作区用一次性凭据，明文只存在进程内存（[SshInlineCredentials]）。
     *
     * 两种来源都不落明文 —— 本列随备份与导出扩散，写入明文等于把每份备份都变成凭据副本。
     * 一次性模式不是放宽这条约束，而是给「不把凭据写进本机」留的入口，重启后需重新输入。
     */
    val inlineCredential: Boolean = false,
    /** 跳板主机名（已保存 SSH 主机名），为空表示直连；旧数据没有这个字段 */
    val jumpHost: String? = null,
    /** 用户确认过的跳板机主机公钥，与目标主机的分开保存 */
    val jumpHostKey: SshHostKey? = null,
    /**
     * 备用拨号地址（与主地址同一台机器、同一套凭据，只换条路拨号）。
     * 主地址不通时按序尝试，通一个即用；上限 5 个（见 [me.rerere.workspace.ssh.MAX_FALLBACK_ADDRESSES]）。
     * 旧数据没有这个字段，缺省为空。
     */
    val fallbackAddresses: List<SshFallbackAddress> = emptyList(),
)

/**
 * SSH 工作区编辑表单。凭据栏填的是**凭证库条目名**, 不是凭据本身;
 * 编辑已有工作区时留空表示沿用已保存的条目名。
 */
data class SshWorkspaceDraft(
    val name: String,
    val host: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType = SshAuthType.PASSWORD,
    val passwordRef: String = "",
    val privateKeyRef: String = "",
    val passphraseRef: String = "",
    val remoteDir: String,
    /** 远端系统类型（工作区级显式选择，默认 AUTO） */
    val platform: SshPlatform = SshPlatform.AUTO,
    val hostKey: SshHostKey? = null,
    /** 跳板主机名（已保存 SSH 主机名），留空表示直连 */
    val jumpHost: String = "",
    /** 用户确认过的跳板机主机公钥 */
    val jumpHostKey: SshHostKey? = null,
    /**
     * 备用地址：每行一个文本输入（`host` / `host:port` / `[ipv6]` / `[ipv6]:port` /
     * 裸 IPv6）。草稿里存原始文本行，保存时解析、去重、截到上限；非法行丢弃。
     */
    val fallbackAddressTexts: List<String> = emptyList(),
)

/**
 * 表单里直接填写的凭据 → 一次性明文；填写 `$$NAME` 引用或留空返回 null。
 *
 * 判定唯一依据是前缀：`$$` 开头是凭证库条目名，其余非空内容按「本次运行有效的一次性凭据」处理。
 */
internal fun SshWorkspaceDraft.inlineSecretOrNull(): SshInlineCredentials.Secret? = when (authType) {
    SshAuthType.PASSWORD -> passwordRef
        .takeIf { it.isNotEmpty() && !it.startsWith(VAULT_REF_PREFIX) }
        ?.let { SshInlineCredentials.Secret(password = it) }

    SshAuthType.PRIVATE_KEY -> privateKeyRef
        .takeIf { it.isNotEmpty() && !it.startsWith(VAULT_REF_PREFIX) }
        ?.let {
            SshInlineCredentials.Secret(
                privateKey = it,
                // 口令同样不 trim（首尾空格是合法字符）；`$$NAME` 是库引用，不当字面量
                passphrase = passphraseRef.takeIf { p -> p.isNotEmpty() && !p.startsWith(VAULT_REF_PREFIX) },
            )
        }

    SshAuthType.NONE -> null
}

/**
 * 一次性私钥工作区「私钥栏留空、只在口令栏填新明文」：私钥要沿用内存里已有的，
 * 新口令要和它合成一条新的 [SshInlineCredentials.Secret]（[inlineSecretOrNull] 私钥为空就整体返回 null，
 * 口令会被一起丢掉）。前缀口径与 [inlineSecretOrNull] 相同：不 trim，`$$` 开头是库引用。
 */
internal fun SshWorkspaceDraft.isInlinePassphraseOnlyEdit(): Boolean =
    authType == SshAuthType.PRIVATE_KEY &&
        privateKeyRef.isEmpty() &&
        passphraseRef.isNotEmpty() &&
        !passphraseRef.startsWith(VAULT_REF_PREFIX)

/**
 * 测试连接 / 保存时实际使用的一次性凭据。
 *
 * - 表单填了明文：用表单的（[inlineSecretOrNull]）；
 * - 不是一次性模式（[inline] 为 false）：null；
 * - 私钥留空只改口令：内存已有私钥 + 新口令合成；内存里没有私钥时返回 null（编辑页会要求重填私钥）；
 * - 其余留空沿用的情况：回退到内存里已有的 [stored]（只改端口/目录时测试连接不该失败）。
 */
internal fun SshWorkspaceDraft.effectiveInlineSecret(
    inline: Boolean,
    stored: SshInlineCredentials.Secret?,
): SshInlineCredentials.Secret? {
    inlineSecretOrNull()?.let { return it }
    if (!inline) return null
    if (isInlinePassphraseOnlyEdit()) {
        val privateKey = stored?.privateKey?.takeIf { it.isNotEmpty() } ?: return null
        return SshInlineCredentials.Secret(privateKey = privateKey, passphrase = passphraseRef)
    }
    return stored
}
