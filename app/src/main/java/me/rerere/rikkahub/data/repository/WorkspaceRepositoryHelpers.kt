package me.rerere.rikkahub.data.repository

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.ai.tools.local.JumpResolution
import me.rerere.rikkahub.data.ai.tools.local.resolveJump
import me.rerere.rikkahub.data.ai.tools.local.RemotePlatform
import me.rerere.rikkahub.data.ai.tools.local.RemotePlatformStore
import me.rerere.rikkahub.data.ai.tools.local.SshHostProbeStore
import me.rerere.rikkahub.data.ai.tools.local.probePreferredWindows
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.datastore.SshHostProbeMode
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshWorkspaceDraft
import me.rerere.rikkahub.data.model.SshInlineCredentials
import me.rerere.rikkahub.data.model.effectiveInlineSecret
import me.rerere.rikkahub.data.model.inlineSecretOrNull
import me.rerere.rikkahub.data.model.isInlinePassphraseOnlyEdit
import me.rerere.rikkahub.data.model.SshWorkspaceSettings
import me.rerere.rikkahub.data.vault.CredentialDestination
import me.rerere.rikkahub.data.vault.CredentialPurpose
import me.rerere.rikkahub.data.vault.CredentialResolution
import me.rerere.rikkahub.data.vault.CredentialResolver
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX
import me.rerere.rikkahub.data.vault.ensureTrailingNewline
import me.rerere.rikkahub.data.vault.isVaultReference
import me.rerere.rikkahub.data.vault.message
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceDistroInfo
import me.rerere.workspace.WorkspaceEnvironmentInfo
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionConfig
import me.rerere.workspace.ssh.SshHostProbe
import me.rerere.workspace.ssh.SshJumpHostConfig
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.authTypeForCredentials
import me.rerere.workspace.ssh.normalizeFallbackAddresses
import me.rerere.workspace.ssh.parseFallbackAddressText
import me.rerere.workspace.ssh.probeBudgetMs
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.rikkahub.data.log.AppLog

/**
 * 仓库层取会话授权检查：从 Koin 取应用 Context，构造按名过滤的检查函数。
 * 拿不到 Context 时返回 null → [CredentialResolver] 拒绝（fail-closed），
 * 避免 df5ad9c71 之后“无检查可用就放行”的旧语义（本函数是仓库层唯一能拿到
 * Context 的地方——仓库函数本身没有 Context 参数）。
 */
internal fun vaultSessionAuthCheck(): (suspend (String) -> Boolean)? =
    runCatching { getKoin().get<Context>() }.getOrNull()
        ?.let { ctx ->
            { name: String -> me.rerere.rikkahub.data.vault.VaultSessionManager(ctx).hasActiveAuthorization(name) }
        }

/** chroot 开启失败的原因：UI 按此取本地化文案（异常 message 保留英文供日志排障）。 */

/**
 * 表单里的裸条目名（不带 `$$`）若在凭证库真实存在，按引用处理。
 *
 * 不带前缀的内容默认是一次性明文；但库里已有的条目名与明文形态相同，只能靠
 * 「库里有没有这条」区分——否则习惯直接填 `MY_SSH_PW` 的人会把名字当密码发出去。
 */
/**
 * 裸条目名（不带 `$$`）与库里已有条目同名时改写成 `$$名字`，否则返回 null。
 *
 * 不 trim（首尾空格是合法的密码字符）；无前后空格的裸名查不到时再按归一化后的
 * 名查一次，与解析时的「精确 → 归一」二次查找同口径。
 */
internal suspend fun bareVaultNameToRef(input: String, lookup: suspend (String) -> String?): String? {
    if (input.isEmpty() || input.startsWith(VAULT_REF_PREFIX)) return null
    lookup(input)?.let { return "$VAULT_REF_PREFIX$it" }
    if (input == input.trim()) {
        val normalized = CredentialVaultRepository.normalizeName(input)
        if (normalized != input) {
            lookup(normalized)?.let { return "$VAULT_REF_PREFIX$it" }
        }
    }
    return null
}

private suspend fun WorkspaceRepository.adoptBareCredentialNames(draft: SshWorkspaceDraft): SshWorkspaceDraft {
    if (draft.authType == SshAuthType.NONE) return draft

    // 查库失败按「不是条目名」处理（原样保留、按一次性明文走），不让一次库读失败把保存拦下；
    // 引用本身的存在性由后续 verifyCredentials 校验。
    val lookup: suspend (String) -> String? = { name ->
        runCatching { vaultRepository.getByName(name)?.name }.getOrNull()
    }
    val passwordRef = bareVaultNameToRef(draft.passwordRef, lookup) ?: draft.passwordRef
    val privateKeyRef = bareVaultNameToRef(draft.privateKeyRef, lookup) ?: draft.privateKeyRef
    val passphraseRef = bareVaultNameToRef(draft.passphraseRef, lookup) ?: draft.passphraseRef
    if (passwordRef == draft.passwordRef && privateKeyRef == draft.privateKeyRef &&
        passphraseRef == draft.passphraseRef
    ) {
        return draft
    }
    return draft.copy(
        passwordRef = passwordRef,
        privateKeyRef = privateKeyRef,
        passphraseRef = passphraseRef,
    )
}

    /** 用一条临时连接测试 SSH 配置; [id] 不为空时, 表单里留空的凭证条目沿用该工作区已保存的 */
