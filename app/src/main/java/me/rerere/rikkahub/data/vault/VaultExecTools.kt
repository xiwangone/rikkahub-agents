package me.rerere.rikkahub.data.vault

import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import com.jcraft.jsch.ChannelExec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import me.rerere.rikkahub.data.log.AppLog
import org.koin.java.KoinJavaComponent.getKoin
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.local.BoundedOutputStream
import me.rerere.rikkahub.data.ai.tools.local.MAX_RETURNED_STDERR
import me.rerere.rikkahub.data.ai.tools.local.MAX_RETURNED_STDOUT
import me.rerere.rikkahub.data.ai.tools.local.RemotePlatform
import me.rerere.rikkahub.data.ai.tools.local.SshConnection
import me.rerere.rikkahub.data.ai.tools.local.SshSessionKey
import me.rerere.rikkahub.data.ai.tools.local.cacheFingerprint
import me.rerere.rikkahub.data.ai.tools.local.SshConnectTarget
import me.rerere.rikkahub.data.ai.tools.local.openSshSession
import me.rerere.rikkahub.data.ai.tools.local.sharedSshSessionCache
import me.rerere.rikkahub.data.ai.tools.local.hasKnownHostKey
import me.rerere.rikkahub.data.ai.tools.local.importLegacyVaultKnownHosts
import me.rerere.rikkahub.data.ai.tools.local.newJSch
import me.rerere.rikkahub.data.ai.tools.local.persistKnownHosts
import me.rerere.rikkahub.data.ai.tools.local.withUtf8ConsoleEncoding
import me.rerere.rikkahub.data.datastore.SshPlatform

/**
 * Vault 凭证执行与环境导出工具（`vault_export_env` / `vault_ssh_exec`）。
 *
 * 安全模型：
 * - `vault_export_env`：需有效 Vault 授权与调用审批，将解密后的凭证明文写入工作区环境文件
 *   （`/workspace/tmp/vault-env.sh`）供沙箱脚本 `source`；工具向 AI 返回的内容不含明文，
 *   仅含已导出变量名列表、文件路径与用完立即删除提醒。
 * - `vault_ssh_exec`：SSH 私钥或密码只在 App 进程内存中通过 JSch 加载使用，不落盘，
 *   工具返回值仅含命令执行输出。凭证须通过目的地绑定（`metaJson.endpoint`，绑定后
 *   host 必须命中）与类型校验（`auth=key` 须为 ssh-key 类型，`auth=password` 须为
 *   basic-auth 类型），否则拒绝。
 */

/** vault_export_env — 工具桥：把密钥库凭证解密值导出为沙箱环境变量文件（工具返回值不含明文；但导出文件本身在工作区内，可被工作区文件工具读回——值一旦导出即视为模型可见，用完立即删除）。 */
fun vaultExportEnvTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_export_env",
    description =
        "Export decrypted vault credentials into a sandbox env file (/workspace/tmp/vault-env.sh) " +
            "so sandbox CLI scripts can source them. Requires an active vault authorization (30min or forever). " +
            "The tool's return value contains no plaintext values — only exported credential names are returned. " +
            "But the exported file itself lives in the workspace and can be read back by workspace file tools, " +
            "so treat the values as visible to the model once exported. " +
            "Usage: vault_export_env(names=[...]) or no args to export all. After use, delete the file.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put(
                        "names",
                        buildJsonObject {
                            put("type", "array")
                            put("description", "Credential names to export (default: all)")
                            put("items", buildJsonObject { put("type", "string") })
                        },
                    )
                    // 目标工作区：不传 = 第一个工作区（旧行为）；传了 = 指定区。
                    // 工具执行上下文拿不到调用方工作区，不传时会写到第一个本地工作区，
                    // 调用方在别的区既 source 不到也删不掉（明文会滞留）。显式指向 SSH
                    // 工作区时还要再传 confirm=true 二次确认。
                    put(
                        "workspace",
                        buildJsonObject {
                            put("type", "string")
                            put("description", "Target workspace label (name#id-prefix, from workspace_list) or full id; a plain name is not accepted; default = first local workspace")
                        },
                    )
                    put(
                        "confirm",
                        buildJsonObject {
                            put("type", "boolean")
                            put("description", "Set true to confirm a remote (SSH) workspace as the source or destination for plaintext credentials. Required when workspace names an SSH workspace; ignored for local workspaces. Default false (remote targets are refused without it).")
                        },
                    )
                    put(
                        "ttl_hours",
                        buildJsonObject {
                            put("type", "integer")
                            put("description", "Hours before the plaintext file is deleted automatically (default 4; 0 = keep it). Also written into the file header as expires_at.")
                        },
                    )
                },
            required = emptyList(),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input ->
        val wsRepository =
            runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
        if (wsRepository == null) {
            ToolApprovalPreparation.Failed(listOf(UIMessagePart.Text("❌ Workspace unavailable")))
        } else {
            prepareVaultExportApprovalInput(wsRepository, input, "tmp/vault-env.sh")
        }
    },
    execute = { params -> runVaultExportEnv(context, repository, (params.jsonObjectOrNull ?: JsonObject(emptyMap()))) },
)

