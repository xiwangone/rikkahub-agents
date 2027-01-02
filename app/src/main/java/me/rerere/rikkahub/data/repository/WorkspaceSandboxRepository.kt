package me.rerere.rikkahub.data.repository

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.SshInlineCredentials
import me.rerere.rikkahub.data.vault.CredentialDestination
import me.rerere.rikkahub.data.vault.CredentialPurpose
import me.rerere.rikkahub.data.vault.CredentialResolution
import me.rerere.rikkahub.data.vault.CredentialResolver
import me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX
import me.rerere.rikkahub.data.vault.isVaultEntryTrashed
import me.rerere.rikkahub.data.vault.message
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.sandbox.CloudSandboxProvider
import me.rerere.workspace.sandbox.E2bSandboxProvider
import me.rerere.workspace.sandbox.SandboxConfig
import me.rerere.workspace.sandbox.SandboxIdleTracker
import me.rerere.workspace.sandbox.SandboxLostException
import me.rerere.workspace.sandbox.SandboxProviderType
import me.rerere.workspace.sandbox.SandboxSession
import me.rerere.workspace.sandbox.SandboxSessionState
import me.rerere.workspace.sandbox.SANDBOX_MAX_DECLARED_PORTS
import me.rerere.workspace.sandbox.SandboxPortMapping
import me.rerere.workspace.sandbox.SandboxPublicTrafficChange
import me.rerere.workspace.sandbox.SelfHostedSandboxProvider
import me.rerere.workspace.sandbox.decideSandboxPublicTrafficChange
import me.rerere.workspace.sandbox.sandboxPublicHost
import me.rerere.workspace.sandbox.sandboxPublicUrl
import me.rerere.workspace.ssh.SshWorkspaceBackend
import kotlin.uuid.Uuid

/** 删除工作区时沙箱会话终止失败。force=false 时抛出明示，调用方可选择仍然删除。 */
class SandboxTerminationException(
    val workspaceId: String,
    cause: Throwable,
) : IllegalStateException(
    "Failed to terminate sandbox session for workspace $workspaceId: ${cause.message}",
    cause,
)

/**
 * 创建自托管沙箱工作区：复用一个已有 SSH 工作区的连接配置作为宿主，
 * 会话跑在该机器的隔离目录/容器里，数据不出自有机器、无按时长计费。
 * 会话本身首次使用时创建并回填 sandbox_id（见 [sandboxBackendOf]），
 * 创建工作区这一步不连宿主，宿主暂时不可达不挡建档。
 */
internal suspend fun WorkspaceRepository.createSandboxSelfHostedImpl(
    name: String,
    sourceWorkspaceId: String,
    config: SandboxConfig = SandboxConfig(providerType = SandboxProviderType.SELF_HOSTED),
): WorkspaceEntity {
    require(config.providerType == SandboxProviderType.SELF_HOSTED) {
        "Self-hosted sandbox creation does not serve ${config.providerType}"
    }
    val source = dao.getById(sourceWorkspaceId)
        ?: error("Source SSH workspace not found: $sourceWorkspaceId")
    require(source.isSsh()) { "Self-hosted sandbox host must be an SSH workspace: $sourceWorkspaceId" }
    val sshConfig = source.sshConfig
        ?: error("SSH workspace config is missing: $sourceWorkspaceId")
    return insertSandboxWorkspace(
        name = name,
        sshConfig = sshConfig,
        config = config,
    )
}

/**
 * 创建外部云沙箱工作区（E2B / 千问 / 自定义兼容端点）。
 *
 * 只建档不建会话：会话首次使用时创建（见 [sandboxBackendOf]），
 * 建档时不解析 API key 明文，只核对 apiKeyRef 指向的凭证条目存在，
 * 避免填错引用名要到首次执行才暴露。计费按运行时长、文件与命令
 * 进入第三方云，UI 创建时已明示；凭证注入默认禁（见 SandboxConfig）。
 */