internal suspend fun WorkspaceRepository.probeSshImpl(id: String?, draft: SshWorkspaceDraft): SshProbeResult {
        val previous = id?.let { dao.getById(it)?.sshSettings() }
        val effective = adoptBareCredentialNames(draft)
        val settings = effective.toSettings(previous)
        // 一次性工作区凭据栏留空时回退到内存里已有的凭据（只改端口/目录也能测连）；
        // 私钥留空只改口令时用内存私钥 + 新口令合成，见 effectiveInlineSecret。
        val inlineSecret = effective.effectiveInlineSecret(
            inline = settings.inlineCredential,
            stored = id?.let(SshInlineCredentials::get),
        )
        val config = withContext(Dispatchers.IO) {
            toConnectionConfig(
                settings,
                audit = false,
                inlineSecret = inlineSecret,
            )
        }
        // 设置为关闭时不跑探针（hostProbe 保持 null，不写缓存）；其余两档都走显式入口跑一次。
        val includeHostProbe = settingsStore.settingsFlow.value.sshHostProbe != SshHostProbeMode.OFF
        val result = runInterruptible(Dispatchers.IO) { sshPool.probe(config, includeHostProbe) }
        // 测试连接每次重跑探针（手动刷新入口）：探针结果写回探针缓存（app SSH 与
        // 工作区共用同一份），平台结论同时写回平台缓存（探针优先于 banner）。
        // 探针失败只记 null，不影响本次测试连接结果；写缓存失败同样不影响。
        val hostProbe = result.hostProbe
        if (hostProbe != null) {
            val context = runCatching { getKoin().get<Context>() }.getOrNull()
            if (context != null) {
                try {
                    SshHostProbeStore(context).put(config.host, config.port, hostProbe, config.username)
                    RemotePlatformStore(context).put(config.host, config.port, hostProbe.isWindows)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // 写缓存失败不影响本次测试连接结果
                }
            }
        }
        return result
    }

    /**
     * 新建 ([id] 为 null) 或更新 SSH 工作区。落库的只有连接参数与凭证库条目名,
     * 建连时才解析出明文, 用完即弃。
     */
internal suspend fun WorkspaceRepository.saveSshImpl(id: String?, draft: SshWorkspaceDraft): WorkspaceEntity {
        val existing = id?.let { dao.getById(it) ?: error("Workspace not found: $id") }
        // 自托管沙箱的宿主连接配置同样走这个编辑面，保存时保留 SANDBOX 类型与沙箱配置。
        require(existing == null || existing.isSsh() || existing.isSandbox()) {
            "Not an SSH workspace: $id"
        }
        val finalName = draft.name.trim().ifBlank { "Workspace" }
        require(!isNameTaken(finalName, excludeId = id)) {
            "Workspace name already exists: $finalName"
        }
        // 测试连接时远程目录可以留空（用登录主目录兜底），落库时不行：
        // 空目录会退化成 "/" 把整台机器的文件系统当工作区
        require(draft.remoteDir.isNotBlank()) { "Remote directory is required" }
        val effective = adoptBareCredentialNames(draft)
        val settings = effective.toSettings(existing?.sshSettings())
        val inlineSecret = effective.effectiveInlineSecret(
            inline = settings.inlineCredential,
            stored = id?.let(SshInlineCredentials::get),
        )
        // 私钥留空只改口令却拿不到内存里的私钥：新口令无处安放，不能「保存成功」后静默丢掉
        // （编辑页校验已拦，这里兜住其他入口）。
        if (settings.inlineCredential && effective.isInlinePassphraseOnlyEdit() && inlineSecret == null) {
            throw SshCredentialUnavailableException()
        }
        // 保存前确认引用的凭证条目确实在库且能解密, 免得建好工作区才在首次连接时发现取不到
        verifyCredentials(settings)
        // 跳板机名写错或凭证不可用时也在这里拦下, 否则工作区建好也连不上
        resolveJumpHostConfig(settings)
        val now = System.currentTimeMillis()
        val config = JsonInstant.encodeToString(settings)
        val workspace = existing?.copy(
            name = finalName,
            sshConfig = config,
            updatedAt = now,
        ) ?: Uuid.random().toString().let { newId ->
            WorkspaceEntity(
                id = newId,
                name = finalName,
                root = newId,
                // 远程工作区不需要安装 Rootfs, 视为 shell 已就绪
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = now,
                updatedAt = now,
                type = WorkspaceType.SSH.name,
                sshConfig = config,
            )
        }
        dao.upsert(workspace)
        // 一次性凭据的明文只进进程内存，随工作区 id 绑定；切换回凭证库引用或删除时清掉旧值
        if (settings.inlineCredential && inlineSecret != null) {
            SshInlineCredentials.put(workspace.id, inlineSecret)
        } else if (!settings.inlineCredential) {
            // 只在明确切回凭证库引用时清内存；沿用一次性模式但表单留空 = 保留原值
            SshInlineCredentials.remove(workspace.id)
        }
        // 配置变了, 池里的旧连接 (含已缓存的远程目录与 shell 探测结果) 立即作废
        sshPool.close(workspace.id)
        return workspace
    }