private suspend fun runVaultExportEnv(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    o: kotlinx.serialization.json.JsonObject,
): List<UIMessagePart> {
    val fail: (String) -> List<UIMessagePart> = { msg ->
        ToolErrors.partsFor(ToolErrors.classifyMessage(msg), msg)
    }
    val sessionManager = VaultSessionManager(context)
    if (!sessionManager.hasActiveAuthorization()) {
        return fail("Not authorized: complete Vault authorization first (next to the session input box, 30 minutes or always valid), then call this tool")
    }
    val requested = o["names"]?.jsonArrayOrNull?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val entries = repository.getAll()
    val selected = if (requested.isNullOrEmpty()) entries else entries.filter { it.name in requested }
    if (selected.isEmpty()) return fail("No credentials to export (use vault_credential_names to list available names)")

    val ttlHours = (o.optInt("ttl_hours") ?: VaultExportCleanup.defaultTtlHours()).coerceIn(0, 24 * 365)
    val expiresAtMs = if (ttlHours > 0) System.currentTimeMillis() + ttlHours * 3_600_000L else null
    val expiresLabel = expiresAtMs?.let { java.time.Instant.ofEpochMilli(it).toString() } ?: "never"
    val lines =
        mutableListOf(
            "#!/bin/bash",
            "# vault-env — generated by vault_export_env; expires_at: $expiresLabel",
            "",
        )
    val exported = mutableListOf<String>()
    val failures = mutableListOf<String>()
    // 必须传 isAuthorized：EXPORT 的 requiresAuthorization = true，缺省 null 时
    // 每个条目都返回 NotAuthorized；且按名过滤——受限会话只能导出白名单内的凭证。
    val resolver = CredentialResolver(
        repository,
        isAuthorized = { name -> sessionManager.hasActiveAuthorization(name) },
        biometricGate = vaultBiometricGate(context),
    )
    collectVaultEnvExports(selected, resolver, lines, exported, failures)
    if (exported.isEmpty()) return fail("No credentials exported:\n" + failures.joinToString("\n") { "· $it" })

    val wsRepository =
        runCatching { getKoin().get<me.rerere.rikkahub.data.repository.WorkspaceRepository>() }.getOrNull()
            ?: return fail("Workspace unavailable")
    val destination =
        resolveVaultExportDestination(wsRepository, o, "tmp/vault-env.sh")
            .getOrElse { return fail(it.message ?: "Cannot resolve target workspace") }
    val target = destination.target
    val path = destination.path
    lines[2] = "# delete after use: rm -f $path"
    val writeResult = runCatching {
        writeVaultExportFile(target.id, path, lines.joinToString("\n")) { id, absolutePath, content, overwrite, mode ->
            wsRepository.writeAbsoluteText(id, absolutePath, content, overwrite, mode)
        }
    }.onFailure {
        if (it is CancellationException) throw it
        AppLog.w("VaultTools", "Failed to write vault-env.sh", it)
    }
    if (writeResult.isFailure) {
        val reason = writeResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
        return fail("Failed to write the sandbox env file" + (reason?.let { ": $it" } ?: ""))
    }
    VaultExportCleanup.registerIfTtl(target.id, "tmp/vault-env.sh", ttlHours, expiresAtMs)

    return listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("exported", JsonArray(exported.map { JsonPrimitive(it) }))
                put("workspace", target.name)
                put("workspaceId", target.id)
                put("path", path)
                put("target", vaultTargetNote(target, path))
                put("expiresAt", expiresLabel)
                put("hint", "⚠ This file is **fully plaintext** (${exported.size} entries in total) and lives in workspace '${target.name}'. Source it there (source $path). ${if (ttlHours > 0) "It is deleted automatically when its TTL expires ($expiresLabel); pass ttl_hours=0 to keep it." else "ttl_hours=0: it is kept and must be deleted manually (rm -f $path)."} When reporting, the AI must **explicitly tell the user** which workspace holds the plaintext file and when it will be removed.")
            }.toString(),
        ),
    )
}