internal suspend fun WorkspaceRepository.createSandboxCloudImpl(
    name: String,
    config: SandboxConfig,
): WorkspaceEntity {
    require(config.providerType != SandboxProviderType.SELF_HOSTED) {
        "Cloud sandbox creation does not serve SELF_HOSTED"
    }
    val refName = requireNotNull(config.apiKeyRef).removePrefix(VAULT_REF_PREFIX)
    val entry = vaultRepository.getByName(refName)
        ?: throw IOException(
            "Sandbox API key credential does not exist: $refName " +
                "(create it in the credential vault first, then pick it here)",
        )
    require(!isVaultEntryTrashed(entry.metaJson)) {
        "Sandbox API key credential is in the recycle bin: $refName"
    }
    return insertSandboxWorkspace(name = name, sshConfig = null, config = config)
}

private suspend fun WorkspaceRepository.insertSandboxWorkspace(
    name: String,
    sshConfig: String?,
    config: SandboxConfig,
): WorkspaceEntity {
    val finalName = name.trim().ifBlank { "Sandbox" }
    require(!isNameTaken(finalName, excludeId = null)) {
        "Workspace name already exists: $finalName"
    }
    val now = System.currentTimeMillis()
    val id = Uuid.random().toString()
    val workspace = WorkspaceEntity(
        id = id,
        name = finalName,
        root = id,
        shellStatus = WorkspaceShellStatus.READY.name,
        createdAt = now,
        updatedAt = now,
        type = WorkspaceType.SANDBOX.name,
        sshConfig = sshConfig,
        sandboxConfig = config.encode(),
        sandboxId = null,
    )
    dao.upsert(workspace)
    return workspace
}

/**
 * 更新已有沙箱工作区的配置。providerType 不可改（换档等于换服务，新建再删旧）；
 * apiKeyRef 指向的条目先核对存在，与创建时同一口径。已有会话不自动重置：
 * 端点/模板/引用变更对新会话生效，旧会话由用户显式重置，避免静默丢文件。
 */
internal suspend fun WorkspaceRepository.updateSandboxConfigImpl(
    id: String,
    config: SandboxConfig,
): WorkspaceEntity {
    val existing = dao.getById(id) ?: error("Workspace not found: $id")
    require(existing.isSandbox()) { "Not a sandbox workspace: $id" }
    val current = existing.sandboxSettings()
    require(config.providerType == current.providerType) {
        "Sandbox provider type cannot be changed: ${current.providerType} -> ${config.providerType}"
    }
    if (config.providerType != SandboxProviderType.SELF_HOSTED) {
        val refName = requireNotNull(config.apiKeyRef).removePrefix(VAULT_REF_PREFIX)
        val entry = vaultRepository.getByName(refName)
            ?: throw IOException(
                "Sandbox API key credential does not exist: $refName " +
                    "(create it in the credential vault first, then pick it here)",
            )
        require(!isVaultEntryTrashed(entry.metaJson)) {
            "Sandbox API key credential is in the recycle bin: $refName"
        }
    }
    val updated = existing.copy(
        sandboxConfig = config.encode(),
        updatedAt = System.currentTimeMillis(),
    )
    dao.upsert(updated)
    return updated
}

/** 凭证库条目名清单（只回名字不回值），供创建沙箱时选择 apiKeyRef。 */
internal suspend fun WorkspaceRepository.sandboxCredentialNamesImpl(): List<String> =
    vaultRepository.getAll()
        .filter { !isVaultEntryTrashed(it.metaJson) }
        .map { it.name }
        .sorted()

/**
 * 沙箱工作区的后端。配置解析失败、宿主配置缺失、凭证不可用，
 * 一律抛错明示，不回退本地/SSH 后端——回退会让命令悄悄跑到别处。
 * 会话不存在时首次创建并回填；会话已丢失抛 [SandboxLostException]，
 * 不自动重建（恢复走 [resetSandboxSessionImpl] 显式重置）。
 * 每次取后端都刷新闲置计时（活动即续命，闲置到期自动暂停）。
 */
internal suspend fun WorkspaceRepository.sandboxBackendOf(workspace: WorkspaceEntity): WorkspaceBackend {
    val provider = sandboxProviderOf(workspace)
    val sessionId = ensureSandboxSession(workspace, provider)
    SandboxIdleScheduler.touch(this, workspace, sessionId)
    return runInterruptible(Dispatchers.IO) {
        when (provider) {
            is SelfHostedSandboxProvider -> provider.backendFor(sessionId)
            is E2bSandboxProvider -> provider.backendFor(sessionId)
            else -> error("Unsupported sandbox provider: ${provider.type}")
        }
    }
}

