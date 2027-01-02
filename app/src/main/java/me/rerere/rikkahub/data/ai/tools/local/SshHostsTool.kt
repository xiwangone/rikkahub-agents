package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.vault.ensureTrailingNewline
import android.content.Context
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.workspace.ssh.SshFallbackAddress
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.parseFallbackNameList
import me.rerere.rikkahub.data.repository.UndecryptableCredentialException
import me.rerere.rikkahub.data.vault.CredentialDestination
import me.rerere.rikkahub.data.vault.CredentialPurpose
import me.rerere.rikkahub.data.vault.SshKeyGenerator
import me.rerere.rikkahub.data.vault.CredentialResolution
import me.rerere.rikkahub.data.vault.CredentialResolver
import me.rerere.rikkahub.data.vault.message
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.isVaultReference
import me.rerere.rikkahub.data.vault.resolveLiteralOrReference

/**
 * 主机命令预设表（静态内置版，后续可迁 Room 用户自定义）。
 *
 * 设计：按 saved host 名（或其 user/host 特征）匹配预设集；每条预设是
 * 常用操作模板，AI 用 ssh_exec_saved(preset="键") 直接展开执行——
 * 消除每次现场拼命令的乱码/引号/记错路径问题。
 *
 * 预留结构：后续加用户自定义时，把这里替换为 DB 字段 + 同构覆盖即可，
 * 工具层接口（preset 键）不变。
 */
internal object SshPresets {
    /**
     * 命令预设表。
     *
     * 设计：按 saved host 名匹配预设集；ssh_exec_saved(preset="键") 直接展开执行，
     * 消除每次手写命令的转义/路径错误。预设与 command 参数互斥。
     *
     * ⚠️ 通用性约定：本表只放**通用平台操作**（跨用户可用，如系统信息/进程/磁盘），
     * 不放任何个人环境命令（用户目录/项目路径/专属服务）——个人常用操作由
     * 各用户在自身环境文档/配置中维护（AI 按需查询展开），避免把私人环境
     * 编译进开源代码。示例命令中的 <占位> 由调用方替换后作为普通 command 执行。
     *
     * 扩展：后续支持用户自定义时，可在 Room 存同名覆盖表，工具层接口不变。
     */
    val byHost: Map<String, Map<String, String>> = mapOf(
        // 通用 POSIX 主机（Linux / BSD / OpenWrt / Termux 等）常用只读操作
        "linux" to mapOf(
            "系统信息" to "uname -a; uptime; cat /etc/os-release 2>/dev/null | head -2",
            "磁盘" to "df -h | head -10",
            "内存" to "free -h",
            "进程" to "ps aux | head -20",
            "最近日志" to "dmesg | tail -30 2>/dev/null || journalctl -n 30 --no-pager 2>/dev/null || echo 'no log access'",
        ),
        // 通用 Windows 主机（pwsh 语义；经 EncodedCommand 自动保真）
        "windows" to mapOf(
            "系统信息" to "powershell -NoProfile -Command \"Get-ComputerInfo | Select-Object CsName,WindowsProductName,WindowsVersion,OsArchitecture | Format-List\"",
            "磁盘" to "powershell -NoProfile -Command \"Get-PSDrive -PSProvider FileSystem | Select-Object Name,Used,Free | Format-Table -AutoSize\"",
            "进程" to "powershell -NoProfile -Command \"Get-Process | Sort-Object CPU -Descending | Select-Object -First 15 Name,Id,CPU | Format-Table -AutoSize\"",
            "服务列表" to "powershell -NoProfile -Command \"Get-Service | Where-Object {\$_.Status -eq 'Running'} | Select-Object -First 20 Name,Status | Format-Table -AutoSize\"",
        ),
    )

    /**
     * 运行时按主机名取预设集（小写匹配；无则按特征归类到平台模板）。
     *
     * @param platform 显式平台（工具参数）；命中 LINUX/WINDOWS 时直接取对应模板，
     * AUTO/缺省时回落到名字关键字归类。
     */
    fun forHost(hostName: String, platform: SshPlatform? = null): Map<String, String> {
        when (platform) {
            SshPlatform.WINDOWS -> return byHost.getValue("windows")
            SshPlatform.LINUX -> return byHost.getValue("linux")
            else -> {}
        }
        val lower = hostName.lowercase()
        // 先精确匹配用户自定义模板（未来 Room 扩展；当前仅内置平台模板）
        byHost[lower]?.let { return it }
        // 特征归类：主机名含 Windows 平台信号 → windows 模板；其余按 linux 模板
        return if (matchesWindowsHint(lower)) {
            byHost.getValue("windows")
        } else {
            byHost.getValue("linux")
        }
    }

    /**
     * 主机名是否含 Windows 平台信号：按词元匹配，不用子串。
     * 词元 = 按非字母数字切分后的片段；词元等于特征词、或特征词后只跟数字
     * （win2022、pc01、windows11）才算命中。子串匹配会误伤 winston /
     * twin-server / darwin（含 win）、mywinpc（含 win 与 pc）这类名字。
     * 词元后跟字母的不命中（如 win10pro、winsrv2022）——名字本身只是弱信号，
     * 真平台以显式参数与实体存量为准。
     */
    internal fun matchesWindowsHint(hostName: String): Boolean {
        val tokens = hostName.lowercase().split(Regex("[^a-z0-9]+"))
        return tokens.any { token ->
            token.isNotEmpty() && PLATFORM_HINTS_WINDOWS.any { hint ->
                token == hint || (token.startsWith(hint) && token.substring(hint.length).all { it.isDigit() })
            }
        }
    }

    /** 判定主机属 Windows 平台的特征词（仅通用词，不含任何具体用户环境） */
    private val PLATFORM_HINTS_WINDOWS = listOf("pc", "win", "windows", "microsoft", "ms")
}

/**
 * 从主机条目解析可用认证：
 * - vaultCredentialRef 非空 → 从 Vault 解密私钥（不明文存 Room）
 * - 否则回退明文 password/privateKey（旧数据兼容）
 * 返回 null 表示引用失效或无可用凭证。
 */
/** 主机认证解析结果：失败时带**可展示的原因**（旧实现把所有情况压成 null，“名字不存在/解不开/未授权”分不清）。 */
internal sealed interface HostAuthResolution {
    data class Ready(val auth: SshAuth) : HostAuthResolution

    data class Unusable(val reason: String) : HostAuthResolution
}

/** 跳板解析结果：区分“未配置”（正常）与“配了但不可用”（要带原因，否则只看到连不上）。 */
internal sealed interface JumpResolution {
    data class Ready(val spec: JumpSpec) : JumpResolution

    /** 未配置跳板（正常情形，无需报错）。 */
    object NotConfigured : JumpResolution

    data class Unusable(val reason: String) : JumpResolution
}

/**
 * 解析主 host 的 jumpHost 名 → 跳板实体 + 凭证。跳板自身不再递归跳板（一层足够）。
 * 区分“没配跳板”（正常）与“配了但不可用”（要报原因，否则只看到连不上）。
 * exec 与 SFTP 共用：两者都必须走跳板，否则 SFTP 会绕过跳板直连目标。
 */
internal suspend fun resolveJump(
    cand: SshHostEntity,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    context: Context? = null,
): JumpResolution {
    val jh = cand.jumpHost?.trim().orEmpty()
    if (jh.isEmpty()) return JumpResolution.NotConfigured
    if (jh == cand.name) {
        return JumpResolution.Unusable("saved host '${cand.name}' jumps to itself (jump_host = $jh)")
    }
    val jEntity = repo.getByName(jh)
        ?: return JumpResolution.Unusable("Jump host '$jh' does not exist (use list_ssh_hosts to list available names)")
    val jAuth = when (val r = resolveHostAuthDetailed(jEntity, vaultRepository, context)) {
        is HostAuthResolution.Ready -> r.auth
        is HostAuthResolution.Unusable -> return JumpResolution.Unusable(r.reason)
    }
    return JumpResolution.Ready(
        JumpSpec(host = jEntity.host, port = jEntity.port, user = jEntity.user, auth = jAuth),
    )
}

/**
 * 解析主机认证（**带原因**版）。
 *
 * 无任何凭证材料 = none 认证（返回 Ready，连接时服务端接受即可）；证书走
 * [resolveHostCertificate] 解析（引用解不出来直接报不可用）；proxyCommand
 * 原样带进 [SshAuth]，由连接层决定是否使用。
 *
 * 名称容错：历史数据里的 `vaultCredentialRef` 可能是归一前的形态
 * （如 `PC ED25519 KEY`），与库中现名（`PC_ED25519_KEY`）不一致 → 名字不存在时按
 * [CredentialVaultRepository.normalizeName] 再解析一次，避免“库里明明有这条凭证却连不上”。
 *
 * @param context 有 UI/工具上下文时传：vault 引用解析需过会话授权门（df5ad9c71 起
 *   SSH_AUTH 必须授权，且按凭证名过滤）；不传 = 无检查可用，引用解析一律拒绝
 *   （fail-closed）。不要在有 context 的调用点漏传——漏传等于该主机永远连不上。
 */