private suspend fun collectVaultEnvExports(
    selected: List<me.rerere.rikkahub.data.db.entity.VaultCredentialEntity>,
    resolver: CredentialResolver,
    lines: MutableList<String>,
    exported: MutableList<String>,
    failures: MutableList<String>,
) {
    for (entry in selected) {
        // 文件型凭证不能进 env 文件（值是标记 + Base64）；显式跳过并说明，不静默导出坏值。
        val skipReason = vaultExportSkipReason(entry.name, entry.type)
        if (skipReason != null) {
            failures += skipReason
            continue
        }
        when (val r = resolver.resolve(entry.name, CredentialPurpose.EXPORT, caller = "ai-tool")) {
            is CredentialResolution.Granted -> {
                lines += "export ${entry.name}=${vaultShellSingleQuote(r.value)}"
                exported += entry.name
            }
            else -> failures += r.message
        }
    }
}

/** Entries whose value is not a plain env string, with the channel to use instead. */
private fun vaultExportSkipReason(name: String, type: String): String? = when (CredentialType.normalize(type)) {
    CredentialType.FILE ->
        "$name: file credential, inject it with vault_export_file instead"
    CredentialType.MULTI, CredentialType.MTLS, CredentialType.SSH_CERT, CredentialType.SAML ->
        "$name: typed credential, inject it with vault_http_exec/vault_ssh_exec instead of env export"
    else -> null
}

private fun vaultShellSingleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

/**
 * 使用凭证库中的 SSH 私钥或密码连接服务器执行命令。
 * 凭证值只走内存（JSch 字节加载），不落盘、不进上下文。
 * Host key：首次出现的主机按 TOFU 记录指纹后连接，由逐次审批把关
 * （凭证只在批准后解密发送）；指纹变化仍拒绝，须显式确认后走
 * ssh_forget_host_key 清除旧记录。
 */
fun vaultSshExecTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_ssh_exec",
    description =
        "Connect to a server via SSH using a credential stored in the vault " +
            "(private key or password), run a single command, and return its output. " +
            "auth may be omitted: inferred from credential type (ssh-key/ssh-certificate -> key, basic-auth -> password). " +
            "An ssh-certificate credential presents its OpenSSH user certificate with the paired private key; expired certificates fail before connecting. " +
            "user may be omitted when credential metadata has username/account or endpoint user@host. " +
            "The credential must match the auth kind, and if the credential has an endpoint bound " +
            "in its metadata, the host must match that endpoint. " +
            "The host key policy is trust-on-first-use: a first-seen host is accepted and its key " +
            "recorded in known_hosts; a CHANGED key is refused (call ssh_forget_host_key only with " +
            "explicit user confirmation). " +
            "Approval required before connecting.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put("host", buildJsonObject { put("type", "string"); put("description", "Server host or IP") })
                    put("port", buildJsonObject { put("type", "integer"); put("description", "SSH port (default 22)") })
                    put("user", buildJsonObject { put("type", "string"); put("description", "SSH username; omit to use credential metadata username/account/endpoint") })
                    put("auth", buildJsonObject { put("type", "string"); put("description", "'key' or 'password'; omit to infer from credential type") })
                    put("credential_name", buildJsonObject { put("type", "string"); put("description", "Vault credential name holding the private key or password") })
                    put("command", buildJsonObject { put("type", "string"); put("description", "Command to run on the server") })
                    put("platform", buildJsonObject { put("type", "string"); put("description", "Remote platform: 'auto' (default; falls back to the SSH banner result, then command-shape heuristics), 'linux' or 'windows'. Pass explicitly when the remote platform is known so output encoding picks the right form on the first call.") })
                    put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Timeout (default 30)") })
                },
            required = listOf("host", "credential_name", "command"),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input ->
        val name = input.jsonObjectOrNull?.optString("credential_name")
        if (name.isNullOrBlank() || VaultSessionManager(context).hasActiveAuthorization(name)) {
            me.rerere.ai.core.ToolApprovalPreparation.Prepared(input)
        } else {
            me.rerere.ai.core.ToolApprovalPreparation.Failed(
                listOf(
                    UIMessagePart.Text(
                        vaultErrorEnvelope(
                            code = "vault_not_authorized",
                            stage = "approval_precheck",
                            hint = "Complete Vault authorization first (30 minutes or always valid), then call this tool again",
                        ),
                    ),
                ),
            )
        }
    },
    execute = { params -> runVaultSshExec(context, repository, (params.jsonObjectOrNull ?: JsonObject(emptyMap()))) },
)