internal suspend fun WorkspaceRepository.verifyCredentials(settings: SshWorkspaceSettings) = withContext(Dispatchers.IO) {
        // 一次性凭据不查凭证库：明文在进程内存，是否已填写由表单校验拦；
        // 这里再去查凭证库会把「不存凭据」重新变成硬依赖。
        // 但混合模式（私钥走一次性明文、口令走凭证库引用）的口令引用仍要校验。
        if (settings.inlineCredential) {
            settings.passphraseRef?.let { requireCredential(it) }
            return@withContext
        }
        when (settings.authType) {
            SshAuthType.PASSWORD -> requireCredential(settings.passwordRef)
            SshAuthType.PRIVATE_KEY -> {
                requireCredential(settings.privateKeyRef)
                requireCredential(settings.passphraseRef)
            }
            // NONE 不需要任何凭证材料（编辑页不提供该选项，此分支只为穷举）。
            SshAuthType.NONE -> Unit
        }
    }

    /**
 * 表单里的凭据是「只用一次」还是「凭证库引用」。
 *
 * 填了非 `$$` 的内容 = 一次性明文；填了 `$$NAME` = 引用（显式切回凭证库）；
 * 留空时沿用上一次的模式——已是一次性的工作区只改目录/端口不应报「缺少凭据」。
 */
private fun SshWorkspaceDraft.inlineCredentialOnly(previous: SshWorkspaceSettings?): Boolean {
    if (inlineSecretOrNull() != null) return true
    val refSupplied = when (authType) {
        SshAuthType.PASSWORD -> passwordRef.trim().startsWith(VAULT_REF_PREFIX)
        SshAuthType.PRIVATE_KEY -> privateKeyRef.trim().startsWith(VAULT_REF_PREFIX)
        SshAuthType.NONE -> false
    }
    return !refSupplied && previous?.inlineCredential == true && previous.authType == authType
}

/** 表单转成持久化配置: 凭据栏留空表示沿用 [previous] 里已存的条目名 */
internal fun SshWorkspaceDraft.toSettings(previous: SshWorkspaceSettings?): SshWorkspaceSettings {
        val remoteDir = remoteDir.trim().trimEnd('/').ifEmpty { "/" }
        require(remoteDir.startsWith("/")) { "Remote directory must be an absolute path" }
        require(host.isNotBlank()) { "Host is required" }
        require(username.isNotBlank()) { "Username is required" }
        require(port in 1..65535) { "Invalid port: $port" }
        // 一次性凭据：表单直接填了非 `$$` 的内容 → 明文只进内存，DB 里只留标记；
        // 留空时看上一次的模式（详见 [inlineCredentialOnly]）。
        val inline = inlineCredentialOnly(previous)
        val passwordRef = when {
            inline -> null
            authType == SshAuthType.PASSWORD -> vaultRefInput(passwordRef) { previous?.passwordRef }
            else -> null
        }
        val privateKeyRef = when {
            inline -> null
            authType == SshAuthType.PRIVATE_KEY -> vaultRefInput(privateKeyRef) { previous?.privateKeyRef }
            else -> null
        }
        val passphraseRef = when {
            // inline 时口令仍可能是 `$$NAME` 引用（私钥明文 + 口令走库）：保留它，不当字面量落内存。
            // 前缀判定不做 trim，与 inlineSecretOrNull 同一口径（带前导空格的内容按字面量处理）。
            // 留空时不进这一支，走下面的 vaultRefInput 沿用上次的引用（空输入返回 keep()）。
            // 私钥留空、只改口令（新口令与内存私钥合成后进内存）：不清掉上一次的 `$$` 口令引用。
            // 连接时一次性模式下内存口令优先于引用（见 toConnectionConfig），新口令照样生效。
            inline && isInlinePassphraseOnlyEdit() -> previous?.passphraseRef
            inline && passphraseRef.isNotEmpty() && !passphraseRef.startsWith(VAULT_REF_PREFIX) -> null
            authType == SshAuthType.PRIVATE_KEY -> vaultRefInput(passphraseRef) { previous?.passphraseRef }
            else -> null
        }
        // 必填的凭证位空着（新建、或编辑时被清空）= 连不上又不至于建出一个没有凭据的工作区
        when (authType) {
            SshAuthType.PASSWORD -> require(inline || passwordRef != null) { "Password credential is required" }
            SshAuthType.PRIVATE_KEY -> require(inline || privateKeyRef != null) { "Private key credential is required" }
            // NONE 不需要任何凭证材料，此分支只为穷举。
            SshAuthType.NONE -> Unit
        }
        return SshWorkspaceSettings(
            host = host.trim(),
            port = port,
            username = username.trim(),
            authType = authType,
            remoteDir = remoteDir,
            platform = platform,
            hostKey = hostKey,
            passwordRef = passwordRef,
            privateKeyRef = privateKeyRef,
            passphraseRef = passphraseRef,
            inlineCredential = inline,
            jumpHost = jumpHost.trim().ifEmpty { null },
            jumpHostKey = jumpHostKey,
            // 备用地址：草稿里的文本行在这里解析、去重、截到上限。非法行显式
            // 拒绝（界面已标红并禁用保存，这里是兜底），不静默丢弃用户填的地址。
            fallbackAddresses = parseFallbackAddressTextsOrThrow(fallbackAddressTexts),
        )
    }

    /**
     * 校验并归一表单里的凭证条目。
     *
     * 带 `$$` 前缀的按条目名处理；不带前缀的**若与库内条目同名则按引用**
     * （见 [adoptBareCredentialNames]），否则视为一次性凭据的明文。明文一律拒绝落库。
     *
     * 名字本身**不做归一化**：引用要能指向归一化之前入库的历史名（含空格/小写），
     * 无条件改写成 `A-Z0-9_` 会让这类引用直接失效。名字是否存在由保存时的
     * [verifyCredentials] 与解析时的「精确 → 归一」二次查找兜住。
     */