internal suspend fun resolveHostAuthDetailed(
    h: SshHostEntity,
    vaultRepository: CredentialVaultRepository,
    context: android.content.Context? = null,
): HostAuthResolution {
    // 会话授权检查（按名过滤）；无 context 时为 null → 解析器拒绝（fail-closed）。
    val isAuthorized: (suspend (String) -> Boolean)? =
        context?.let { ctx ->
            { name: String -> me.rerere.rikkahub.data.vault.VaultSessionManager(ctx).hasActiveAuthorization(name) }
        }
    // 凭证随主机条目发往 h.host:h.port（h.user）：凭证若绑定了 endpoint，必须与之相符。
    // 否则改一下主机条目（save_ssh_host 可由模型调用）就能把绑定的口令发去别处，
    // 绕开 vault_ssh_exec 的逐次确认与目的地绑定。只校验绑定、不校验类型（存量兼容）。
    val destination = CredentialDestination.Ssh(h.host, h.port, h.user)
    // 三个认证材料都允许是 `$$引用`：否则“私钥走了引用、口令却还是明文”等于白做。
    val passphrase = resolveLiteralOrReference(
        h.passphrase,
        CredentialPurpose.SSH_AUTH,
        vaultRepository,
        caller = "ssh-passphrase",
        isAuthorized = isAuthorized,
        destination = destination,
    )
    // 证书：引用解不出来时直接报不可用，不静默回落到密钥认证（用户显式配了证书，
    // 丢掉它等于换了一种认证方式，服务端拒绝时报错也对不上）。
    val certificate = when (val r = resolveHostCertificate(h, vaultRepository, isAuthorized, destination)) {
        is CertificateResolution.Resolved -> r.certificate
        is CertificateResolution.Failed -> return HostAuthResolution.Unusable(r.reason)
    }
    val proxyCommand = h.proxyCommand?.takeIf { it.isNotBlank() }
    val ref = h.vaultCredentialRef?.trim().orEmpty()
    val password: String?
    val privateKey: String?
    if (ref.isNotEmpty()) {
        // 连接前探测：audit = false，避免候选主机探测写满审计
        val resolver = CredentialResolver(vaultRepository, isAuthorized)
        var r = resolver.resolve(ref, CredentialPurpose.SSH_AUTH, caller = "ssh", audit = false, destination = destination)
        if (r is CredentialResolution.Missing) {
            val normalized = CredentialVaultRepository.normalizeName(ref)
            if (normalized != ref) {
                r = resolver.resolve(normalized, CredentialPurpose.SSH_AUTH, caller = "ssh", audit = false, destination = destination)
            }
        }
        // OPENSSH 私钥末尾换行标准化（缺换行 Auth fail）——统一在此容错，覆盖所有走本函数的连接
        privateKey = (r as? CredentialResolution.Granted)?.value?.ensureTrailingNewline()
            ?: return HostAuthResolution.Unusable(
                "saved host '${h.name}' has unusable credentials: ${r.message} (reference field = $ref)",
            )
        password = null
    } else {
        // 历史数据兼容：password / privateKey 既可能是明文，也可能是 `$$引用`
        password = resolveLiteralOrReference(
            h.password,
            CredentialPurpose.SSH_AUTH,
            vaultRepository,
            caller = "ssh-password",
            isAuthorized = isAuthorized,
            destination = destination,
        )
        privateKey = resolveLiteralOrReference(
            h.privateKey,
            CredentialPurpose.SSH_AUTH,
            vaultRepository,
            caller = "ssh-key",
            isAuthorized = isAuthorized,
            destination = destination,
        )
    }
    // 证书必须配私钥：有证书没私钥时早失败，不要等到连接时才由服务端拒绝。
    if (!certificate.isNullOrBlank() && privateKey.isNullOrBlank()) {
        return HostAuthResolution.Unusable(
            "saved host '${h.name}' has a certificate but no private key (a certificate only works with its matching private key)"
        )
    }
    // 无任何凭证材料 = none 认证（token 用户名中继这类服务端接受即可），不再视为不可用。
    return HostAuthResolution.Ready(
        SshAuth(
            password = password,
            privateKey = privateKey,
            passphrase = passphrase,
            certificate = certificate,
            proxyCommand = proxyCommand,
        )
    )
}

/** [resolveHostCertificate] 的结果：解出的证书文本（null = 未配），或解不出来的原因。 */
private sealed interface CertificateResolution {
    data class Resolved(val certificate: String?) : CertificateResolution
    data class Failed(val reason: String) : CertificateResolution
}

/**
 * 解析主机条目的证书：vaultCertificateRef 优先于 certificate 明文（与私钥的
 * vaultCredentialRef 口径一致）；明文栏也可填 `$$引用`。引用解不出来时报
 * [CertificateResolution.Failed]，不要当成“没配证书”静默回落。
 */
private suspend fun resolveHostCertificate(
    h: SshHostEntity,
    vaultRepository: CredentialVaultRepository,
    isAuthorized: (suspend (String) -> Boolean)?,
    destination: CredentialDestination,
): CertificateResolution {
    val ref = h.vaultCertificateRef?.trim().orEmpty()
    if (ref.isNotEmpty()) {
        val resolver = CredentialResolver(vaultRepository, isAuthorized)
        var r = resolver.resolve(ref, CredentialPurpose.SSH_AUTH, caller = "ssh-certificate", audit = false, destination = destination)
        if (r is CredentialResolution.Missing) {
            val normalized = CredentialVaultRepository.normalizeName(ref)
            if (normalized != ref) {
                r = resolver.resolve(normalized, CredentialPurpose.SSH_AUTH, caller = "ssh-certificate", audit = false, destination = destination)
            }
        }
        val secret = (r as? CredentialResolution.Granted)?.value
            ?: return CertificateResolution.Failed(
                "saved host '${h.name}' has unusable certificate: ${r.message} (reference field = $ref)",
            )
        return CertificateResolution.Resolved(secret.ensureTrailingNewline())
    }
    val literal = resolveLiteralOrReference(
        h.certificate,
        CredentialPurpose.SSH_AUTH,
        vaultRepository,
        caller = "ssh-certificate",
        isAuthorized = isAuthorized,
        destination = destination,
    )
    if (literal == null && isVaultReference(h.certificate)) {
        return CertificateResolution.Failed(
            "saved host '${h.name}' has unusable certificate: reference ${h.certificate} could not be resolved"
        )
    }
    return CertificateResolution.Resolved(literal)
}

/** 兼容入口：只取结果、丢掉原因；新调用点请用 [resolveHostAuthDetailed] 以保留失败原因。 */
internal suspend fun resolveHostAuth(
    h: SshHostEntity,
    vaultRepository: CredentialVaultRepository,
    context: android.content.Context? = null,
): SshAuth? = (resolveHostAuthDetailed(h, vaultRepository, context) as? HostAuthResolution.Ready)?.auth

/**
 * 工具入口用：解析认证；失败时把**原因**包成工具错误对象（error 字段）。
 * 单独抽出来，避免每个工具函数自带一层分支（会把圈复杂度顶到阈值）。
 */
internal suspend fun resolveAuthOrError(
    h: SshHostEntity,
    vaultRepository: CredentialVaultRepository,
    context: android.content.Context? = null,
): Pair<SshAuth?, JsonObject?> =
    when (val r = resolveHostAuthDetailed(h, vaultRepository, context)) {
        is HostAuthResolution.Ready -> r.auth to null
        is HostAuthResolution.Unusable -> null to me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
            error = me.rerere.rikkahub.data.ai.tools.ToolErrors.classifyMessage(r.reason),
            message = r.reason,
        )
    }

/**
 * Whether a connection error warrants trying the next fallback host. Auth failures and
 * host-key changes are excluded: they are host-specific (wrong credentials / identity),
 * so switching to a different host would not help and would only burn round-trips.
 * Everything else (timeout, unreachable, handshake failure) is network/transport level
 * and worth failing over. The auth / host-key decision reuses [isAuthFailure] and
 * [isHostKeyChange] so the terminal page, the test-connection path and the tools share
 * one caliber; the input may be a raw exception message or an error code such as
 * `auth_failed` / `host_key_changed`.
 */
internal fun isFallbackEligible(errorText: String): Boolean {
    val e = errorText.lowercase()
    // 跳板隧道失败（jump host 不可达）属连接类，可换 fallback
    if (e.contains("jump") || e.contains("tunnel") || e.contains("proxy")) return true
    return !isAuthFailure(errorText) && !isHostKeyChange(errorText)
}