/** vault_ssh_exec 执行体（独立函数避免 lambda label 问题）。 */
private suspend fun runVaultSshExec(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    o: kotlinx.serialization.json.JsonObject,
): List<UIMessagePart> {
    val fail: (String) -> List<UIMessagePart> = { msg ->
        listOf(UIMessagePart.Text(vaultErrorEnvelope("invalid_argument", "validate_params", msg)))
    }
    val host = o.optString("host") ?: return fail("host is required")
    val port = o.optInt("port") ?: 22
    val credName = o.optString("credential_name") ?: return fail("credential_name is required")
    // Infer user/auth from credential type and metadata; explicit parameters win.
    // Missing entry degrades to explicit-parameter requirements below.
    val (user, auth) = vaultSshUserAuthFor(repository, credName, o)
        ?: return fail("user/auth could not be inferred; pass user and auth explicitly (key/password)")
    val command = o.optString("command") ?: return fail("command is required")
    val platform = o.optString("platform")?.let { SshPlatform.fromPreference(it) }
    val timeout = (o.optInt("timeout_seconds") ?: 30).coerceIn(5, 300)

    // SSH_AUTH 现需会话授权：不传 isAuthorized 会直接被拒（值不出进程 ≠ 不要紧，
    // AI 能借此在任意已配主机上执行命令）；且按凭证名过滤——受限会话只能用白名单内的凭证。
    // 解析器复核时同样按名过滤：限名会话只能用白名单内的凭证。
    val sessionManager = VaultSessionManager(context)
    if (!sessionManager.hasActiveAuthorization(credName)) {
        return listOf(
            UIMessagePart.Text(
                vaultErrorEnvelope(
                    "vault_not_authorized",
                    "authorize",
                    "Complete Vault authorization first (30 minutes or always valid), then call this tool",
                ),
            ),
        )
    }
    // auth 取值先验：无效取值不应走到凭证解析（否则类型校验会先报"类型不匹配"，掩盖真正的参数错）。
    if (auth != "key" && auth != "password") return fail("auth only supports key/password")
    vaultSshParamError(host, user, port)?.let { return fail(it) }
    val resolved =
        CredentialResolver(
            repository,
            isAuthorized = { name -> sessionManager.hasActiveAuthorization(name) },
            biometricGate = vaultBiometricGate(context),
        ).resolve(
                credName,
                CredentialPurpose.SSH_AUTH,
                caller = "ai-tool",
                destination = CredentialDestination.Ssh(host, port, user),
                use = if (auth == "key") CredentialUse.SSH_KEY else CredentialUse.SSH_PASSWORD,
            )
    val granted = resolved as? CredentialResolution.Granted ?: return listOf(
        UIMessagePart.Text(vaultErrorEnvelope("credential_unavailable", "resolve_credential", resolved.message)),
    )
    val secret = granted.value
    // SSH certificate pairing: private key plus -cert.pub line from the
    // credential value (or the public-key column). Parse failures and expiry
    // are explicit envelope errors before any connection attempt.
    val sshCert = if (CredentialBinding.effectiveType(granted.entry, secret) == CredentialType.SSH_CERT) {
        runCatching {
            val pairing = VaultSshCertValue.parse(secret, granted.entry.publicKey)
            me.rerere.rikkahub.data.ai.tools.local.validateSshCertificate(pairing.certificate)
            pairing
        }.getOrElse { e ->
            return listOf(
                UIMessagePart.Text(
                    vaultErrorEnvelope(
                        "ssh_certificate_invalid",
                        "resolve_credential",
                        safeVaultErrorMessage(e.message, "ssh certificate is not usable"),
                    ),
                ),
            )
        }
    } else {
        null
    }

    return runCatching {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            executeVaultSshSession(
                context,
                repository,
                VaultSshCall(
                    host = host,
                    port = port,
                    user = user,
                    auth = auth,
                    secret = sshCert?.privateKey ?: secret,
                    command = command,
                    timeout = timeout,
                    platform = platform,
                    certificate = sshCert?.certificate,
                    passphrase = sshCert?.passphrase,
                ),
            )
        }
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        if (isVaultHostKeyChange(e.message)) {
            // Vault 侧无 saved host 实体，不接轮换开关，只把错误翻译成结构化信封
            // （与 SshTool 的 host_key_changed 分支同口径）。
            listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "host_key_changed",
                        message = "host_key_changed",
                        hint = "Stored key for $host doesn't match what the server presented. If the user trusts this host (e.g. they just reinstalled it), call ssh_forget_host_key with host=\"$host\" then retry. Do NOT forget the key without explicit user confirmation — a changed key can also indicate an attacker.",
                        extra = ToolErrors.extraOf("host" to host, "raw" to safeVaultErrorMessage(e.message, "")),
                    ).toString(),
                ),
            )
        } else {
            listOf(UIMessagePart.Text(vaultErrorEnvelope("ssh_execution_failed", "execute", safeVaultErrorMessage(e.message, "SSH execution failed"))))
        }
    }
}