internal fun vaultRefInput(input: String, keep: () -> String?): String? {
        val text = input.trim()
        if (text.isEmpty()) return keep()
        val name = text.removePrefix(VAULT_REF_PREFIX).trim()
        require(name.isNotEmpty()) { "Credential name is required" }
        require(name.length <= MAX_CREDENTIAL_NAME_LENGTH) {
            "Credential name is too long: ${name.length}"
        }
        require(name.none { it == '\n' || it == '\r' || it == '\u0000' }) {
            "Credential name contains control characters"
        }
        return "$VAULT_REF_PREFIX$name"
    }

    /** 凭证名长度上限：与归一化实现的截断长度保持一致。 */
    private const val MAX_CREDENTIAL_NAME_LENGTH = 64

    /**
     * 解析凭证条目引用的用途: 只允许 `$$条目名` 形式, 取回明文供建连使用。
     * 失败原因只带条目名, 不带内容。
     */
internal suspend fun WorkspaceRepository.requireCredential(ref: String?) {
        val text = ref?.trim().orEmpty()
        if (text.isEmpty()) return
        // 工作区保存/探针时的凭证可用性检查也要过会话授权门（df5ad9c71 起 SSH_AUTH
        // 必须授权）：无 Context 可用时拒绝（fail-closed），不走“无检查就放行”的旧语义。
        val resolver = CredentialResolver(vaultRepository, vaultSessionAuthCheck())
        val name = text.removePrefix(VAULT_REF_PREFIX)
        var resolution = resolver.resolve(name, CredentialPurpose.SSH_AUTH, caller = "ssh-workspace", audit = true)
        if (resolution is CredentialResolution.Missing) {
            // 条目名可能存的是归一前的形态 (空格/小写), 再按现名试一次
            val normalized = CredentialVaultRepository.normalizeName(name)
            if (normalized != name) {
                resolution = resolver.resolve(normalized, CredentialPurpose.SSH_AUTH, caller = "ssh-workspace")
            }
        }
        if (resolution !is CredentialResolution.Granted) {
            throw IOException("SSH credential is unavailable: ${resolution.message}")
        }
    }

/**
 * 一次性 SSH 凭据不在进程内存里（App 重启后失效）。
 *
 * 单独成类是为了让界面按**类型**判断“需要重新输入凭据”，而不是匹配错误文案；
 * 这与配置错误/网络不可达是不同性质的失败。
 */
class SshCredentialUnavailableException :
    IOException(
        "SSH credential unavailable: this workspace uses a one-time credential that expires after the app restarts. " +
            "Ask the user to open this workspace's terminal and enter it again.",
    )