/**
 * 地址级回退（同一台机器换条路拨号）只认握手前 / 握手中的连接类错误码：
 * 此时命令一定还没在远端执行。timeout（整次操作超时，可能已在执行）、tool_failed
 * （握手后 exec 失败）、command_timeout 等执行期 / 执行后错误不在此列。
 */
internal val ADDRESS_FALLBACK_ERROR_CODES = setOf("tcp_unreachable", "connect_failed", FAKE_IP_ERROR)

internal fun isAddressFallbackEligible(errorCode: String): Boolean = errorCode in ADDRESS_FALLBACK_ERROR_CODES

/** Parameter schema for [saveSshHostTool]. */
private fun saveSshHostParameters(): InputSchema.Obj =
    InputSchema.Obj(
        properties = buildJsonObject {
            put("name", buildJsonObject { put("type", "string"); put("description", "Short name (used as lookup key)") })
            put("host", buildJsonObject { put("type", "string"); put("description", "Hostname or IP") })
            put("port", buildJsonObject { put("type", "integer"); put("description", "SSH port, default 22") })
            put("user", buildJsonObject { put("type", "string"); put("description", "SSH username") })
            put("password", buildJsonObject { put("type", "string"); put("description", "Password (use only if no private_key)") })
            put("private_key", buildJsonObject { put("type", "string"); put("description", "Full PEM/OpenSSH private key contents") })
            put("passphrase", buildJsonObject { put("type", "string"); put("description", "Optional passphrase for the private key") })
            put("vault_credential", buildJsonObject { put("type", "string"); put("description", "Optional Vault credential name holding the SSH private key (preferred over private_key — the key is never stored in plaintext). See vault_credential_names.") })
            put("certificate", buildJsonObject { put("type", "string"); put("description", "Optional OpenSSH user certificate text (contents of a -cert.pub file). Requires its matching private_key (or vault_credential); it is validated before connect and never silently falls back to another method.") })
            put("vault_certificate", buildJsonObject { put("type", "string"); put("description", "Optional Vault credential name holding the OpenSSH user certificate text (preferred over certificate).") })
            put("fallback_addresses", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("description", "Optional array of alternate dial addresses for THIS machine (same credentials, e.g. public IP / IPv6 / forwarded port), each 'host', 'host:port' or '[ipv6]:port'; port defaults to the main port, at most 5. Tried in order when the main address is unreachable; the address actually used is reported. Present (even empty) replaces the stored list; omitted keeps it. See list_ssh_hosts for current values.")
            })
            put("title", buildJsonObject { put("type", "string"); put("description", "Optional display title shown in lists/terminal; blank clears it. Omitted keeps the stored title.") })
            put("fallback_hosts", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("description", "Optional array of saved-host names tried in order when this host is unreachable (connection-level failures only). Items are resolved at call time.")
            })
            put("jump_host", buildJsonObject { put("type", "string"); put("description", "Optional saved-host name used as a jump/bastion host. The connection is established through it (single hop; the jump host itself is not chained further).") })
            put("platform", buildJsonObject { put("type", "string"); put("description", "Remote platform: 'auto' (default), 'linux' or 'windows'. Stored on the host and used for command wrapping and preset selection on later calls; omit to leave it automatic.") })
            put("ssh_options", buildJsonObject { put("type", "string"); put("description", "Optional custom ssh config, one 'key value' per line (e.g. ConnectTimeout 5 / Ciphers ...). Applied as JSch config overrides for this host; # starts a comment line. Host-key trust keys (StrictHostKeyChecking, HashKnownHosts, prefer_known_host_key_types) are ignored; use ssh_forget_host_key for a rotated key.") })
        },
        required = listOf("name")
    )

/**
 * Save an SSH host so it can be referenced by name in subsequent calls instead of passing
 * credentials every time. Replaces any existing host with the same name.
 */
fun saveSshHostTool(repo: SshHostRepository, conversationId: kotlin.uuid.Uuid? = null): Tool = Tool(
    name = "save_ssh_host",
    description = """
        Persist an SSH host (host, port, user, credentials) under a short name so the LLM can
        reference it later via ssh_exec_saved / ssh_upload / ssh_download without re-typing
        credentials. Saving an existing name edits it in place: omitted fields keep their
        stored values, so one aspect (e.g. fallback_addresses, or vault_credential pointing
        at a vault entry) can be changed without re-sending the rest; host/user are only
        required for a new host. Pass password, private_key or vault_credential for
        authentication; a new host omitting all three uses none authentication. A certificate
        additionally requires its matching private_key (or vault_credential).
    """.trimIndent().replace("\n", " "),
    parameters = { saveSshHostParameters() },
    execute = { input ->
        val p = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val sshOptions = p.optString("ssh_options")
        // 主机密钥信任键不接受按主机覆盖（模型可写 ssh_options）→ 显式拒绝，不静默丢弃。
        // 连接期仍会过滤一次作为历史数据兜底（SshNetworkSession），但那条路径只记日志、模型看不到，
        // 所以在唯一的写入口把话说清楚。
        val protectedOptionKeys = sshOptions.orEmpty().lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.substringBefore(' ').substringBefore('\t') }
            .filter { isProtectedSshOption(it) }
            .toList()
        if (protectedOptionKeys.isNotEmpty()) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "invalid_argument",
                    message = "ssh_options cannot override host-key trust keys: ${protectedOptionKeys.joinToString()}",
                    hint = "These are managed by the app (trust-on-first-use; a changed key is refused). To rotate a host key use ssh_forget_host_key, then reconnect.",
                ).toString(),
            ))
        }
        // 无任何凭证材料 = none 认证，不再拦截。proxy_command 故意不在参数白名单里：
        // 它是本地命令，只能由用户在设置页填写，模型不得设置（见 sshHostEntityFromSaveInput）。
        // 必填字段缺失/空白或端口越界时映射层抛 IllegalArgumentException，这里转成
        // invalid_argument 信封返回给模型自纠，而不是把空串坏行存进库。
        val existingForEdit = p.optString("name")?.takeIf { it.isNotBlank() }?.let { hostName ->
            try {
                repo.getByNameForEdit(hostName)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                return@Tool listOf(UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "internal_error",
                        message = "Could not safely load the saved SSH host for editing; no changes were saved.",
                        hint = "Retry after checking storage availability.",
                    ).toString(),
                ))
            }
        }
        val entity = try {
            sshHostEntityFromSaveInput(p, System.currentTimeMillis(), existingForEdit)
        } catch (e: IllegalArgumentException) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "invalid_argument",
                    message = e.message ?: "invalid save_ssh_host arguments",
                    hint = "Check the parameter values and retry with corrected arguments.",
                ).toString(),
            ))
        }
        // 模型只给得出可编辑列（保存映射里列出的那些）。用未解密原行做合并，沿用
        // 用户侧列（自定义标题、备用拨号地址、最近连接记录、主机密钥轮换开关、
        // 来源样板、代理命令）与密文字段；保存是整行写回，不沿用就会静默清空。
        // 密文只作为不透明存储值原样传递，不暴露给模型或用于认证：密钥不可用时
        // 不碰凭证的部分编辑照常保存、密文不丢，连接时仍由单主机读取明示
        // 无法解密并请用户重填。原行读取失败时在写库前返回错误，不能把旧主机
        // 误当新主机而清空凭证或元数据。
        val existing = existingForEdit
        val merged = if (existing == null) {
            entity
        } else {
            entity.copy(
                // 沿用原行稳定 id：同名保存更新同一行，不拆成两行。
                id = existing.id,
                lastConnectedAtMs = existing.lastConnectedAtMs,
                lastConnectedAddress = existing.lastConnectedAddress,
                lastConnectionOk = existing.lastConnectionOk,
                allowHostKeyRotation = existing.allowHostKeyRotation,
                templateRef = existing.templateRef,
                proxyCommand = existing.proxyCommand,
                createdAtMs = existing.createdAtMs,
            )
        }
        repo.upsert(merged)
        val previousHost = existing
        me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.record(
            "save_ssh_host: ${merged.name}",
            conversationId,
            canUndo = { repo.getAll().firstOrNull { it.id == merged.id } == merged },
        ) {
            if (repo.getAll().firstOrNull { it.id == merged.id } != merged) {
                throw me.rerere.rikkahub.data.ai.tools.ConfigUndoConflictException()
            }
            if (previousHost != null) {
                repo.upsert(previousHost)
            } else {
                repo.deleteByName(merged.name)
            }
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("name", entity.name)
        }.toString()))
    }
)