/**
 * 打开云沙箱交互终端。还没有会话时经 [ensureSandboxSession] 自动创建
 * 并回填 sandbox_id；终端活动刷新本地闲置计时（闲置后照常暂停），
 * 服务侧续期由 provider 在活动回调里做。重连前核对工作区当前会话
 * 仍是打开终端时的会话：已重置/删除则抛 [SandboxLostException]
 * 结束终端，旧终端不会连到新会话。自托管档隔离包装未覆盖交互
 * shell，明确拒绝，不回退宿主 shell。
 */
internal suspend fun WorkspaceRepository.openSandboxShellImpl(
    workspace: WorkspaceEntity,
    columns: Int,
    rows: Int,
): me.rerere.workspace.sandbox.SandboxShell {
    require(workspace.isSandbox()) { "Not a sandbox workspace: ${workspace.id}" }
    val provider = sandboxProviderOf(workspace)
    val cloudProvider = provider as? E2bSandboxProvider
        ?: error(
            "Interactive terminal is only available for cloud sandboxes: ${workspace.id}",
        )
    val sessionId = ensureSandboxSession(workspace, provider)
    SandboxIdleScheduler.touch(this, workspace, sessionId)
    return runInterruptible(Dispatchers.IO) {
        cloudProvider.openShell(
            sessionId = sessionId,
            columns = columns,
            rows = rows,
            reconnectGuard = {
                // 在终端重连线程上阻塞读一次当前会话 id。
                val current = runBlocking(Dispatchers.IO) { dao.getById(workspace.id) }
                if (current?.sandboxId != sessionId) throw SandboxLostException(sessionId)
            },
            onActivity = { SandboxIdleScheduler.touch(this, workspace, sessionId) },
        )
    }
}

internal suspend fun WorkspaceRepository.sandboxProviderOf(
    workspace: WorkspaceEntity,
): CloudSandboxProvider {
    val config = workspace.sandboxSettings()
    return when (config.providerType) {
        SandboxProviderType.SELF_HOSTED -> {
            val settings = workspace.sshSettings()
                ?: error("Sandbox host (SSH) config is missing: ${workspace.id}")
            val hostConfig = toConnectionConfig(
                settings,
                audit = true,
                inlineSecret = SshInlineCredentials.get(workspace.id),
            )
            SelfHostedSandboxProvider(
                config = config,
                hostBackend = SshWorkspaceBackend(sshPool, workspace.id, hostConfig),
                sessionBackendFactory = { sessionWorkspaceDir ->
                    SshWorkspaceBackend(
                        sshPool,
                        workspace.id,
                        hostConfig.copy(remoteDir = sessionWorkspaceDir),
                    )
                },
            )
        }

        SandboxProviderType.E2B,
        SandboxProviderType.QWEN,
        SandboxProviderType.CUSTOM,
        -> E2bSandboxProvider(config = config, apiKey = resolveSandboxApiKey(config))
    }
}

/**
 * 使用时才经凭证库解析 API key：走会话授权门 + 审计 + 目的地绑定
 * （endpoint），明文只进 provider 内存，不落盘不进日志。
 */
private suspend fun WorkspaceRepository.resolveSandboxApiKey(config: SandboxConfig): String {
    val ref = requireNotNull(config.apiKeyRef) {
        "${config.providerType} sandbox requires an apiKeyRef"
    }
    val name = ref.removePrefix(VAULT_REF_PREFIX)
    val endpoint = config.endpoint ?: when (config.providerType) {
        SandboxProviderType.E2B -> SandboxConfig.E2B_DEFAULT_ENDPOINT
        SandboxProviderType.QWEN -> SandboxConfig.QWEN_DEFAULT_ENDPOINT
        else -> error("CUSTOM sandbox requires an endpoint")
    }
    val resolver = CredentialResolver(vaultRepository, vaultSessionAuthCheck())
    val resolution = resolver.resolve(
        name,
        CredentialPurpose.HTTP_HEADER,
        caller = "cloud-sandbox",
        audit = true,
        destination = CredentialDestination.Http(endpoint),
    )
    return (resolution as? CredentialResolution.Granted)?.value
        ?: throw IOException("Sandbox API key is unavailable: ${resolution.message}")
}