internal suspend fun WorkspaceRepository.toConnectionConfig(
        settings: SshWorkspaceSettings,
        audit: Boolean,
        inlineSecret: SshInlineCredentials.Secret? = null,
    ): SshConnectionConfig {
        // 一次性凭据：不查凭证库，明文由调用方给（探测用表单值、连接用已存内存值）。
        // 两者都拿不到时直接报错，不留一个“空凭据去连”的路径。
        if (settings.inlineCredential && inlineSecret?.isEmpty != false) {
            throw SshCredentialUnavailableException()
        }
        // 建连时的凭证解析也要过会话授权门（同 requireCredential）。
        val resolver = CredentialResolver(vaultRepository, vaultSessionAuthCheck())
        suspend fun resolve(ref: String?): String? {
            val text = ref?.trim().orEmpty()
            if (text.isEmpty()) return null
            require(isVaultReference(text)) { "SSH credential must be a vault reference: $text" }
            val name = text.removePrefix(VAULT_REF_PREFIX)
            // 凭证绑定了 endpoint 时必须与工作区的目标主机一致（与已保存 SSH 主机同口径，只校验绑定）
            val resolution = resolver.resolve(
                name,
                CredentialPurpose.SSH_AUTH,
                caller = "ssh-workspace",
                audit = audit,
                destination = CredentialDestination.Ssh(settings.host, settings.port, settings.username),
            )
            return (resolution as? CredentialResolution.Granted)?.value
                ?: throw IOException("SSH credential is unavailable: ${resolution.message}")
        }
        return SshConnectionConfig(
            host = settings.host,
            port = settings.port,
            username = settings.username,
            authType = settings.authType,
            password = resolve(settings.passwordRef) ?: inlineSecret?.password,
            privateKey = (resolve(settings.privateKeyRef) ?: inlineSecret?.privateKey)?.ensureTrailingNewline(),
            // 一次性模式下内存里的口令优先：私钥留空只改口令时库里的旧 `$$` 引用仍保留着，
            // 引用优先会让新口令被静默忽略。内存口令为空时再按引用取（私钥明文 + 口令走库）。
            passphrase = if (settings.inlineCredential) {
                inlineSecret?.passphrase ?: resolve(settings.passphraseRef)
            } else {
                resolve(settings.passphraseRef) ?: inlineSecret?.passphrase
            },
            remoteDir = settings.remoteDir,
            hostKey = settings.hostKey,
            platform = resolveSshPlatform(settings.host, settings.port, settings.platform),
            jumpHost = resolveJumpHostConfig(settings),
            // 备用拨号地址：与主地址同一台机器、同一套凭据，主地址不通时按序尝试。
            fallbackAddresses = settings.fallbackAddresses,
        )
    }

    /**
     * 跳板机解析：工作区设置里的跳板主机名 → 已保存主机实体 + 凭证。
     * 单跳：跳板主机自身的 jumpHost 不再递归（与 SshHostsTool.resolveJump 同口径）。
     * 找不到主机或凭证不可用时抛 IOException，探测与保存都能直接看到原因。
     */
    internal suspend fun WorkspaceRepository.resolveJumpHostConfig(settings: SshWorkspaceSettings): SshJumpHostConfig? {
        val name = settings.jumpHost?.trim().orEmpty()
        if (name.isEmpty()) return null
        val repo = runCatching { getKoin().get<SshHostRepository>() }.getOrNull()
            ?: throw IOException("Jump host '$name' cannot be resolved: saved hosts are unavailable")
        // 跳板机凭证同样走会话授权门；Koin 拿不到 Context 时传 null → 引用解析 fail-closed。
        val jumpContext = runCatching { getKoin().get<Context>() }.getOrNull()
        // 复用工具侧唯一实现（SshHostsTool.resolveJump）：把「目标主机 + 跳板名」包成一次解析。
        // 原先这里另写一份，靠注释和工具侧对齐口径，容易漂移。
        val probe =
            SshHostEntity(
                name = "workspace",
                host = settings.host,
                port = settings.port,
                user = settings.username,
                jumpHost = name,
                createdAtMs = 0L,
            )
        val spec =
            when (val r = resolveJump(probe, repo, vaultRepository, jumpContext)) {
                is JumpResolution.Ready -> r.spec
                is JumpResolution.NotConfigured -> return null
                is JumpResolution.Unusable -> throw IOException(r.reason)
            }
        return SshJumpHostConfig(
            host = spec.host,
            port = spec.port,
            username = spec.user,
            // 按实际材料推导认证类型：无私钥、无口令时是 none 认证（token 用户名中继场景），
            // 不能落到 PASSWORD——否则 newJSch 会报“SSH password is required”。
            authType = authTypeForCredentials(spec.auth.privateKey, spec.auth.password),
            password = spec.auth.password,
            privateKey = spec.auth.privateKey?.ensureTrailingNewline(),
            passphrase = spec.auth.passphrase,
            hostKey = settings.jumpHostKey,
        )
    }

    /**
     * 工作区连接的远端平台决议：工作区显式 > 已保存主机显式 > 探针缓存（优先于 banner 缓存，
     * 真实执行更可靠）> 全局默认，全部落空时为 AUTO。
     *
     * SshHostRepository 与 Context 不在 [WorkspaceRepository] 的构造参数里，
     * 沿用工具侧经 Koin 取依赖的做法，取不到时按“无该项输入”回退到下一级，不抛异常；
     * 全局默认直接读 [settingsStore]。AUTO 不是一个明确的平台选择，同样视为无显式值。
     *
     * 已保存主机 / 探针缓存读数失败（Room / DataStore 出错、密文解不开）同样按
     * “无该项输入”处理，不向上传；真实原因记一条警告日志。
     */
    internal suspend fun WorkspaceRepository.resolveSshPlatform(
        host: String,
        port: Int,
        workspacePlatform: SshPlatform? = null,
        user: String? = null,
    ): String {
        // 已保存主机读数（Room + 密钥解密）也在"不抛异常"的承诺内：
        // 库错 / 密文解不开都按"无该项输入"落到下一级；连接时真正的凭证
        // 问题由 toConnectionConfig 的凭证解析按口径报出，不在这里提前炸掉。
        val savedHost = runCatching { getKoin().get<SshHostRepository>() }
            .getOrNull()?.let { repo ->
                // 按地址 + 端口精确匹配：同一地址可挂多台主机（不同端口），
                // 只按地址查可能取到另一台主机的平台，走错平台预设 / 命令。
                runCatching { repo.getByHostAndPort(host, port) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.w("WorkspaceRepo", "saved host lookup failed, ignoring", e)
                    }.getOrNull()
            }
        val savedHostExplicit = savedHost?.let { SshPlatform.fromPreference(it.platform) }
            ?.takeUnless { it == SshPlatform.AUTO }
        val explicit = workspacePlatform?.takeUnless { it == SshPlatform.AUTO } ?: savedHostExplicit
        // 探针缓存的键含用户名：调用方传了用调用方的，否则用已保存主机的登录用户。
        val probeUser = user ?: savedHost?.user
        // 探针缓存读数（DataStore）同理：读不到按"无缓存"处理，不抛异常。
        val cached = runCatching { getKoin().get<Context>() }
            .getOrNull()?.let { context ->
                runCatching { probePreferredWindows(context, host, port, probeUser) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.w("WorkspaceRepo", "probe cache read failed, ignoring", e)
                    }.getOrNull()
            }
        val globalDefault = settingsStore.settingsFlow.value.defaultSshPlatform
        return when (RemotePlatform.resolveWindows(explicit, cached, globalDefault)) {
            true -> "WINDOWS"
            false -> "LINUX"
            null -> "AUTO"
        }
    }


    // 远程主机上读 os-release: 路径按候选顺序试, 单个候选失败继续下一个