/**
 * 主机密钥变化判定（收窄：只认"密钥已变更"的确切报错）。
 *
 * 之前这里是裸子串（"HostKey" / "host key"），会把 "HostKey algorithm … not
 * supported" 这类与变更无关的失败也判成 host_key_changed，信封里的 hint 还会教模型
 * 去调 ssh_forget_host_key——没变过的 key 被忘掉，等于帮攻击者清信任。把校验
 * 接到 AcceptNewHostKeyRepository 后，变更时 JSch 抛的就是 "HostKey has been changed"，
 * 只认这句 + OpenSSH 的同义报错即可。
 */
internal fun isVaultHostKeyChange(msg: String?): Boolean {
    val m = msg.orEmpty()
    return m.contains("HostKey has been changed", ignoreCase = true) ||
        m.contains("identification has changed", ignoreCase = true)
}

/** One vault_ssh_exec call: target, auth material, command, and platform hint. */
private data class VaultSshCall(
    val host: String,
    val port: Int,
    val user: String,
    val auth: String,
    val secret: String,
    val command: String,
    val timeout: Int,
    /** Explicit platform; AUTO/omitted falls back to the SSH banner. */
    val platform: SshPlatform? = null,
    val certificate: String? = null,
    val passphrase: String? = null,
)

private suspend fun executeVaultSshSession(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    call: VaultSshCall,
): List<UIMessagePart> {
    val (host, port, user, auth, secret, command, timeout, platform, certificate, passphrase) = call
    // 与 AI 侧共用同一 known_hosts：首次连接按 TOFU 记录指纹（审批把关，
    // 见 vaultSshExecTool），这里的校验负责变更/新类型拒绝，一处拒绝、处处拒绝。
    // 旧 vault_known_hosts 的条目
    // 一次性并入共用文件（共用侧已有记录时以共用为准），此后不再读写旧文件
    // （旧文件留盘，ssh_forget_host_key 仍会清理它）。
    // 短时会话复用（B-2）：同一 (host, port, user, 凭证) 在 90 秒内连续调用不再
    // newJSch + 完整握手；vault 无网络探测，networkLabel 传 null 跳过校验。
    // isFirstConnect 只在真正新建会话时才计算——缓存命中时必为 false。
    val sshAuth = if (auth == "key") {
        me.rerere.rikkahub.data.ai.tools.local.SshAuth(
            privateKey = secret,
            passphrase = passphrase,
            certificate = certificate,
        )
    } else {
        me.rerere.rikkahub.data.ai.tools.local.SshAuth(password = secret)
    }
    val cacheKey = SshSessionKey(host, port, user, sshAuth.cacheFingerprint(), jump = null)
    var isFirstConnect = false
    val leased = sharedSshSessionCache.acquire(cacheKey, networkLabel = null) {
        val jsch = newJSch(context)
        val legacyVaultFile = java.io.File(context.filesDir, "vault_known_hosts")
        if (importLegacyVaultKnownHosts(jsch.hostKeyRepository, legacyVaultFile) > 0) {
            persistKnownHosts(jsch)
        }
        isFirstConnect = !hasKnownHostKey(jsch.hostKeyRepository, host, port)
        // 统一走 openSshSession：共用 TunnelRouter 隧道解析、IPv4 优先解析、Fake-IP 拦截、
        // AcceptNewHostKeyRepository 校验、有界 Socket 连接超时与保活参数，消除第二套建连样板。
        val session = openSshSession(
            jsch = jsch,
            target = SshConnectTarget(host, port, user, sshAuth),
            timeoutMs = timeout * 1000,
        )
        SshConnection(session, null)
    }
    val session: com.jcraft.jsch.Session = leased.session
    // 通道打不开/执行中抛错（含取消）都视为会话不可再用：标志位保持 false，finally 里
    // 失效，下次调用重建——不用 catch (e: Throwable)，避免 TooGenericExceptionCaught。
    var execSucceeded = false
    // 输出上限与 ssh_exec_saved 同口径：有界采集、截断带可见标注，防大输出打爆堆与上下文。
    val oBuf = BoundedOutputStream(MAX_RETURNED_STDOUT)
    val eBuf = BoundedOutputStream(MAX_RETURNED_STDERR)
    val outcome: ChannelExecOutcome =
        try {
            val channel = session.openChannel("exec") as ChannelExec
            try {
                // 显式平台优先；未显式指定时用本次建连读到的 banner 判定
                val explicitWindows = when (platform) {
                    SshPlatform.WINDOWS -> true
                    SshPlatform.LINUX -> false
                    else -> null
                }
                channel.setCommand(withUtf8ConsoleEncoding(command, explicitWindows ?: RemotePlatform.isWindowsServer(session.serverVersion)))
                // 输出由 JSch 直写我们给的流（setOutputStream/setErrStream）：读 channel.inputStream
                // 收不到字节（exit_code 正确、stdout/stderr 全空），与 ssh_exec_saved 的
                // runOnSession 同一写法。空 stdin 让它立即 EOF，否则读 stdin 的命令会挂到超时。
                channel.setOutputStream(oBuf)
                channel.setErrStream(eBuf)
                channel.setInputStream(java.io.ByteArrayInputStream(ByteArray(0)))
                channel.connect(timeout * 1000)
                val timedOut = awaitChannelClosed(channel, System.currentTimeMillis() + timeout * 1000L)
                if (timedOut) {
                    runCatching { channel.sendSignal("KILL") }
                }
                val result = ChannelExecOutcome(oBuf, eBuf, if (timedOut) -1 else channel.exitStatus, timedOut)
                execSucceeded = true
                result
            } finally {
                runCatching { channel.disconnect() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.jcraft.jsch.JSchException) {
            return partialFailureOrThrow(e, oBuf, eBuf, repository)
        } catch (e: java.io.IOException) {
            return partialFailureOrThrow(e, oBuf, eBuf, repository)
        } finally {
            if (!execSucceeded || !session.isConnected) sharedSshSessionCache.invalidate(cacheKey, session) else sharedSshSessionCache.release(cacheKey, session)
        }
    val (outBuf, errBuf, exit, timedOut) = outcome
    val allSecrets = allVaultSecrets(repository)
    val stdout = SecretMasker.mask(outBuf.snapshot().trim(), allSecrets)
    val stderr = SecretMasker.mask(errBuf.snapshot().trim(), allSecrets)
    if (timedOut) {
        // Same command_timeout envelope as SshTool.runOnSession: a bare exit=-1 is
        // indistinguishable from a real exit code, so the timeout must be explicit.
        return listOf(
            UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = "command_timeout",
                    message = "Command timed out",
                    hint = "Command did not complete within ${timeout}s. Increase timeout_seconds and retry. Partial stdout/stderr captured before the timeout is included.",
                    extra = ToolErrors.extraOf("partial_stdout" to stdout, "partial_stderr" to stderr),
                ).toString(),
            ),
        )
    }
    // 输出对齐（B-2 / T6）：成功分支原来是纯文本拼接（exit=0\n--- stdout ---\n...），
    // 与超时分支的 JSON 信封、以及 ssh_exec_saved 的结构化 JSON
    //（success/exit_code/stdout/stderr）不一致。统一为结构化 JSON 信封，字段与
    // ssh_exec_saved 相同；首次连接提示改放 note 字段（原文案不变）。
    return listOf(UIMessagePart.Text(buildVaultSshExecResult(exit, stdout, stderr, isFirstConnect).toString()))
}