/** List saved hosts. Secrets omitted — only metadata + which auth method is configured. */
fun listSshHostsTool(repo: SshHostRepository): Tool = Tool(
    name = "list_ssh_hosts",
    description = "List all saved SSH hosts (name, title, host, port, user, fallback_addresses, vault_credential name, has_password, has_private_key, has_certificate, has_proxy_command). Secrets are not returned.".trimIndent().replace("\n", " "),
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        val all = repo.getAll()
        listOf(UIMessagePart.Text(buildJsonObject {
            put("hosts", buildJsonArray {
                all.forEach { h ->
                    addJsonObject {
                        put("name", h.name)
                        put("host", h.host)
                        put("port", h.port)
                        put("user", h.user)
                        put("has_password", !h.password.isNullOrBlank())
                        put("has_private_key", !h.privateKey.isNullOrBlank())
                        put("has_certificate", !h.certificate.isNullOrBlank() || !h.vaultCertificateRef.isNullOrBlank())
                        put("has_proxy_command", !h.proxyCommand.isNullOrBlank())
                        put("title", h.title ?: "")
                        put("vault_credential", h.vaultCredentialRef ?: "")
                        put("fallback_addresses", buildJsonArray {
                            h.dialTargets().drop(1).forEach { (addrHost, addrPort) ->
                                add(JsonPrimitive(
                                    me.rerere.workspace.ssh.SshFallbackAddress(addrHost, addrPort)
                                        .displayAddress(h.port),
                                ))
                            }
                        })
                        put("fallback_hosts", h.fallbackHostsJson ?: "")
                        put("jump_host", h.jumpHost ?: "")
                        put("ssh_options", h.sshOptions ?: "")
                    }
                }
            })
        }.toString()))
    }
)

/**
 * Delete a saved host by name. [onDeleted] runs after a successful delete
 * (for example to clear settings that referenced the host); its failure is
 * reported in the result instead of failing the already-completed delete.
 */
fun deleteSshHostTool(
    repo: SshHostRepository,
    conversationId: kotlin.uuid.Uuid? = null,
    onDeleted: suspend (String) -> Unit = {},
): Tool = Tool(
    name = "delete_ssh_host",
    description = "Delete a saved SSH host entry by name (removes the saved connection config). NOTE: this does NOT touch known_hosts keys; use ssh_forget_host_key to remove a stored host key.".trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
            },
            required = listOf("name")
        )
    },
    execute = { input ->
        val name = input.jsonObjectOrNull?.optString("name")?.takeIf { it.isNotBlank() }
        if (name == null) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "invalid_argument",
                    message = "name is required and must not be blank",
                    hint = "Check the parameter values and retry with corrected arguments.",
                ).toString(),
            ))
        }
        // 先查存在：删一个从未保存过的名字不得报成功。凭据解不开的主机仍然存在，
        // 而删除不需要凭据，所以解密失败按“存在”算、继续删，而不是让删除失败。
        var snapshot: SshHostEntity? = null
        val exists = try {
            snapshot = repo.getByName(name)
            snapshot != null
        } catch (_: UndecryptableCredentialException) {
            true
        }
        if (!exists) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "not_found",
                    message = "no saved host: $name",
                    hint = "Check the parameter values and retry with corrected arguments.",
                ).toString(),
            ))
        }
        val result = repo.deleteByName(name)
        var settingsSyncFailed = false
        if (result.deleted) {
            snapshot?.let { previous ->
                me.rerere.rikkahub.data.ai.tools.ConfigUndoStore.record(
                    "delete_ssh_host: $name",
                    conversationId,
                    canUndo = {
                        repo.getAll().none { it.id == previous.id || it.name.equals(previous.name, ignoreCase = true) }
                    },
                ) {
                    if (repo.getAll().any { it.id == previous.id || it.name.equals(previous.name, ignoreCase = true) }) {
                        throw me.rerere.rikkahub.data.ai.tools.ConfigUndoConflictException()
                    }
                    repo.upsert(previous)
                }
            }
            // The host is already deleted: report a sync failure in the
            // result rather than claiming the delete itself failed.
            runCatching { onDeleted(name) }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                settingsSyncFailed = true
                AppLog.w("SshHostsTool", "post-delete settings sync failed for $name: ${e.message}")
            }
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("name", name)
            if (settingsSyncFailed) put("settings_sync_failed", true)
            if (result.cleanedReferences.isNotEmpty()) {
                put("references_cleaned_from", buildJsonArray { result.cleanedReferences.forEach { add(it) } })
            }
        }.toString()))
    }
)

/**
 * Forget the stored SSH host key(s) for a host. Use after the user explicitly confirms they
 * reinstalled the remote — the next connect will trust the new key per the trust-on-first-use
 * policy (AcceptNewHostKeyRepository).
 *
 * The host argument is the actual hostname/IP (not a saved-host name). If the saved host's
 * underlying address changed too, look it up via list_ssh_hosts first.
 */