/**
 * 按工作区条纹锁（同 RemoteBackgroundTasks 口径）：并发首次使用
 * 只建一个会话，避免双份计费沙箱其中一份成孤儿。
 */
private object SandboxSessionLocks {
    private val stripes = Array(64) { Mutex() }
    fun lockFor(workspaceId: String): Mutex =
        stripes[(workspaceId.hashCode() and Int.MAX_VALUE) % stripes.size]
}

internal suspend fun <T> createAndPersistSandboxSession(
    create: suspend () -> T,
    persist: suspend (T) -> Unit,
    cleanup: suspend (T) -> Unit,
): T = withContext(NonCancellable) {
    val created = create()
    try {
        persist(created)
    } catch (failure: IOException) {
        cleanupCreatedSession(created, cleanup, failure)
        throw failure
    } catch (failure: SecurityException) {
        cleanupCreatedSession(created, cleanup, failure)
        throw failure
    } catch (failure: IllegalArgumentException) {
        cleanupCreatedSession(created, cleanup, failure)
        throw failure
    } catch (failure: IllegalStateException) {
        // Includes CancellationException: the created session is cleaned up
        // first, then the original failure (cancellation included) propagates.
        cleanupCreatedSession(created, cleanup, failure)
        throw failure
    } catch (failure: android.database.SQLException) {
        cleanupCreatedSession(created, cleanup, failure)
        throw failure
    }
    created
}

/** Terminate a just-created session whose persistence failed; cleanup errors are suppressed. */
private suspend fun <T> cleanupCreatedSession(
    created: T,
    cleanup: suspend (T) -> Unit,
    failure: Throwable,
) {
    runCatching { cleanup(created) }
        .onFailure { cleanupFailure ->
            if (failure !== cleanupFailure) failure.addSuppressed(cleanupFailure)
        }
}

private suspend fun WorkspaceRepository.ensureSandboxSession(
    workspace: WorkspaceEntity,
    provider: CloudSandboxProvider,
): String = SandboxSessionLocks.lockFor(workspace.id).withLock {
    // 锁内重读：调用方实体可能是并发创建前的旧快照。
    val current = dao.getById(workspace.id) ?: workspace
    val existingId = current.sandboxId
    if (existingId != null) {
        val state = runInterruptible(Dispatchers.IO) { provider.sessionState(existingId) }
        if (state == SandboxSessionState.LOST || state == SandboxSessionState.TERMINATED) {
            throw SandboxLostException(existingId)
        }
        return@withLock existingId
    }
    currentCoroutineContext().ensureActive()
    val config = current.sandboxSettings()
    val session = createAndPersistSandboxSession(
        create = { runInterruptible(Dispatchers.IO) { provider.createSession(current.id, config) } },
        persist = { created ->
            val updated = current.copy(
                sandboxId = created.id,
                updatedAt = System.currentTimeMillis(),
            )
            dao.upsert(updated)
            SandboxIdleScheduler.touch(this, updated, created.id)
            if (created.degradedReason != null) {
                AppLog.w(
                    "WorkspaceRepository",
                    "sandbox session ${created.id} degraded: ${created.degradedReason}",
                )
            }
        },
        cleanup = { created ->
            runInterruptible(Dispatchers.IO) { provider.terminateSession(created.id) }
        },
    )
    session.id
}
/** 沙箱会话当前状态。无会话（尚未首次使用）返回 null，不为查状态而建会话。 */
internal suspend fun WorkspaceRepository.sandboxStateImpl(id: String): SandboxSessionState? {
    val workspace = dao.getById(id) ?: return null
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val sessionId = workspace.sandboxId ?: return null
    val provider = sandboxProviderOf(workspace)
    return runInterruptible(Dispatchers.IO) { provider.sessionState(sessionId) }
}

/** 暂停沙箱会话保文件。无会话时返回 null（尚未创建，无可暂停）。 */
internal suspend fun WorkspaceRepository.pauseSandboxImpl(id: String): SandboxSession? {
    val workspace = dao.getById(id) ?: return null
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val sessionId = workspace.sandboxId ?: return null
    val provider = sandboxProviderOf(workspace)
    val paused = runInterruptible(Dispatchers.IO) { provider.pauseSession(sessionId) }
    SandboxIdleScheduler.forget(sessionId)
    return paused
}