/**
 * 执行中途失败时带回已采集的 partial 输出；一点输出都没有时原样抛出，
 * 保留上层对主机密钥变化等错误的分流。
 */
private suspend fun partialFailureOrThrow(
    e: Exception,
    oBuf: BoundedOutputStream,
    eBuf: BoundedOutputStream,
    repository: CredentialVaultRepository,
): List<UIMessagePart> {
    val partialOut = oBuf.snapshot().trim()
    val partialErr = eBuf.snapshot().trim()
    if (partialOut.isEmpty() && partialErr.isEmpty()) throw e
    val allSecrets = allVaultSecrets(repository)
    return listOf(
        UIMessagePart.Text(
            ToolErrors.envelopeFor(
                error = "ssh_execution_failed",
                message = "SSH execution failed: ${safeVaultErrorMessage(e.message, "unknown error")}",
                hint = "The connection failed mid-command; partial stdout/stderr captured before the failure is included.",
                extra = ToolErrors.extraOf(
                    "partial_stdout" to SecretMasker.mask(partialOut, allSecrets),
                    "partial_stderr" to SecretMasker.mask(partialErr, allSecrets),
                ),
            ).toString(),
        ),
    )
}

/**
 * vault_ssh_exec 成功时的结构化结果，与 ssh_exec_saved 的字段结构一致：
 * success（exit==0）/ exit_code / stdout / stderr；首次连接时多一个 note
 * （指纹已记录、下次起校验）。internal 供单测钉住字段。
 */