fun forgetSshHostKeyTool(context: Context): Tool = Tool(
    name = "ssh_forget_host_key",
    description = """
        Remove the stored host key for an SSH host from known_hosts. Call this AFTER the user
        explicitly confirms they reinstalled the remote machine — the next connect will trust
        the new key. NEVER call this without user confirmation: a changed host key can also
        indicate a man-in-the-middle attack. NOTE: this does NOT delete the saved host entry;
        use delete_ssh_host to remove a saved connection config.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", buildJsonObject { put("type", "string"); put("description", "Hostname or IP whose stored key should be forgotten") })
            },
            required = listOf("host")
        )
    },
    execute = { input ->
        val host = input.jsonObjectOrNull?.optString("host")
            ?: error("host is required")
            val removed =
            try {
                forgetHostKey(context, host)
            } catch (error: java.io.IOException) {
                return@Tool ToolErrors.partsFor(
                    error = "write_failed",
                    message = "Could not persist known_hosts update; no keys were removed.",
                    recovery = ToolErrors.RECOVERY_RETRY,
                    hint = "Retry after checking storage availability and permissions.",
                    extra = ToolErrors.extraOf(
                        "success" to false,
                        "host" to host,
                        "keys_removed" to 0,
                        "app_known_hosts_removed" to 0,
                        "vault_known_hosts_removed" to 0,
                    ),
                )
            } catch (error: SecurityException) {
                return@Tool ToolErrors.partsFor(
                    error = "write_failed",
                    message = "Could not persist known_hosts update; no keys were removed.",
                    recovery = ToolErrors.RECOVERY_RETRY,
                    hint = "Retry after checking storage availability and permissions.",
                    extra = ToolErrors.extraOf(
                        "success" to false,
                        "host" to host,
                        "keys_removed" to 0,
                        "app_known_hosts_removed" to 0,
                        "vault_known_hosts_removed" to 0,
                    ),
                )
            }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", true)
            put("host", host)
            put("keys_removed", removed.totalRemoved)
            put("app_known_hosts_removed", removed.appKnownHostsRemoved)
            put("vault_known_hosts_removed", removed.vaultKnownHostsRemoved)
        }.toString()))
    }
)

/**
 * Identity fields frozen by approval preparation (`host_id`) or bound by a
 * task-scope decision (`bound_host_id`) must all name the host entry the
 * display name resolves to. Returns the offending id, or null when every
 * field present agrees with [resolvedId].
 */
internal fun sshHostIdentityMismatch(args: JsonObject, resolvedId: String): String? =
    listOf("host_id", "saved_host_id", "hostId", "bound_host_id")
        .mapNotNull { args.optString(it)?.takeIf { id -> id.isNotBlank() } }
        .firstOrNull { it != resolvedId }

/** Candidate chain for one call: a bound call stays on the bound entry. */
internal fun <T> sshCandidatesWithinBound(
    candidates: List<T>,
    boundHostId: String?,
    idOf: (T) -> String,
): List<T> =
    if (boundHostId.isNullOrBlank()) candidates
    else candidates.filter { idOf(it) == boundHostId }

/**
 * Run a command on a saved host without re-passing credentials.
 *
 * @param settingsStore 全局默认平台来源；为 null 时全局默认一级不参与解析（工具参数、
 * 实体平台与 banner 缓存仍生效）。调用方按已有传参方式从构造处传入。
 */
// 该工具要处理：批量命令/环境注入/平台解析/跳板/后台/超时/凭证解析/候选链回退，
// 分支按「先校验后执行」排列，拆函数会让参数在闭包间来回传。
@Suppress("LongMethod", "CyclomaticComplexMethod")
fun sshExecSavedTool(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore? = null,
): Tool = Tool(
    name = "ssh_exec_saved",
    description = """
        Run a shell command on a previously-saved SSH host (looked up by name). Returns
        stdout, stderr, exit_code. For destructive or system-level commands you should
        explicitly confirm with the user before invoking.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
                put("command", buildJsonObject { put("type", "string"); put("description", "Shell command to run. Mutually exclusive with preset.") })
                put("commands", buildJsonObject {
                    put("type", "array")
                    put("description", "Batch of commands to run in ONE connection (joined into a single script: newline-separated for POSIX, '; '-separated when any entry looks like PowerShell). Prefer this over several ssh_exec_saved calls — the app has no connection multiplexing, so batching avoids one handshake per command. Mutually exclusive with preset; may be combined with command (appended after it).")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("preset", buildJsonObject { put("type", "string"); put("description", "Preset command key for this host (see ssh_presets). Mutually exclusive with command. Generic platform presets include: on a Windows-class host: 系统信息/磁盘/进程/服务列表; on a POSIX host: 系统信息/磁盘/内存/进程/最近日志. When preset is used, command must be omitted.") })
                put("stdin", buildJsonObject { put("type", "string"); put("description", "Optional data piped to the command's stdin (then EOF). Quote-free way to write a file (command=\"cat > /path\") or feed input; omit to send an immediate EOF.") })
                put("background", buildJsonObject { put("type", "boolean"); put("description", "If true, launch the command fully detached (nohup, streams redirected) and return immediately with its PID instead of waiting. Default false.") })
                put("env", buildJsonObject {
                    put("type", "object")
                    put("description", "Optional env vars for this call, e.g. {\"TOKEN\":\"abc\"}. Avoids inline `set X=...` quoting. Not supported when background=true.")
                })
                put("env_style", buildJsonObject {
                    put("type", "string")
                    put("description", "Environment syntax for `env`: 'auto' (default; assumes a Windows/pwsh remote, where `\$env:NAME` is used) or 'posix' (Linux/other remotes, using `NAME=... ; export NAME`).")
                })
                put("platform", buildJsonObject {
                    put("type", "string")
                    put("description", "Remote platform for this call: 'auto' (default; falls back to the saved host's stored platform, then the cached banner result, then the global default, then command-shape heuristics), 'linux' or 'windows'. Overrides the stored platform for this call only.")
                })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout, default 30, max 300") })
                put("host_id", buildJsonObject { put("type", "string"); put("description", "Stable saved-host id, normally filled by approval preparation from name; when present it must match the entry name resolves to.") })
                put("bound_host_id", buildJsonObject { put("type", "string"); put("description", "Task-scope bound saved-host id; when present only that entry is tried (no fallback entries). Normally set by the runner, not the caller.") })
                put("dial_address", buildJsonObject { put("type", "string"); put("description", "Optional specific address to dial for this call ('host', 'host:port' or '[ipv6]:port'), chosen from the host's main/fallback addresses (see list_ssh_hosts). Only that address is tried, no automatic switching; omitted tries main then fallbacks in order and reports the address used. An address not configured on the host is rejected.") })
            },
            required = listOf("name")
        )
    },
    prepareForApproval = { input ->
        val p = input.jsonObjectOrNull
        val name = p?.optString("name")?.takeIf { it.isNotBlank() }
        when {
            p == null || name == null ->
                me.rerere.ai.core.ToolApprovalPreparation.Prepared(input)
            // Already frozen: keep the identity the approval card shows,
            // even if the entry changed since; execute re-verifies it.
            !p.optString("host_id").isNullOrBlank() ->
                me.rerere.ai.core.ToolApprovalPreparation.Prepared(input)
            else -> {
                val entity = runCatching { repo.getByName(name) }.getOrNull()
                if (entity == null) {
                    me.rerere.ai.core.ToolApprovalPreparation.Failed(
                        listOf(
                            UIMessagePart.Text(
                                ToolErrors.envelopeFor(
                                    error = "invalid_argument",
                                    message = "no saved host: $name",
                                    hint = "Check the parameter values and retry with corrected arguments.",
                                ).toString(),
                            ),
                        ),
                    )
                } else {
                    me.rerere.ai.core.ToolApprovalPreparation.Prepared(
                        JsonObject(
                            p + mapOf(
                                "host_id" to JsonPrimitive(entity.id),
                                "host_endpoint" to JsonPrimitive(
                                    "${entity.user}@${entity.host}:${entity.port}",
                                ),
                            ),
                        ),
                    )
                }
            }
        }
    },
    execute = { input ->
        val p = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val name = p.optString("name") ?: error("name is required")
        val command = p.optString("command")
        val presetKey = p.optString("preset")
        val batch: List<String> =
            (p["commands"] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                .orEmpty()
        if (command == null && presetKey == null && batch.isEmpty()) error("either command, commands or preset is required")
        if (presetKey != null && (command != null || batch.isNotEmpty())) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "preset is mutually exclusive with command/commands — pass exactly one", hint = "Check the parameter values and retry with corrected arguments.").toString()
            ))
        }
        // preset 展开：按 saved host 名匹配预设集（显式平台优先 → 名字关键字归类）
        val explicitPlatform = p.optString("platform")?.let { SshPlatform.fromPreference(it) }
        val finalCommand = if (presetKey != null) {
            val presets = SshPresets.forHost(name, explicitPlatform)
            val expanded = presets[presetKey]
            if (expanded == null) {
                return@Tool listOf(UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = "no preset '$presetKey' resolved for host: $name", hint = "presets are generic per-platform templates (linux/windows). For personal/project-specific operations pass an explicit command instead.", extra = ToolErrors.extraOf("available_presets" to presets.keys.sorted().toString())).toString()
                ))
            }
            expanded
        } else {
            val joined = joinCommandBatch(listOfNotNull(command) + batch)
            require(joined.isNotBlank()) { "command or commands is required" }
            joined
        }
        val stdin = p.optString("stdin")
        val background = p.optString("background")?.toBooleanStrictOrNull() ?: false
        val timeoutSec = (p.optInt("timeout_seconds") ?: 30).coerceIn(1, 300)
        // env：以「同会话前置赋值语句」注入（background 走 detached 双层包装，不支持 env）
        // 两道拒绝与 ssh_exec 共用 [invalidEnvKeys]：非法键此前被 envPrelude 静默丢弃、
        // background+env 此前被静默忽略，调用方都收不到任何告知。
        val envParam = p["env"] as? kotlinx.serialization.json.JsonObject
        if (background && envParam != null && envParam.isNotEmpty()) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "env is not supported when background=true (a detached command gets no same-session prelude assignments)", hint = "Drop env, or run with background=false; for long jobs wrap only the heavy part (nohup it inside the command) and keep env in the foreground call.").toString()
            ))
        }
        val badEnvKeys = invalidEnvKeys(envParam)
        if (badEnvKeys.isNotEmpty()) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "env key(s) not matching [A-Za-z_][A-Za-z0-9_]*: ${badEnvKeys.joinToString(", ")}", hint = "Rename or drop the offending keys and retry; nothing was executed on the remote host.").toString()
            ))
        }
        val h = repo.getByName(name)
            ?: return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "no saved host: $name", hint = "Check the parameter values and retry with corrected arguments.").toString()
            ))
        // Frozen/bound identity must be the entry the name resolves to now;
        // a recreated entry under the same name is a different destination.
        sshHostIdentityMismatch(p, h.id)?.let { mismatch ->
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "host_identity_changed",
                    message = "saved host '$name' no longer resolves to the approved host id $mismatch; nothing was executed",
                    hint = "Re-approve the call against the current saved host entry.",
                ).toString()
            ))
        }
        // 统一注入服务：解析 + 旧写法护栏 + 凭证解析；injected 同时用于下方输出脱敏（方案 C）。
        // env 引用先按主 host 的逻辑目的地校验 endpoint 绑定；切到备用候选时
        // 在循环内按该候选的目的地重新解析（见 candidateLoop），绑定主 host
        // 的值不会随 env 发到备用 host。备用拨号地址是同一台机器，仍按逻辑
        // host/port/user 校验，不按拨号地址。
        val injected = readInjectedEnv(p, CredentialDestination.Ssh(h.host, h.port, h.user))
        // 按 host 登记注入值：ssh_job_poll 是独立调用拿不到本次记录，靠这份登记脱敏。
        // 键用 h.host（poll 侧按同一字段取），与 ssh_exec 的裸 host 参数口径对齐。
        if (injected.secrets.isNotEmpty()) {
            me.rerere.rikkahub.data.ai.tools.inject.SshInjectedSecrets.register(h.host, injected.secrets)
        }
        if (background && stdin != null) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "stdin and background are mutually exclusive (a detached command reads from /dev/null)", hint = "Check the parameter values and retry with corrected arguments.").toString()
            ))
        }
        // 全局默认平台（构造处传入 settingsStore 时才参与解析）
        val globalDefault = settingsStore?.settingsFlow?.value?.defaultSshPlatform
        // env 前置不在循环外拼：显式 env_style 全候选通用，auto 时按实际拨号目标
        // 的平台各拼一次（主 host Linux、fallback Windows 时，循环外只拼一次会把
        // POSIX 赋值语句送进 pwsh，语法错误）。
        val envStyle = p.optString("env_style")

        // 候选链：主 host → fallbackHostsJson 里的备用 host（按序）。连接类失败才沿链
        // 尝试（认证失败/主机密钥变化不换 host——换了也没用）。全部失败报聚合错误。
        val allCandidates = buildList {
            add(h)
            // 损坏的 JSON 解析为 null、按无备用 host 处理（与仓储层同一口径）；
            // 只吞 Exception，Error 类问题不静默降级成「没有备用通道」。
            val fb = parseFallbackNameList(h.fallbackHostsJson).orEmpty()
            fb.forEach { fname ->
                if (fname != name) repo.getByName(fname)?.let { add(it) }
            }
        }
        // A task-scope-bound call was authorised for one entry only: its
        // fallback entries are different destinations and stay untried.
        val candidates = sshCandidatesWithinBound(
            allCandidates,
            p.optString("bound_host_id"),
        ) { it.id }
        // 自选拨号地址：只试选中的那一个（单独连接），不自动切其它地址/备用主机；
        // 地址不在该主机配置内直接拒绝，不静默回落主地址。
        val requestedDialAddress = p.optString("dial_address")?.takeIf { it.isNotBlank() }
        val selectedDialTargets = if (requestedDialAddress == null) {
            null
        } else {
            me.rerere.workspace.ssh.selectDialTargets(
                h.host, h.port, h.fallbackAddresses(), requestedDialAddress,
            ) ?: return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "invalid_argument",
                    message = "dial_address '$requestedDialAddress' is not a configured address of host '$name'",
                    hint = "Pick the main address or one of fallback_addresses from list_ssh_hosts, or save it first with save_ssh_host fallback_addresses.",
                ).toString(),
            ))
        }

        // 跳板解析：主 host 的 jumpHost 名 → 跳板实体 + 凭证（顶层共享函数，SFTP 共用）。

        var lastError: String? = null
        // 记录每次尝试（host → 失败类别），使「到底切到了哪条通道」可见
        val tried = mutableListOf<Pair<String, String>>()
        var result: JsonObject? = null
        var usedHost: String? = null
        var usedBgLogPath: String? = null
        candidateLoop@ for (cand in if (selectedDialTargets != null) listOf(h) else candidates) {
            val candAuth = when (val r = resolveHostAuthDetailed(cand, vaultRepository, context)) {
                is HostAuthResolution.Ready -> r.auth
                is HostAuthResolution.Unusable -> {
                    // 原因原样带出去：“名字不存在”与“解不开/未授权”必须能分辨（只报“无可用凭证”没法排查）
                    lastError = r.reason
                    tried.add(cand.name to "no_credentials")
                    continue@candidateLoop
                }
            }
            val jumpSpec = when (val jr = resolveJump(cand, repo, vaultRepository, context)) {
                is JumpResolution.Ready -> jr.spec
                JumpResolution.NotConfigured -> null
                is JumpResolution.Unusable -> {
                    // 跳板是配置问题：带原因终止（换 host 也解决不了）
                    lastError = jr.reason
                    tried.add(cand.name to "jump_unusable")
                    continue@candidateLoop
                }
            }
            // env 按候选目的地复核：主 host 沿用循环外已解析的注入；备用候选
            // 重新解析，使 endpoint 绑定按实际要去的主机校验（主值与具名秘密
            // 字段同口径）。复核不过就跳过该候选并记录原因，不把绑定别台
            // 主机的值发过去，也不静默丢掉 env 继续执行。
            val candInjected = if (cand === h || injected.secrets.isEmpty()) {
                injected
            } else {
                try {
                    readInjectedEnv(
                        p, CredentialDestination.Ssh(cand.host, cand.port, cand.user),
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    lastError = e.message ?: "env injection refused for fallback host ${cand.name}"
                    tried.add(cand.name to "env_destination_rejected")
                    continue@candidateLoop
                } catch (e: IllegalArgumentException) {
                    lastError = e.message ?: "env injection refused for fallback host ${cand.name}"
                    tried.add(cand.name to "env_destination_rejected")
                    continue@candidateLoop
                }
            }
            val candEnv = candInjected.env
            if (cand !== h && candInjected.secrets.isNotEmpty()) {
                me.rerere.rikkahub.data.ai.tools.inject.SshInjectedSecrets
                    .register(cand.host, candInjected.secrets)
            }
            // 命令包装按候选各自取值：主 host 的平台/缓存不能套到 fallback host 身上
            // （旧实现在循环外用主 host 缓存一次性算好 effectiveCommand）。
            val candExplicit = RemotePlatform.explicitOrStored(explicitPlatform, RemotePlatform.platformFromStored(cand.platform))
            // 拨号候选：主地址在先，本机备用地址按序跟后（同一台机器、同一套凭据，
            // 只换条路拨号）。凭据与跳板按实体解析一次，各地址共用；跳板本身只走
            // 主地址，不展开备用地址。
            for ((dialHost, dialPort) in selectedDialTargets ?: cand.dialTargets()) {
                val dialAddress = SshFallbackAddress(dialHost, dialPort).displayAddress(cand.port)
                val label = if (dialHost == cand.host && dialPort == cand.port) cand.name else "${cand.name} ($dialAddress)"
                val candCached = probePreferredWindows(context, dialHost, dialPort, cand.user)
                val candWindows = RemotePlatform.resolveWindows(candExplicit, candCached, globalDefault)
                // Env values travel in a protected remote file, never in the
                // command text; syntax follows this dial target's platform.
                val candEnvWindows = resolveEnvWindows(envStyle, candWindows)
                val (detachedCmd, candBgLogPath) = if (background) wrapDetachedCommandSmart(finalCommand, windows = candWindows) else (withUtf8ConsoleEncoding(finalCommand, candWindows) to null)
                val effectiveCommand = detachedCmd
                val rawPayload = runCancellableSshOp(
                    timeoutSec * 1000L,
                    // 超时/取消时缓存条目随会话一起失效（B-2）：否则缓存里留死会话，
                    // 下次调用先命中它、命令失败才重建。
                    onForceDisconnect = { sharedSshSessionCache.invalidateSession(it) },
                ) { sessionRef ->
                    execOneShot(
                        context, dialHost, dialPort, cand.user, candAuth, effectiveCommand,
                        timeoutSec * 1000, sessionRef, stdin, jump = jumpSpec,
                        extraOptions = cand.sshOptions,
                        allowHostKeyRotation = cand.allowHostKeyRotation,
                        useSessionCache = true,
                        hostKeyAlias = cand.host,
                        logicalPort = cand.port,
                        env = if (background) emptyMap() else candEnv,
                        envWindows = candEnvWindows,
                    )
                }
                // 注入值脱敏（方案 C）：在拿去分类 / 取 error / 返回之前统一替换，后续所有引用都是脱敏后的
                val payload = candInjected.maskJsonObjectWithNote(rawPayload, noteKey = "mask_note")
                tried.add(label to classifySshPayload(payload))
                val err = payload.optString("error")
                if (err == null) {
                    result = payload; usedHost = label; usedBgLogPath = candBgLogPath
                    // 成功即代表该地址连通，记绿（失败不记红：工具侧不因失败记红，防 agent 误报）。
                    runCatching { repo.recordConnectionResult(cand.name, ok = true, address = dialAddress) }
                    break@candidateLoop
                }
                lastError = err
                // 只有握手前 / 握手中的失败才继续试下一个地址 / 下一台 host（命令肯定没跑）；
                // 认证/密钥类直接停（换地址无意义）；timeout、tool_failed、command_timeout 等
                // 可能已在远端执行过，换地址重跑会让非幂等命令跑两遍，也直接停。
                if (isAddressFallbackEligible(err)) continue
                // 非连接类错误：终止
                result = payload
                usedBgLogPath = candBgLogPath
                break@candidateLoop
            }
            // 本实体的全部地址都因连接类失败而试完：继续下一台候选 host。
        }

        val finalPayload = if (result != null) {
            // 成功：若沿 fallback 试过多个 host，把「实际用了哪条 + 各次失败类别」一并返回，
            // 避免"静静地切了通道"导致误判主通道状态（tried 只有一个时无需冗余信息）。
            val body =
                if (usedHost != null && tried.size > 1) {
                    buildJsonObject {
                        result.forEach { (k, v) -> put(k, v) }
                        put("used_host", usedHost)
                        put("tried_hosts", triedHostsJson(tried))
                    }.toString()
                } else {
                    result.toString()
                }
            if (usedBgLogPath != null) body + "\n[bg_log_path] $usedBgLogPath" else body
        } else {
            me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
                error = me.rerere.rikkahub.data.ai.tools.ToolErrors.classifyMessage(lastError ?: "unknown failure"),
                message = lastError ?: "Unknown failure",
                hint = "primary host and all fallbacks failed; see tried_hosts for each attempt",
                extra = mapOf("tried_hosts" to triedHostsJson(tried)),
            ).toString()
        }
        listOf(UIMessagePart.Text(finalPayload))
    }
)