/** 恢复已暂停的沙箱会话。无会话时返回 null。 */
internal suspend fun WorkspaceRepository.resumeSandboxImpl(id: String): SandboxSession? {
    val workspace = dao.getById(id) ?: return null
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val sessionId = workspace.sandboxId ?: return null
    val provider = sandboxProviderOf(workspace)
    val resumed = runInterruptible(Dispatchers.IO) { provider.resumeSession(sessionId) }
    SandboxIdleScheduler.touch(this, workspace, sessionId)
    return resumed
}

/**
 * 显式重置沙箱会话：终止旧会话（失败只记日志，旧会话可能已丢失）后新建。
 * 这是会话丢失后的唯一恢复入口，由用户显式触发，不自动重跑旧命令；
 * 旧会话文件随终止删除，UI 触发前已明示。
 */
internal suspend fun WorkspaceRepository.resetSandboxSessionImpl(id: String): SandboxSession {
    val workspace = dao.getById(id) ?: error("Workspace not found: $id")
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val provider = sandboxProviderOf(workspace)
    workspace.sandboxId?.let { oldId ->
        SandboxIdleScheduler.forget(oldId)
        runCatching {
            runInterruptible(Dispatchers.IO) { provider.terminateSession(oldId) }
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.w("WorkspaceRepository", "resetSandbox: terminate old session failed: ${it.message}")
        }
    }
    currentCoroutineContext().ensureActive()
    return createAndPersistSandboxSession(
        create = {
            runInterruptible(Dispatchers.IO) {
                provider.createSession(workspace.id, workspace.sandboxSettings())
            }
        },
        persist = { session ->
            val updated = workspace.copy(
                sandboxId = session.id,
                updatedAt = System.currentTimeMillis(),
            )
            dao.upsert(updated)
            SandboxIdleScheduler.touch(this, updated, session.id)
        },
        cleanup = { session ->
            runInterruptible(Dispatchers.IO) { provider.terminateSession(session.id) }
        },
    )
}

/**
 * 开关凭证注入许可（默认禁）。开启只是先决条件：实际注入仍走既有
 * env 注入审批（会话授权 + 目的地绑定），不在此放行任何一次注入。
 */
internal suspend fun WorkspaceRepository.setSandboxCredentialInjectionImpl(
    id: String,
    allowed: Boolean,
) {
    val workspace = dao.getById(id) ?: error("Workspace not found: $id")
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val config = workspace.sandboxSettings()
    dao.upsert(
        workspace.copy(
            sandboxConfig = config.copy(credentialInjectionAllowed = allowed).encode(),
            updatedAt = System.currentTimeMillis(),
        )
    )
}

/**
 * 改公网端口开关，语义按档位分：
 * - 自托管档热开关：关闭即断已有映射，开启即按已声明端口重新登记；
 * - 云档会话未创建：改配置，创建时生效；
 * - 云档会话已创建：开关只在创建时生效，返回
 *   [SandboxPublicTrafficChange.REQUIRES_RESET] 且不改任何东西，
 *   调用方二次确认（重置删文件）后以 [resetConfirmed]=true 再调。
 */