internal suspend fun WorkspaceRepository.readRemoteDistroInfo(workspace: WorkspaceEntity): WorkspaceDistroInfo? =
        WorkspaceRepository.OS_RELEASE_CANDIDATES.firstNotNullOfOrNull { path ->
            readEnvironmentFile(workspace, path, WorkspaceRepository.MAX_OS_RELEASE_BYTES)
                ?.let { WorkspaceManager.parseDistroInfo(it) }
        }

    /** 读环境内的文本文件（大小超限、不存在或不可读时返回 null），用于发行版与提示词相关文件 */
internal suspend fun WorkspaceRepository.readEnvironmentFile(
        workspace: WorkspaceEntity,
        path: String,
        maxBytes: Long,
    ): String? =
        readFromBackend(workspace) { backend ->
            runCatching {
                val size = backend.absoluteFileSize(path)
                require(size <= maxBytes) { "$path exceeds $maxBytes bytes" }
                ByteArrayOutputStream().use { output ->
                    backend.exportAbsoluteFile(path, output)
                    output.toString(Charsets.UTF_8.name())
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                // 候选路径不存在、或是软链（部分发行版把 /etc/os-release 软链到 /usr/lib）
                // 都属于“这个候选不适用”，由调用方按候选顺序兜底，不算错误。
                val expectedMiss = e is IllegalArgumentException &&
                    (
                        e.message?.startsWith("File does not exist:") == true ||
                            e.message?.startsWith("Refusing to read through symbolic link:") == true
                        )
                if (expectedMiss) {
                    AppLog.d("WorkspaceRepository", "readEnvironment skipped: ${e.message}")
                } else {
                    // 其余（连接异常、权限、超限等）必须留痕，否则连不上时无从排查
                    AppLog.w("WorkspaceRepository", "readEnvironment failed", e)
                }
            }.getOrNull()
        }

    /**
     * 执行环境信息：实际使用的 shell 与发行版名，供提示词描述工作区。
     * 读不到时各项为 null（本机工作区无 rootfs、远程主机连不上都会这样）。
     *
     * 远程工作区每读一次都要连主机，而提示词每一步请求都要构建，所以按工作区缓存：
     * 读到后一直沿用（连接配置变了才重读）；连不上时 [WorkspaceRepository.REMOTE_ENV_RETRY_MS] 内不再重试，
     * 免得每一步请求都等一次连接超时。
     */
internal suspend fun WorkspaceRepository.readEnvironmentInfoImpl(id: String): WorkspaceEnvironmentInfo? {
        val workspace = dao.getById(id) ?: return null
        if (!workspace.isSsh()) {
            val shellPath = readShellPath(id)
            return WorkspaceEnvironmentInfo(
                shellPath = shellPath,
                distroName = shellPath?.let { readDistroInfo(id)?.prettyName },
            )
        }
        val cached = remoteEnvironments[id]
        if (cached != null && cached.configKey == workspace.sshConfig) {
            cached.info?.let { return it }
            if (System.currentTimeMillis() - cached.failedAt < WorkspaceRepository.REMOTE_ENV_RETRY_MS) return null
        }
        val shellPath = readShellPath(id)
        // shell 读不到说明主机没连上, 不再为发行版等第二次超时
        val info = WorkspaceEnvironmentInfo(
            shellPath = shellPath,
            distroName = shellPath?.let { readDistroInfo(id)?.prettyName },
            hostSummary = shellPath?.let { readHostProbeSummary(id) },
        )
        remoteEnvironments[id] = RemoteEnvironment(
            configKey = workspace.sshConfig,
            info = info.takeIf { it.shellPath != null },
            failedAt = System.currentTimeMillis(),
        )
        return info
    }

/**
 * AUTO 模式后台补探针的执行作用域（仓库级后台任务同款做法：进程内常驻，
 * 与 WorkspaceRepository.statsScope 一致；补探针是一次性任务，跑完即结束）。
 */
private val hostProbeSupplementScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * AUTO 模式后台补探针的启动钩子（默认在 [hostProbeSupplementScope] 上跑；
 * 单测替换它可断言“启动即返回、不等探测完成”，而不必建真连接）。
 */
internal var launchHostProbeSupplement: (suspend () -> Unit) -> Unit =
    { block -> hostProbeSupplementScope.launch { block() } }

    /**
     * 主机探针摘要（供提示词）：缓存命中直接用；未命中时按设置项 `ssh_host_probe` 决定：
     * - AUTO：启动后台补一次（独立协程 + 自有会话 + 预算，不占调用方超时；
     *   见 [supplementHostProbeInBackground]），本次返回 null；
     * - MANUAL_ONLY / OFF：不跑探针，返回 null（只走显式入口：测试连接、工作区页按钮）。
     * 探针失败只写否定缓存（24h 内不再自动重探），不阻塞环境信息读取。
     */
    private suspend fun WorkspaceRepository.readHostProbeSummary(id: String): String? {
        val workspace = dao.getById(id) ?: return null
        val settings = workspace.sshSettings() ?: return null
        val context = runCatching { getKoin().get<Context>() }.getOrNull() ?: return null
        val store = SshHostProbeStore(context)
        // 探针缓存读数失败（DataStore 出错）按"无缓存"处理：环境信息读不到
        // 时返回 null，不把提示词构建的调用链炸掉。
        runCatching { store.get(settings.host, settings.port, settings.username) }
            .onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w("WorkspaceRepo", "probe cache read failed, ignoring", e)
            }.getOrNull()?.let { return it.summary() }
        if (settingsStore.settingsFlow.value.sshHostProbe != SshHostProbeMode.AUTO) return null
        val negativeCached = runCatching { store.isNegativeCached(settings.host, settings.port, settings.username) }
            .onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w("WorkspaceRepo", "probe negative-cache read failed, ignoring", e)
            }.getOrNull() == true
        if (negativeCached) return null
        supplementHostProbeInBackground(id, workspace)
        return null
    }

    /**
     * AUTO 模式的进工作区自动补一次：独立协程 + 自有会话（readFromBackend 每次建连），
     * 预算 min(15s, 剩余时间-1s)（无调用方 deadline 时 15s）；跑完写回探针缓存与平台缓存，
     * 成功后刷新环境信息缓存条目的 hostSummary（下次提示词构建即带上）。
     * 失败写否定缓存（24h 内不再自动重探），任何失败都不影响调用方。
     */
    private fun WorkspaceRepository.supplementHostProbeInBackground(id: String, workspace: WorkspaceEntity) {
        val settings = workspace.sshSettings() ?: return
        launchHostProbeSupplement {
            val context = runCatching { getKoin().get<Context>() }.getOrNull()
                ?: return@launchHostProbeSupplement
            val store = SshHostProbeStore(context)
            // 协程启动后重新查一次：测试连接等显式入口可能已在期间写好缓存。
            // 读数失败按"无缓存"继续往下走（探针写回本就带守卫）：后台协程里
            // 的未捕获异常会走到默认异常处理器，不能让一次库读崩掉进程。
            val cachedProbe = runCatching { store.get(settings.host, settings.port, settings.username) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    AppLog.w("WorkspaceRepo", "probe cache read failed, ignoring", e)
                }.getOrNull()
            if (cachedProbe != null) {
                return@launchHostProbeSupplement
            }
            val negativeCached = runCatching { store.isNegativeCached(settings.host, settings.port, settings.username) }
                .onFailure { e ->
                    if (e is CancellationException) throw e
                    AppLog.w("WorkspaceRepo", "probe negative-cache read failed, ignoring", e)
                }.getOrNull() == true
            if (negativeCached) {
                return@launchHostProbeSupplement
            }
            val platform = resolveSshPlatform(settings.host, settings.port, user = settings.username)
            val budget = probeBudgetMs(deadlineMs = null)
                ?: SshHostProbe.PROBE_TIMEOUT_MS
            val probe = try {
                readFromBackend(workspace) { backend ->
                    SshHostProbe.runProbe(
                        exec = { script, timeout -> backend.executeCommand(script, "", timeout, null, emptyMap()) },
                        platform = platform,
                        execWrapsWindows = platform == "WINDOWS",
                        timeoutMs = budget,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (ignored: Throwable) {
                null
            }
            if (probe == null) {
                runCatching { store.putFailure(settings.host, settings.port, settings.username) }
                    .onFailure { if (it is CancellationException) throw it }
                return@launchHostProbeSupplement
            }
            runCatching {
                store.put(settings.host, settings.port, probe, settings.username)
                RemotePlatformStore(context).put(settings.host, settings.port, probe.isWindows)
            }.onFailure { if (it is CancellationException) throw it }
            // 成功后刷新环境信息缓存条目的 hostSummary（下次提示词构建即带上）。
            val entry = remoteEnvironments[id]
            val info = entry?.info
            if (entry != null && info != null && info.hostSummary == null) {
                remoteEnvironments[id] = RemoteEnvironment(
                    entry.configKey,
                    info.copy(hostSummary = probe.summary()),
                    entry.failedAt,
                )
            }
        }
    }


/**
 * 读后端：`backendOf` 在 `runCatching` 之外，**会把 IOException（SSH 凭据不可用、
 * 配置缺失）抛给调用方** —— 这里不吞异常是因为读取失败的原因要能被上层区分。
 * 因此界面初始化/自动加载路径上调用必须自己捕获（参见 `readDistroInfo`）。
 */
internal suspend fun <T> WorkspaceRepository.readFromBackend(workspace: WorkspaceEntity, block: (WorkspaceBackend) -> T): T {
        // backendOf 是 suspend（可能需要解析 SSH 凭证），必须在协程体内取；
        // 后端方法本身都是阻塞调用，所以 block 不需要 suspend —— runInterruptible 的 lambda 是非 suspend 的。
        val backend = backendOf(workspace)
        return runCatching {
            runInterruptible(Dispatchers.IO) { block(backend) }
        }.getOrElse { e ->
            // 被中断的读取会抛出 JSch 包装过的 IO 异常, 已取消时统一按取消处理, 免得被当成连接失败
            currentCoroutineContext().ensureActive()
            throw e
        }
    }

internal suspend fun <T> WorkspaceRepository.withBackend(workspace: WorkspaceEntity, block: suspend (WorkspaceBackend) -> T): T =
        withContext(Dispatchers.IO) { block(backendOf(workspace)) }

internal suspend fun WorkspaceRepository.backendOf(workspace: WorkspaceEntity): WorkspaceBackend =
        if (workspace.isSandbox()) {
            sandboxBackendOf(workspace)
        } else if (workspace.isSsh()) {
            val settings = workspace.sshSettings() ?: error("SSH workspace config is missing: ${workspace.id}")
            SshWorkspaceBackend(
                sshPool,
                workspace.id,
                toConnectionConfig(
                    settings,
                    audit = true,
                    inlineSecret = SshInlineCredentials.get(workspace.id),
                ),
            )
        } else {
            manager.backend(workspace.root, workspace.shellCompatibilityMode, workspace.extraBindMounts())
        }

internal fun WorkspaceRepository.requireLocalRootfs(workspace: WorkspaceEntity, feature: String) {
        require(workspace.capabilities().rootfs) {
            "$feature is only available for local (Rootfs) workspaces: ${workspace.id}"
        }
    }

/**
 * 后台任务的落点：本地是本机进程表，远程是 SSH detached 进程（见 RemoteBackgroundTasks）；
 * 没有 backgroundShell 能力位的工作区调后台任务时直接拒掉，不静默降级。
 */
internal fun WorkspaceRepository.requireBackgroundShell(workspace: WorkspaceEntity, feature: String) {
        require(workspace.capabilities().backgroundShell) {
            "$feature is only available for workspaces with background shell support: ${workspace.id}"
        }
    }

    /** 远程工作区执行环境的缓存条目；info 为 null 表示最近一次没连上主机 */
internal class RemoteEnvironment(val configKey: String?, val info: WorkspaceEnvironmentInfo?, val failedAt: Long)


internal suspend fun WorkspaceRepository.cleanupAssistantReferences(workspaceId: String) {
        settingsStore.update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.workspaceId?.toString() == workspaceId) {
                        assistant.copy(workspaceId = null)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

internal suspend fun WorkspaceRepository.restoreShellState(workspace: WorkspaceEntity) {
        updateShellState(workspace.id, workspace.shellStatus)
    }

internal suspend fun WorkspaceRepository.updateShellState(
        workspace: WorkspaceEntity,
        shellStatus: String,
    ) = updateShellState(workspace.id, shellStatus)

internal suspend fun WorkspaceRepository.updateShellState(
        workspaceId: String,
        shellStatus: String,
    ) {
        dao.updateShellStatus(
            id = workspaceId,
            shellStatus = shellStatus,
            updatedAt = System.currentTimeMillis(),
        )
    }


/** 备用地址文本行解析：非法行显式拒绝，不静默丢弃用户填的地址。 */
internal fun parseFallbackAddressTextsOrThrow(
    texts: List<String>,
): List<me.rerere.workspace.ssh.SshFallbackAddress> = normalizeFallbackAddresses(
    texts.filter { it.isNotBlank() }.map { text ->
        parseFallbackAddressText(text)
            ?: throw IllegalArgumentException("Invalid fallback address: $text")
    },
)