/** List available command presets for saved hosts. Read-only helper for the LLM. */
fun sshPresetsTool(): Tool = Tool(
    name = "ssh_presets",
    description = "List available command presets for saved SSH hosts. Each preset is a verified " +
        "common operation (build/pull/log/...) that ssh_exec_saved can run by key instead of " +
        "hand-writing a fragile command string. Returns hosts that have presets and their keys. " +
        "Call this before ssh_exec_saved(preset=...) when unsure which keys exist.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", buildJsonObject { put("type", "string"); put("description", "Optional saved host name to filter. Omit to list all hosts with presets.") })
            },
            required = emptyList(),
        )
    },
    execute = { input ->
        val hostFilter = input.jsonObjectOrNull?.optString("host")
        val out = buildJsonObject {
            put("platform_templates", SshPresets.byHost.keys.sorted().toString())
            if (hostFilter != null) {
                val presets = SshPresets.forHost(hostFilter)
                put("resolved_for_host", hostFilter)
                put("presets", presets.keys.sorted().toString())
            } else {
                SshPresets.byHost.forEach { (platform, presets) ->
                    put(platform, presets.keys.sorted().joinToString(", "))
                }
            }
            put("usage", "ssh_exec_saved(name=<host>, preset=<key>) — preset and command are mutually exclusive. " +
                "Host name is matched to a platform template by generic keyword (pc/win/windows → windows template; else linux template). " +
                "Generic per-platform operations only; project-specific commands pass explicit command.")
        }
        listOf(UIMessagePart.Text(out.toString()))
    }
)