internal fun buildVaultSshExecResult(
    exitCode: Int,
    stdout: String,
    stderr: String,
    isFirstConnect: Boolean,
): JsonObject = buildJsonObject {
    put("success", exitCode == 0)
    put("exit_code", exitCode)
    put("stdout", stdout)
    put("stderr", stderr)
    if (isFirstConnect) {
        put("note", "First connection; this host fingerprint was recorded and will be verified on later connections")
    }
}

/** One exec channel run: captured streams, exit code, and whether the deadline hit first. */
private data class ChannelExecOutcome(
    val stdout: BoundedOutputStream,
    val stderr: BoundedOutputStream,
    val exitCode: Int,
    val timedOut: Boolean,
)

/**
 * 等 exec channel 关闭到 deadline；到点没关返回 true（timedOut）。
 *
 * 取消语义（P2-10）：用 delay 代替 Thread.sleep 轮询，每轮检查取消——工具调用被取消
 * （如回合预算到期）时立即抛 CancellationException，不再等到 300s 超时才退出；
 * channel 的关闭由调用方 finally 的 disconnect 兜底。internal 供单测用假 channel 验证取消时效。
 * 输出不在这里读：调用方在 connect 前已把流交给 setOutputStream/setErrStream。
 */
internal suspend fun awaitChannelClosed(
    channel: ChannelExec,
    deadline: Long,
): Boolean {
    while (!channel.isClosed) {
        if (System.currentTimeMillis() >= deadline) return true
        delay(20)
    }
    return false
}

/** OPENSSH 私钥末尾换行标准化：缺末尾换行时补上（否则 JSch 认证失败）。 */
internal fun String.ensureTrailingNewline(): String = if (endsWith("\n")) this else "$this\n"

/** vault_ssh_exec 参数边界：host/user 非空、端口在合法范围；合法返回 null。 */
internal fun vaultSshParamError(host: String, user: String, port: Int): String? = when {
    host.isBlank() || user.isBlank() -> "host and user must not be blank"
    port !in 1..65535 -> "port must be between 1 and 65535"
    else -> null
}

/** Infer ssh user/auth pair; null when either cannot be determined. */
private suspend fun vaultSshUserAuthFor(
    repository: CredentialVaultRepository,
    credName: String,
    o: JsonObject,
): Pair<String, String>? {
    val entry = repository.getByName(credName)
    val meta = entry?.let { CredentialMeta.decode(it.metaJson) } ?: emptyMap()
    val user = inferVaultSshUser(meta, o.optString("user")) ?: return null
    val auth = inferVaultSshAuth(entry?.type.orEmpty(), o.optString("auth")) ?: return null
    return user to auth
}