internal suspend fun WorkspaceRepository.setSandboxPublicTrafficImpl(
    id: String,
    allowed: Boolean,
    resetConfirmed: Boolean = false,
): SandboxPublicTrafficChange {
    val workspace = dao.getById(id) ?: error("Workspace not found: $id")
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val config = workspace.sandboxSettings()
    val change = decideSandboxPublicTrafficChange(
        config = config,
        hasSession = workspace.sandboxId != null,
        requested = allowed,
    )
    when (change) {
        SandboxPublicTrafficChange.NO_CHANGE -> return change
        SandboxPublicTrafficChange.REQUIRES_RESET -> {
            if (!resetConfirmed) return change
            dao.upsert(
                workspace.copy(
                    sandboxConfig = config.copy(allowPublicTraffic = allowed).encode(),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
            // 重置删旧会话文件并以新开关建新会话（UI 已明示并确认）。
            resetSandboxSessionImpl(id)
            return change
        }

        SandboxPublicTrafficChange.APPLY_HOT -> Unit
    }
    val updated = workspace.copy(
        sandboxConfig = config.copy(allowPublicTraffic = allowed).encode(),
        updatedAt = System.currentTimeMillis(),
    )
    dao.upsert(updated)
    val sessionId = workspace.sandboxId
    if (config.providerType == SandboxProviderType.SELF_HOSTED && sessionId != null) {
        val provider = sandboxProviderOf(updated)
        if (!allowed) {
            // 关闭即断：撤销全部映射登记，链接随即失效。
            runInterruptible(Dispatchers.IO) { provider.closePortMappings(sessionId) }
        } else {
            // 开启即按已声明端口登记；单条失败明示汇总，不静默跳过。
            val failures = mutableListOf<String>()
            config.declaredPorts.forEach { port ->
                runCatching {
                    runInterruptible(Dispatchers.IO) {
                        provider.declarePortMapping(sessionId, port)
                    }
                }.onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    failures += "$port: ${failure.message}"
                }
            }
            if (failures.isNotEmpty()) {
                throw IOException(
                    "Public traffic is on but some port mappings failed: " +
                        failures.joinToString("; "),
                )
            }
        }
    }
    return change
}

/** 设置自托管档自有反代/隧道域名后缀（热生效；云档拒绝）。 */
internal suspend fun WorkspaceRepository.setSandboxPublicHostBaseImpl(
    id: String,
    publicHostBase: String?,
) {
    val workspace = dao.getById(id) ?: error("Workspace not found: $id")
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val config = workspace.sandboxSettings()
    require(config.providerType == SandboxProviderType.SELF_HOSTED) {
        "Public host base only applies to self-hosted sandboxes"
    }
    val normalized = publicHostBase?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { me.rerere.workspace.sandbox.requireSandboxPublicHostBase(it) }
    dao.upsert(
        workspace.copy(
            sandboxConfig = config.copy(publicHostBase = normalized).encode(),
            updatedAt = System.currentTimeMillis(),
        ),
    )
}

/**
 * 声明一个端口映射并持久化。会话已存在时立即向 provider 登记
 * （自托管经自有机器反代登记、云档拼链接）；登记失败抛错明示，
 * 声明本身保留在列表里可重试/移除，不静默丢弃。
 */
internal suspend fun WorkspaceRepository.declareSandboxPortImpl(
    id: String,
    containerPort: Int,
): SandboxPortMapping {
    require(containerPort in 1..65535) { "Invalid container port: $containerPort" }
    val workspace = dao.getById(id) ?: error("Workspace not found: $id")
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val config = workspace.sandboxSettings()
    if (containerPort !in config.declaredPorts) {
        require(config.declaredPorts.size < SANDBOX_MAX_DECLARED_PORTS) {
            "Too many declared sandbox ports (max $SANDBOX_MAX_DECLARED_PORTS)"
        }
        dao.upsert(
            workspace.copy(
                sandboxConfig = config.copy(
                    declaredPorts = (config.declaredPorts + containerPort).sorted(),
                ).encode(),
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }
    val sessionId = workspace.sandboxId
        ?: return SandboxPortMapping(containerPort = containerPort)
    val provider = sandboxProviderOf(dao.getById(id) ?: workspace)
    return runInterruptible(Dispatchers.IO) {
        provider.declarePortMapping(sessionId, containerPort)
    }
}

/**
 * 移除端口声明。自托管档同时撤销映射登记（关闭即断）；
 * 云档移除声明不关闭服务侧端口（公网开关在创建时定），
 * 彻底关闭须关开关并重置，UI 文案明示。
 */
internal suspend fun WorkspaceRepository.removeSandboxPortImpl(id: String, containerPort: Int) {
    val workspace = dao.getById(id) ?: error("Workspace not found: $id")
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val config = workspace.sandboxSettings()
    dao.upsert(
        workspace.copy(
            sandboxConfig = config.copy(
                declaredPorts = config.declaredPorts - containerPort,
            ).encode(),
            updatedAt = System.currentTimeMillis(),
        ),
    )
    val sessionId = workspace.sandboxId
    if (config.providerType == SandboxProviderType.SELF_HOSTED && sessionId != null) {
        val provider = sandboxProviderOf(workspace)
        if (provider is SelfHostedSandboxProvider) {
            runInterruptible(Dispatchers.IO) {
                provider.closePortMapping(sessionId, containerPort)
            }
        }
    }
}

/**
 * 已声明端口的映射列表（详情页展示与链接复制来源）。
 * 不为查列表解析云档 API key：链接按配置与会话 id 拼，
 * 千问/自定义档域名未知时链接为空并由 UI 明示，不编造。
 * 自托管档以映射登记表状态为准，非 ACTIVE 不给链接。
 */
internal suspend fun WorkspaceRepository.sandboxPortMappingsImpl(
    id: String,
): List<SandboxPortMapping> {
    val workspace = dao.getById(id) ?: return emptyList()
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val config = workspace.sandboxSettings()
    val sessionId = workspace.sandboxId
    val host = sessionId?.let { sandboxPublicHost(config, it) }
    return config.declaredPorts.sorted().map { port ->
        if (config.providerType == SandboxProviderType.SELF_HOSTED && sessionId != null) {
            val tunnel = me.rerere.workspace.sandbox.SandboxTunnels.registry
                .mapping(sessionId, port)
            SandboxPortMapping(
                containerPort = port,
                publicUrl = tunnel?.publicUrl,
                tunnelState = tunnel?.state,
                reason = tunnel?.reason,
            )
        } else {
            SandboxPortMapping(
                containerPort = port,
                publicUrl = host?.let { sandboxPublicUrl(port, it) },
            )
        }
    }
}

/** 距闲置自动暂停的剩余毫秒；未登记/不自动暂停时为 null（UI 明示未知）。 */
internal suspend fun WorkspaceRepository.sandboxIdleRemainingImpl(id: String): Long? {
    val workspace = dao.getById(id) ?: return null
    require(workspace.isSandbox()) { "Not a sandbox workspace: $id" }
    val sessionId = workspace.sandboxId ?: return null
    return SandboxIdleScheduler.remainingMillis(sessionId)
}

/**
 * 删除工作区时终止沙箱会话。终止失败且 [force] 为 false 时抛
 * [SandboxTerminationException] 明示、保留工作区记录；force=true 时
 * 记日志后继续删除（服务侧可能残留会话继续计费，由用户在平台侧清理）。
 */
internal suspend fun WorkspaceRepository.terminateSandboxForDelete(
    workspace: WorkspaceEntity,
    force: Boolean,
) {
    val sessionId = workspace.sandboxId ?: return
    val failure = runCatching {
        val provider = sandboxProviderOf(workspace)
        runInterruptible(Dispatchers.IO) { provider.terminateSession(sessionId) }
    }.exceptionOrNull()
    if (failure != null) {
        if (failure is CancellationException) throw failure
        // 终止失败且不强删：工作区保留，闲置暂停登记也保留，
        // 不让会话失去自动暂停一直计费。
        if (!force) throw SandboxTerminationException(workspace.id, failure)
        AppLog.w(
            "WorkspaceRepository",
            "delete: sandbox terminate failed, deleting anyway (force): ${failure.message}",
        )
    }
    SandboxIdleScheduler.forget(sessionId)
}

/**
 * 闲置自动暂停调度：活动时 [touch] 登记，到期由后台循环暂停会话
 * （保文件、停计费表），下次使用自动唤醒。暂停失败记日志并在一分钟后
 * 重试，不静默放弃——放弃等于会话一直运行计费。
 *
 * 进程被杀期间不调度；E2B 档另有服务侧 lifecycle 暂停兜底，
 * 其余档位靠下次打开 App 后首次活动重新登记（会话可能已多跑一段时间，
 * UI 文案已明示闲置暂停依赖 App 存活）。
 */
internal object SandboxIdleScheduler {
    private val tracker = SandboxIdleTracker()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pauseActions = mutableMapOf<String, suspend () -> Unit>()
    private val generations = mutableMapOf<String, Long>()
    private val retryCounts = mutableMapOf<String, Int>()
    private var nextGeneration = 0L
    private var loopStarted = false

    @Synchronized
    fun touch(repository: WorkspaceRepository, workspace: WorkspaceEntity, sessionId: String) {
        val idleSeconds = runCatching { workspace.sandboxSettings().idleTimeoutSeconds }
            .getOrDefault(0)
        if (idleSeconds <= 0) {
            forget(sessionId)
            return
        }
        val gen = ++nextGeneration
        generations[sessionId] = gen
        retryCounts.remove(sessionId)
        tracker.touch(sessionId, idleSeconds, System.currentTimeMillis())
        pauseActions[sessionId] = {
            val isCurrentBeforeRead = synchronized(this) { generations[sessionId] == gen }
            val current = if (isCurrentBeforeRead) repository.dao.getById(workspace.id) else null
            val isCurrentBeforePause = synchronized(this) { generations[sessionId] == gen }
            if (isCurrentBeforePause && current?.sandboxId == sessionId) {
                repository.pauseSandboxImpl(workspace.id)
            }
        }
        if (!loopStarted) {
            loopStarted = true
            scope.launch { runLoop() }
        }
    }

    @Synchronized
    fun forget(sessionId: String) {
        tracker.forget(sessionId)
        pauseActions.remove(sessionId)
        generations.remove(sessionId)
        retryCounts.remove(sessionId)
    }

    /** 详情页闲置倒计时；本进程未登记活动时为 null。 */
    fun remainingMillis(sessionId: String): Long? =
        tracker.remainingMillis(sessionId, System.currentTimeMillis())

    private suspend fun runLoop() {
        while (true) {
            val waitMillis = tracker.nextDueInMillis(System.currentTimeMillis())
                ?.coerceIn(MIN_POLL_MILLIS, MAX_POLL_MILLIS)
                ?: MAX_POLL_MILLIS
            delay(waitMillis)
            val due = synchronized(this) {
                tracker.pollDue(System.currentTimeMillis()).mapNotNull { sessionId ->
                    val action = pauseActions.remove(sessionId)
                    val gen = generations[sessionId]
                    if (action == null || gen == null) {
                        generations.remove(sessionId)
                        retryCounts.remove(sessionId)
                        null
                    } else {
                        Triple(sessionId, gen, action)
                    }
                }
            }
            due.forEach { (sessionId, gen, action) ->
                val stillCurrent = synchronized(this) { generations[sessionId] == gen }
                if (!stillCurrent) return@forEach
                runCatching { action() }
                    .onFailure { failure ->
                        if (failure is CancellationException) throw failure
                        scheduleRetryIfStillActive(sessionId, gen, action, failure)
                    }
                    .onSuccess {
                        synchronized(this) {
                            if (generations[sessionId] == gen) {
                                generations.remove(sessionId)
                                retryCounts.remove(sessionId)
                            }
                        }
                        AppLog.i("WorkspaceRepository", "idle sandbox paused: $sessionId")
                    }
            }
        }
    }

    @Synchronized
    private fun scheduleRetryIfStillActive(
        sessionId: String,
        gen: Long,
        action: suspend () -> Unit,
        failure: Throwable,
    ) {
        // 若暂停期间会话已被 forget 或重新 touch，不覆盖新状态、不复活已忘条目。
        if (generations[sessionId] != gen) return
        val attempt = (retryCounts[sessionId] ?: 0) + 1
        if (attempt > MAX_RETRY_ATTEMPTS) {
            generations.remove(sessionId)
            retryCounts.remove(sessionId)
            AppLog.w(
                "WorkspaceRepository",
                "idle pause failed $MAX_RETRY_ATTEMPTS times for sandbox $sessionId, giving up: ${failure.message}",
            )
            return
        }
        retryCounts[sessionId] = attempt
        val backoffSeconds = RETRY_SECONDS * attempt
        AppLog.w(
            "WorkspaceRepository",
            "idle pause failed for sandbox $sessionId (attempt $attempt/$MAX_RETRY_ATTEMPTS), retry in ${backoffSeconds}s: ${failure.message}",
        )
        tracker.touch(sessionId, backoffSeconds, System.currentTimeMillis())
        pauseActions[sessionId] = action
    }

    private const val MIN_POLL_MILLIS = 1_000L
    private const val MAX_POLL_MILLIS = 30_000L
    private const val RETRY_SECONDS = 60
    private const val MAX_RETRY_ATTEMPTS = 5
}