/**
 * vault_deploy_ssh_key — 把 vault 中某 SSH 密钥的公钥部署到 saved host 的
 * authorized_keys（幂等：已存在则跳过），并验证可登录。完成"生成→分发→验证"
 * 生命周期闭环，AI 全程不见私钥明文（只读 vault 条目的 publicKey 字段）。
 */
fun vaultDeployKeyTool(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_deploy_ssh_key",
    description =
        "Deploy a vault SSH key's PUBLIC key to a saved host's ~/.ssh/authorized_keys " +
            "(idempotent: skips if already present), then verifies the host accepts it. " +
            "Completes the key lifecycle: vault_gen_key -> deploy -> connect. The private key " +
            "never leaves the vault; only the public key line is read and written.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("credential_name", buildJsonObject { put("type", "string"); put("description", "Vault credential name of the SSH key pair (must have a publicKey). See vault_credential_names.") })
                put("host_name", buildJsonObject { put("type", "string"); put("description", "Saved host name to deploy to (see list_ssh_hosts). The host's own credential is used to log in and append the key.") })
                put("remote_user", buildJsonObject { put("type", "string"); put("description", "Remote username whose authorized_keys to append to. Defaults to the saved host's user.") })
            },
            required = listOf("credential_name", "host_name"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val p = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val fail: (String) -> List<UIMessagePart> = { msg ->
            listOf(
                UIMessagePart.Text(
                    me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
                        error = me.rerere.rikkahub.data.ai.tools.ToolErrors.classifyMessage(msg),
                        message = msg,
                    ).toString()
                )
            )
        }
        // 部署公钥 = 给远端增加一个可登录身份（授权变更）→ 需要 vault 会话授权，
        // 不只靠 needsApproval（审批只管“这一次”，授权门管“凭据能否被动用”）。
        // 先读凭证名再过门：受限会话只能部署白名单内的凭证。
        val credName = p.optString("credential_name") ?: return@Tool fail("credential_name is required")
        val sessionManager = me.rerere.rikkahub.data.vault.VaultSessionManager(context)
        if (!sessionManager.hasActiveAuthorization(credName)) {
            return@Tool fail("Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool")
        }
        val hostName = p.optString("host_name") ?: return@Tool fail("host_name is required")
        val remoteUser = p.optString("remote_user")

        // 1. 读 vault 条目的公钥（明文；私钥不解密）
        val entry = vaultRepository.getByName(credName)
        if (entry == null) return@Tool fail("no vault credential: $credName")
        val pubKey = entry.publicKey?.trim()
        if (pubKey.isNullOrBlank()) {
            return@Tool fail("vault credential '$credName' has no stored public key — generate one with vault_gen_key or add the public key first")
        }
        // 先本地校验再部署：写坏的公钥行（多一个 '=' / 被截断）到远端只会得到
        // "Invalid argument" 之类的模糊报错，排查不到"存的那一行本身就是坏的"
        SshKeyGenerator.publicKeyLineIssue(pubKey)?.let { issue ->
            return@Tool fail("vault credential '$credName' public key is malformed: $issue — re-paste the public key")
        }
        val h = repo.getByName(hostName) ?: return@Tool fail("no saved host: $hostName")
        val targetUser = remoteUser ?: h.user

        // 2. 用 host 自身凭证连接，幂等追加公钥 + 收紧权限（连与跑见 deployAuthorizedKey）
        // execute 本身就是 suspend：直接调用 suspend 的部署函数，不用 runBlocking 占住线程
        // （取消可正常传导进网络调用）。
        val authPair = resolveAuthOrError(h, vaultRepository, context)
        val deployAuth = authPair.first
        val deployResult = if (deployAuth == null) {
            authPair.second ?: ToolErrors.envelopeFor(error = "invalid_argument", message = "saved host has no usable credentials", hint = "Check the parameter values and retry with corrected arguments.")
        } else {
            deployAuthorizedKey(context, h, targetUser, pubKey, deployAuth)
        }
        val deployErr = deployResult.optString("error")
        if (deployErr != null) return@Tool fail(deployErr)
        val deployOut = deployResult.optString("stdout").orEmpty() +
            deployResult.optString("stderr").orEmpty()

        // 3. 验证：用刚部署的公钥（私钥在 vault）试连执行 whoami（连与跑见 verifyVaultKeyLogin）
        val verifyAuth = vaultPrivateKeyAuth(vaultRepository, credName, context)
        val verify = if (verifyAuth == null) {
            ToolErrors.envelopeFor(error = "tool_failed", message = "credential decrypt failed")
        } else {
            verifyVaultKeyLogin(context, h, targetUser, verifyAuth)
        }
        val verifyErr = verify.optString("error")
        val verifyOut = verify.optString("stdout").orEmpty().trim()

        listOf(UIMessagePart.Text(buildJsonObject {
            put("credential", credName)
            put("host", hostName)
            put("remote_user", targetUser)
            put("action", if ("ADDED" in deployOut) "added" else if ("EXISTS" in deployOut) "already_present" else "unknown")
            put("deploy_output", deployOut.take(500))
            if (verifyErr != null) {
                put("verify", "failed")
                put("verify_error", verifyErr)
            } else {
                put("verify", "ok")
                put("verify_whoami", verifyOut)
            }
        }.toString()))
    },
)

/** 幂等追加公钥并收紧权限的远端命令（按平台分叉；长 shell 串不参与同一函数的复杂度）。 */
internal fun deployCommandFor(pubKey: String, windows: Boolean): String =
    if (windows) windowsDeployCommand(pubKey) else posixDeployCommand(pubKey)

private fun posixDeployCommand(pubKey: String): String {
    // 公钥（尤其注释字段）可能含单引号：未转义会截断 '...' 造成命令注入。走统一的单引号包裹。
    val quoted = shellSingleQuote(pubKey)
    return "umask 077; mkdir -p ~/.ssh; touch ~/.ssh/authorized_keys; " +
        "if ! grep -qF -- $quoted ~/.ssh/authorized_keys; " +
        "then echo $quoted >> ~/.ssh/authorized_keys; echo ADDED; else echo EXISTS; fi; " +
        "chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys"
}

/**
 * Windows（OpenSSH for Windows）等价部署 —— 此前一律抺 posix 命令，目标为 pc 时
 * 必然 `ParserError: if语句中的'if'后缺少"("`，部署从未生效（已复现）。
 *
 * 三个必需差异：
 * 1. **默认 shell 可能是 cmd**：用 `powershell -NoProfile -Command '<script>'` 包裹，
 *    避免依赖远端 sshd 的 `DefaultShell`；脚本内只用单引号，免引号嵌套。
 * 2. **管理员组成员不能用 `~/.ssh/authorized_keys`**：sshd 只读
 *    `%ProgramData%\ssh\administrators_authorized_keys`，写错位置 = 白部署。
 * 3. **该文件必须收紧为 Administrators + SYSTEM**，否则 sshd 拒绝加载（icacls）。
 */
private fun windowsDeployCommand(pubKey: String): String {
    val k = pubKey.replace("'", "''")
    val ps =
        "\$adm = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent())" +
            ".IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator); " +
            "if (\$adm) { \$f = Join-Path \$env:ProgramData 'ssh\\administrators_authorized_keys' } " +
            "else { \$d = Join-Path \$env:USERPROFILE '.ssh'; New-Item -ItemType Directory -Force -Path \$d | Out-Null; " +
            "\$f = Join-Path \$d 'authorized_keys' }; " +
            "if (-not (Test-Path \$f)) { New-Item -ItemType File -Force -Path \$f | Out-Null }; " +
            "if (\$adm) { icacls \$f /inheritance:r /grant 'Administrators:F' /grant 'SYSTEM:F' | Out-Null }; " +
            "\$k = '$k'; " +
            "if (Select-String -Path \$f -SimpleMatch -Quiet -Pattern \$k) { 'EXISTS' } " +
            "else { Add-Content -Path \$f -Value \$k -Encoding ascii; 'ADDED' }"
    return "powershell -NoProfile -Command '$ps'"
}

/**
 * `vault_deploy_ssh_key` 步骤 2：用 host 自身凭证连接，幂等追加公钥并收紧权限。
 * 单独抽出是为了压住 [vaultDeployKeyTool] 的圈复杂度（内联会把该函数顶过阈值）；
 * 认证解析留在调用方，本函数只负责“连 + 跑 + 收拾”。
 */
internal suspend fun deployAuthorizedKey(
    context: Context,
    h: SshHostEntity,
    targetUser: String,
    pubKey: String,
    auth: SshAuth,
): JsonObject {
    val store = RemotePlatformStore(context)
    // 实体存了显式平台时只试对应一版命令，不再两版都试；未存时沿用 banner 缓存，
    // 缓存也没有才先后试 posix / Windows 两版，命中后回填缓存。
    val explicitPlatform = RemotePlatform.platformFromStored(h.platform)
    val cached = store.get(h.host, h.port)
    // 已知平台也保留回退：缓存/显式值判错时（例如曾被判成 Windows 的 Linux 主机），
    // 只跑一版命令会让部署永远失败，且失败原因只剩「远端没有 ADDED/EXISTS」。
    val order =
        when (explicitPlatform) {
            SshPlatform.WINDOWS -> listOf(true, false)
            SshPlatform.LINUX -> listOf(false, true)
            else ->
                when (cached) {
                    true -> listOf(true, false)
                    false -> listOf(false, true)
                    null -> listOf(false, true)
                }
        }
    AppLog.i(
        "SshDeploy",
        "plan host=${h.host}:${h.port} stored=${h.platform} explicit=$explicitPlatform cached=$cached order=$order",
    )
    var last = ToolErrors.envelopeFor(error = "invalid_argument", message = "deploy not attempted", hint = "Check the parameter values and retry with corrected arguments.")
    for (windows in order) {
        val out = runOnHostOnce(context, h, targetUser, auth, deployCommandFor(pubKey, windows), 30_000)
        last = out
        val text = out.optString("stdout").orEmpty() +
            out.optString("stderr").orEmpty()
        AppLog.i(
            "SshDeploy",
            "attempt windows=$windows exit=${out.optInt("exit_code")} " +
                "err=${out.optString("error") ?: "-"} out=${text.replace("\n", " ").take(160)}",
        )
        if (text.contains("ADDED") || text.contains("EXISTS")) {
            store.put(h.host, h.port, windows)
            return out
        }
    }
    // 两版命令都没给出 ADDED/EXISTS = 远端没确认写入（shell 不认命令 / 输出没读到）。
    // 绝不能当成功返回：曾经因此“提示部署成功、authorized_keys 一个字节没变”，
    // 而调用方（工具 / UI）只看有没有 error 字段就判定成功。
    last.optString("error")?.let { return last }
    return ToolErrors.envelopeFor(
        error = "tool_failed",
        message = "deploy not confirmed (no ADDED/EXISTS in remote output): " +
            (last.optString("stdout").orEmpty() + last.optString("stderr").orEmpty()).take(200),
    )
}

/**
 * 在新会话上跑一条命令（连 + 跑 + 保证断开）；连接/执行失败返回 `{error}`。
 *
 * @Suppress 理由（本地复现）：本仓 detekt（`--build-upon-default-config` + conf/detekt.yml）
 * 下，`try/catch + finally + inline lambda` 这一结构会被算出 **~27–30** 的圈复杂度——
 * 同一逻辑去掉 try/catch 即 ≤20，人工数实质分支约 6 → 计数明显偏离 McCabe 语义，
 * 属检查器口径问题而非真实复杂度（已记入痛点待核）。故把该结构收敛到本函数唯一一处并标注抑制。
 */
@Suppress("CyclomaticComplexMethod")
internal suspend fun runOnHostOnce(
    context: Context,
    h: SshHostEntity,
    targetUser: String,
    auth: SshAuth,
    command: String,
    timeoutMs: Int,
): JsonObject {
    val session = try {
        openSshSession(newJSch(context), SshConnectTarget(h.host, h.port, targetUser, auth, extraOptions = h.sshOptions), timeoutMs)
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (e: Throwable) {
        return ToolErrors.envelopeFor(error = "tool_failed", message = "connect failed: ${e.message ?: "unknown"}")
    }
    return try {
        runOnSession(session, command, timeoutMs, null)
    } finally {
        runCatching { session.disconnect() }
    }
}

/** 从 vault 取私钥明文并做换行标准化（缺换行会 Auth fail）；解不开返回 null。 */
internal suspend fun vaultPrivateKeyAuth(
    vaultRepository: CredentialVaultRepository,
    credName: String,
    context: android.content.Context? = null,
): SshAuth? {
    // 部署验连也要过会话授权门（SSH_DEPLOY_KEY 必须授权）：无 context 时拒绝（fail-closed）。
    val isAuthorized: (suspend (String) -> Boolean)? =
        context?.let { ctx ->
            { name: String -> me.rerere.rikkahub.data.vault.VaultSessionManager(ctx).hasActiveAuthorization(name) }
        }
    val secret = (CredentialResolver(vaultRepository, isAuthorized)
        .resolve(credName, CredentialPurpose.SSH_DEPLOY_KEY, caller = "ai-tool") as? CredentialResolution.Granted)?.value
        ?: return null
    return SshAuth(password = null, privateKey = secret.ensureTrailingNewline(), passphrase = null)
}

/** `vault_deploy_ssh_key` 步骤 3：用 vault 私钥试连执行 whoami，验证部署已生效。 */
internal suspend fun verifyVaultKeyLogin(
    context: Context,
    h: SshHostEntity,
    targetUser: String,
    auth: SshAuth,
): JsonObject = runOnHostOnce(context, h, targetUser, auth, "whoami", 15_000)

/** tried 列表转 JSON 数组（结构化，便于阅读与后续自动化）。 */
private fun triedHostsJson(tried: List<Pair<String, String>>) = kotlinx.serialization.json.buildJsonArray {
    tried.forEach { (h, e) ->
        add(
            kotlinx.serialization.json.buildJsonObject {
                put("host", h)
                put("error", e)
            },
        )
    }
}

/** 连接失败归类：只透出类别，避免把底层长文案灌进上下文。 */
internal fun classifySshError(err: String): String = when {
    err.contains("timeout", true) || err.contains("timed out", true) -> "timeout"
    err.contains("UnknownHost", true) || err.contains("resolve", true) -> "dns"
    err.contains("refused", true) -> "refused"
    err.contains("host key", true) || err.contains("host_key", true) || err.contains("HostKey", true) -> "host_key"
    err.contains("auth", true) || err.contains("denied", true) || err.contains("credential", true) -> "auth"
    else -> "other"
}

/**
 * 从失败 payload 归类：**不能只看 error 标签**——标签本身是 `tcp_unreachable` /
 * `connect_failed` 这类抽象词, 不含 refused/host key 等关键词, 直接归会一律落进 "other"
 * (ECONNREFUSED 曾落进 "other")。故把底层 raw 与逐网络 attempts 一并纳入判定。
 */
internal fun classifySshPayload(payload: JsonObject): String {
    val err = payload.optString("error") ?: return "ok"
    val detail =
        buildString {
            append(err)
            payload.optString("raw")?.let { append(' ').append(it) }
            payload["attempts"]?.let { append(' ').append(it.toString()) }
        }
    return classifySshError(detail)
}
