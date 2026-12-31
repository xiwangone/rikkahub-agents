package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import me.rerere.workspace.WorkspaceMirrors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.SshInlineCredentials
import me.rerere.rikkahub.data.model.SshWorkspaceDraft
import me.rerere.rikkahub.data.vault.VAULT_REF_PREFIX
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.data.model.normalizeStorageMountPath
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.message
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.workspace.RootfsInstallProgress
import java.io.File
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.BackgroundStatus
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceLayout
import me.rerere.workspace.WorkspaceTreeResult
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceDistroInfo
import me.rerere.workspace.WorkspaceEnvironmentInfo
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceListResult
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellBackend
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStats
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.collectWorkspaceStats
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshShell
import me.rerere.workspace.ssh.SshWorkspaceBackend
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.qa.QaEventLogger
import me.rerere.rikkahub.data.workspace.WorkspaceMountSwitch

/** chroot 开启失败的原因：UI 按此取本地化文案（异常 message 保留英文供日志排障）。 */
enum class ChrootEnableFailure { ROOT_REQUIRED, NO_WORKSPACE, PROBE_FAILED }

/** chroot 开启失败。[detail] 是可展示的技术细节（探测输出片段等）。 */
class ChrootEnableException(
    val reason: ChrootEnableFailure,
    val detail: String = "",
    message: String,
) : IllegalStateException(message)

/**
 * 设置失败的可展示形态：已知原因带 [reason]（UI 取本地化文案并附 [detail]），
 * 未知异常兜底展示 [raw] 原文（不翻译，便于排障）。
 */
data class SettingsError(val reason: ChrootEnableFailure?, val detail: String, val raw: String) {
    internal val remoteEnvironments = ConcurrentHashMap<String, RemoteEnvironment>()

    companion object {
        fun of(e: Throwable): SettingsError = if (e is ChrootEnableException) {
            SettingsError(reason = e.reason, detail = e.detail, raw = e.message.orEmpty())
        } else {
            SettingsError(reason = null, detail = "", raw = e.message.orEmpty())
        }
    }
}

@Suppress("LongParameterList", "LargeClass", "TooGenericExceptionCaught")
// 工作区仓库聚合本地/SFTP 两类后端与挂载、Rootfs、凭据等协作者；拆成多个类会把这些
// 协作者分散到多处而割裂同一职责（上传/列举/命令/导出都依赖同一组依赖）。
// 网络/IO 失败面广，统一兜住后按可用性降级（拿不到环境信息返回 null 等）。
class WorkspaceRepository(
    internal val dao: WorkspaceDAO,
    internal val manager: WorkspaceManager,
    internal val rootfsInstaller: RootfsInstaller,
    internal val settingsStore: SettingsStore,
    internal val mountSwitch: WorkspaceMountSwitch,
    internal val sshPool: SshConnectionPool,
    internal val vaultRepository: CredentialVaultRepository,
    internal val remoteBackgroundTasks: RemoteBackgroundTasks,
) {
    fun listFlow(): Flow<List<WorkspaceEntity>> = dao.listFlow()

    private fun me.rerere.rikkahub.data.datastore.Settings.toWorkspaceMirrors(): WorkspaceMirrors =
        WorkspaceMirrors(
            apk = workspaceApkMirror,
            apt = workspaceAptMirror,
            pip = workspacePipMirror,
            npm = workspaceNpmMirror,
        )

    /** 当前沙箱镜像配置（全局配置，应用时写入所有已安装 rootfs）。 */
    fun mirrorsNow(): WorkspaceMirrors = settingsStore.settingsFlow.value.toWorkspaceMirrors()

    fun mirrorsFlow(): Flow<WorkspaceMirrors> =
        settingsStore.settingsFlow.map { s -> s.toWorkspaceMirrors() }

    /** 保存镜像配置并应用到所有已安装的 rootfs；返回实际写入成功的沙箱数量。 */
    suspend fun setMirrors(mirrors: WorkspaceMirrors): Int = withContext(Dispatchers.IO) {
        settingsStore.update { current ->
            current.copy(
                workspaceApkMirror = mirrors.apk,
                workspaceAptMirror = mirrors.apt,
                workspacePipMirror = mirrors.pip,
                workspaceNpmMirror = mirrors.npm,
            )
        }
        var applied = 0
        for (workspace in dao.getAll()) {
            if (!manager.hasRootfs(workspace.root)) continue
            val linuxDir = manager.linuxDir(workspace.root)
            if (me.rerere.workspace.applyWorkspaceMirrors(linuxDir, mirrors).isSuccess) {
                applied++
            }
            // 换源后 https 可用性依赖 CA bundle：缺失时顺带从系统 CA 补齐（不覆盖已有）
            me.rerere.workspace.installCaCerts(linuxDir, force = false)
        }
        applied
    }

    /**
     * 把 Android 系统 CA 合并写入所有已安装 rootfs（修复最小 rootfs 缺 CA bundle 导致 https 不可用）。
     * 返回写入成功的沙箱数量。
     */
    suspend fun repairCaCerts(): Int = withContext(Dispatchers.IO) {
        var repaired = 0
        for (workspace in dao.getAll()) {
            if (!manager.hasRootfs(workspace.root)) continue
            if (me.rerere.workspace.installCaCerts(manager.linuxDir(workspace.root)).isSuccess) {
                repaired++
            }
        }
        repaired
    }

    /** 手机存储挂载开关（/sdcard，可选挂载）：设置流，订阅时同步内存桥。 */
    fun sdcardEnabledNow(): Boolean = settingsStore.settingsFlow.value.workspaceSdcardEnabled

    fun sdcardEnabledFlow(): Flow<Boolean> =
        settingsStore.settingsFlow
            .map { it.workspaceSdcardEnabled }
            .onEach { mountSwitch.sdcardEnabled = it }

    /** 容器专用 DNS 配置同步流：订阅时自动同步到内存桥 [mountSwitch]。 */
    fun shellDnsFlow(): Flow<Pair<String, List<String>>> =
        settingsStore.settingsFlow
            .map { it.shellDnsMode to it.shellDnsServers }
            .onEach { (mode, servers) -> mountSwitch.updateShellDns(mode, servers) }

    /** 开关手机存储挂载：写设置 + 同步内存桥（对后续 shell 启动/路径解析即时生效）。 */
    suspend fun setSdcardAccess(enabled: Boolean) {
        settingsStore.update { current -> current.copy(workspaceSdcardEnabled = enabled) }
        mountSwitch.sdcardEnabled = enabled
    }

    private val rootChrootAuditLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 本地工作区 Shell 后端（三态：PROOT / ROOT_CHROOT / DISABLED）。 */
    fun shellBackendNow(): WorkspaceShellBackend =
        WorkspaceShellBackend.fromPreference(
            rawBackend = settingsStore.settingsFlow.value.workspaceShellBackend.name,
            legacyChrootEnabled = settingsStore.settingsFlow.value.workspaceChrootEnabled,
        )

    fun shellBackendFlow(): Flow<WorkspaceShellBackend> =
        settingsStore.settingsFlow
            .map {
                WorkspaceShellBackend.fromPreference(
                    rawBackend = it.workspaceShellBackend.name,
                    legacyChrootEnabled = it.workspaceChrootEnabled,
                )
            }
            .onEach { mountSwitch.backend = it }

    fun effectiveShellBackend(root: String? = null): WorkspaceShellBackend =
        manager.effectiveBackend(root ?: "default")

    fun shellBackendFallbackReason(): String? = manager.lastFallbackReason

    /** chroot 后端开关（兼容派生属性）：设置流，订阅时同步内存桥。 */
    fun chrootEnabledNow(): Boolean = shellBackendNow() == WorkspaceShellBackend.ROOT_CHROOT

    fun chrootEnabledFlow(): Flow<Boolean> =
        shellBackendFlow().map { it == WorkspaceShellBackend.ROOT_CHROOT }

    /**
     * 切换本地 Shell 后端（PROOT / ROOT_CHROOT / DISABLED）：
     * - 切离 ROOT_CHROOT 前执行兜底卸载（umount -R + 清理 .chroot-* 状态文件），不改数据目录；
     * - 切到 ROOT_CHROOT 时若非 root / su 被拒 / probe 失败，自动回退 PROOT 并记录回退原因供 UI 顶栏明示；
     * - 首次成功启用写审计日志（时间 + 后端 + S1 判定分支，不含路径与设备标识）。
     */
    suspend fun setShellBackend(target: WorkspaceShellBackend) = withContext(Dispatchers.IO) {
        if (target != WorkspaceShellBackend.ROOT_CHROOT) {
            dao.getAll().forEach { ws ->
                manager.unmountChroot(ws.root)?.let { r ->
                    if (r.exitCode != 0) {
                        AppLog.w("Workspace", "chroot unmount on switch failed: ${r.stderr}")
                    }
                }
                manager.fixChrootOwner(ws.root)?.let { r ->
                    if (r.exitCode != 0) {
                        AppLog.w("Workspace", "chroot fixowner on switch failed: ${r.stderr}")
                    }
                }
            }
            manager.resetBackendState()
            settingsStore.update { current ->
                current.copy(
                    workspaceShellBackend = target,
                    workspaceChrootEnabled = false,
                )
            }
            mountSwitch.backend = target
            return@withContext
        }

        if (!manager.chrootRunnerReady() || !isSuAccessible()) {
            val reason = if (!manager.chrootRunnerReady()) "helper_scripts_missing" else "su_not_accessible"
            manager.recordFallback(reason)
            settingsStore.update { current ->
                current.copy(
                    workspaceShellBackend = WorkspaceShellBackend.PROOT,
                    workspaceChrootEnabled = false,
                )
            }
            mountSwitch.backend = WorkspaceShellBackend.PROOT
            AppLog.w("WorkspaceAudit", "ts=${System.currentTimeMillis()} backend=PROOT fallback_from=ROOT_CHROOT branch=C reason=$reason")
            QaEventLogger.emit(
                event = "workspace_chroot_fallback",
                fields = mapOf("branch" to "C", "reason" to reason),
            )
            throw ChrootEnableException(
                ChrootEnableFailure.ROOT_REQUIRED,
                message = "chroot requires root: su not accessible on this device. " +
                    "Grant this app root access in your root manager (e.g. Magisk) and retry.",
            )
        }

        val workspace = dao.getAll().firstOrNull()
            ?: throw ChrootEnableException(
                ChrootEnableFailure.NO_WORKSPACE,
                message = "chroot probe: no workspace",
            )
        val probeResult = manager.probeChroot(workspace.root)
        if (probeResult != null && !probeResult.supported) {
            val reason = "probe_failed(branch=${probeResult.branch}, fail=${probeResult.fail})"
            manager.recordFallback(reason)
            settingsStore.update { current ->
                current.copy(
                    workspaceShellBackend = WorkspaceShellBackend.PROOT,
                    workspaceChrootEnabled = false,
                )
            }
            mountSwitch.backend = WorkspaceShellBackend.PROOT
            AppLog.w(
                "WorkspaceAudit",
                "ts=${System.currentTimeMillis()} backend=PROOT fallback_from=ROOT_CHROOT branch=${probeResult.branch} fail=${probeResult.fail}",
            )
            QaEventLogger.emit(
                event = "workspace_chroot_fallback",
                fields = mapOf("branch" to probeResult.branch, "reason" to probeResult.fail),
            )
            throw ChrootEnableException(
                ChrootEnableFailure.PROBE_FAILED,
                detail = probeResult.raw.take(400),
                message = "chroot probe failed (${probeResult.fail} checks)",
            )
        }

        if (rootChrootAuditLogged.compareAndSet(false, true)) {
            val branch = probeResult?.branch ?: "A"
            val pass = probeResult?.pass ?: 0
            val warn = probeResult?.warn ?: 0
            AppLog.i(
                "WorkspaceAudit",
                "ts=${System.currentTimeMillis()} backend=ROOT_CHROOT branch=$branch pass=$pass fail=0 warn=$warn",
            )
        }
        manager.resetBackendState(workspace.root)
        settingsStore.update { current ->
            current.copy(
                workspaceShellBackend = WorkspaceShellBackend.ROOT_CHROOT,
                workspaceChrootEnabled = true,
            )
        }
        mountSwitch.backend = WorkspaceShellBackend.ROOT_CHROOT
    }

    /** 开关 chroot 后端（兼容入口）：委托给 [setShellBackend]。 */
    suspend fun setChrootEnabled(enabled: Boolean) =
        setShellBackend(if (enabled) WorkspaceShellBackend.ROOT_CHROOT else WorkspaceShellBackend.PROOT)

    /** chroot 后端是否就绪（脚本缺失时为 false → 开关开着实际也走 proot；供 UI 显性提示）。 */
    fun chrootBackendReady(): Boolean = manager.chrootRunnerReady()

    /** chroot 前置预检：su 可执行且 3s 内响应（无 root 设备抛 IOException / 未授权则超时） */
    private fun isSuAccessible(): Boolean = runCatching {
        val p = ProcessBuilder("su", "-c", "id").start()
        val ok = p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
        p.destroy()
        ok
    }.getOrDefault(false)

    /** chroot 能力探测透传（root 层探测结果；null = 非实验 runner） */
    fun probeChroot(root: String) = manager.probeChroot(root)

    /** 保存工作区画像标签（JSON 数组落库；阶段 3 任务路由的匹配键）。 */
    suspend fun setTags(id: String, tags: List<String>) {
        dao.getById(id) ?: error("Workspace not found: $id")
        dao.setTags(id, JsonInstant.encodeToString(tags), System.currentTimeMillis())
    }

    /** 资源面板采集（内部）：查实体 → 采集。失败向上抛，由调用方兜底。 */
    private suspend fun workspaceStats(id: String): WorkspaceStats = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        // 远程工作区没有本地目录可扫, 采集结果全是 0, 不如不采（调用方 runCatching 兜住后详情页显示 "-"）
        requireLocalRootfs(workspace, "workspace stats collection")
        collectWorkspaceStats(manager.workspaceDir(workspace.root), manager.linuxDir(workspace.root))
    }

    // ---------- 资源面板：采集与页面生命周期解耦 + 进程内缓存 ----------
    // 大区（数万文件）遍历可达分钟级；挂在页面订阅生命周期上（WhileSubscribed）会随页面
    // 退出被取消 → 大工作区永远采不完（反复进出始终 "-"）。
    // 改为独立 scope 后台采集，结果驻留进程内缓存；持久化（跨进程）列为后续。

    private val statsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _statsById = MutableStateFlow<Map<String, WorkspaceStats>>(emptyMap())

    /** 启动恢复门闩：requestWorkspaceStats 先等它完成，避免恢复未落时误判空缓存而重采。 */
    private var restoreJob: Job? = null

    init {
        // 跨进程持久化：进程启动即恢复上次采集结果，详情页秒显；随后按 TTL 静默刷新
        restoreJob = statsScope.launch {
            val json = settingsStore.settingsFlow.first().workspaceStatsCache
            val restored = parseCache(json).mapValues { (_, c) ->
                WorkspaceStats(c.rootBytes, c.packageCount, c.kernel)
            }
            if (restored.isNotEmpty()) _statsById.value = restored
        }
    }

    /** key = workspace id。采集成功即持久化（跨进程），失败不落缓存。 */
    val statsById: StateFlow<Map<String, WorkspaceStats>> = _statsById.asStateFlow()

    /**
     * 最近一次手动刷新资源画像的失败原因（null = 无失败/已消费）。
     * 采集本身是后台任务，失败只记日志用户看不到；经此状态交给详情页弹 Toast。
     * 自动采集（[requestWorkspaceStats]）的失败不进这里，避免后台静默采集也弹提示。
     */
    private val _statsRefreshFailure = MutableStateFlow<String?>(null)
    val statsRefreshFailure: StateFlow<String?> = _statsRefreshFailure.asStateFlow()

    /** 详情页消费掉刷新失败提示后清零，避免重组/重进重复弹。 */
    fun clearStatsRefreshFailure() {
        _statsRefreshFailure.value = null
    }

    /** 请求采集 [id] 的资源画像：缓存未过期（24h）跳过，否则后台采集并持久化（不阻塞、不随页面退出中断）。 */
    fun requestWorkspaceStats(id: String) {
        statsScope.launch {
            restoreJob?.join()
            // 远程工作区没有本地目录可扫：直接跳过，不采、不记 ERROR
            // （采集是页面自动触发的，抛异常只会刷日志）。
            if (dao.getById(id)?.capabilities()?.rootfs != true) return@launch
            val cachedAt = parseCache(settingsStore.settingsFlow.first().workspaceStatsCache)[id]?.at ?: 0L
            if (_statsById.value.containsKey(id) && System.currentTimeMillis() - cachedAt < STATS_TTL_MS) {
                return@launch
            }
            runCatching { workspaceStats(id) }
                .onSuccess { stats ->
                    AppLog.i(
                        "WorkspaceStats",
                        "cached id=$id: rootBytes=${stats.rootBytes}, packages=${stats.packageCount}, kernel=${stats.kernel}",
                    )
                    _statsById.value = _statsById.value + (id to stats)
                    persistStats(id, stats)
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    AppLog.e("WorkspaceStats", "collect failed for $id", it)
                }
        }
    }

    /** 强制重采（详情页手动刷新用），无视 TTL。失败原因进 [statsRefreshFailure] 供 UI 提示。 */
    fun refreshWorkspaceStats(id: String) {
        statsScope.launch {
            if (dao.getById(id)?.capabilities()?.rootfs != true) return@launch
            runCatching { workspaceStats(id) }
                .onSuccess { stats ->
                    _statsById.value = _statsById.value + (id to stats)
                    persistStats(id, stats)
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    AppLog.e("WorkspaceStats", "refresh failed for $id", it)
                    _statsRefreshFailure.value = it.message ?: it::class.simpleName ?: "?"
                }
        }
    }

    private suspend fun persistStats(id: String, stats: WorkspaceStats) {
        runCatching {
            settingsStore.update { current ->
                val map = parseCache(current.workspaceStatsCache).toMutableMap()
                map[id] = CachedStats(stats.rootBytes, stats.packageCount, stats.kernel, System.currentTimeMillis())
                // 上限保护：只留最近 50 个工作区的画像
                val trimmed = map.entries.sortedByDescending { it.value.at }.take(50).associate { it.toPair() }
                current.copy(workspaceStatsCache = JsonInstant.encodeToString(trimmed))
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun checkIntegrity() = withContext(Dispatchers.IO) {
        val workspaces = dao.getAll()
        for (workspace in workspaces) {
            // 文件不在本机的工作区 (远程) 没有本地目录和 Rootfs, 无从校验
            if (!workspace.capabilities().localFiles) continue
            val dir = manager.workspaceDir(workspace.root)
            if (!dir.exists()) {
                // 目录缺失时不删除记录(例如恢复备份后工作区文件未随数据库一起恢复),
                // 仅标记为 BROKEN 以保留记录与助手绑定, 避免误删用户工作区
                AppLog.i(TAG, "Workspace directory missing, marking as broken: id=${workspace.id}, root=${workspace.root}")
                if (workspace.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    updateShellState(workspace.id, WorkspaceShellStatus.BROKEN.name)
                }
                continue
            }
            val statusName = workspace.shellStatus
            if ((statusName == WorkspaceShellStatus.READY.name || statusName == WorkspaceShellStatus.INSTALLING.name)
                && !manager.hasRootfs(workspace.root)
            ) {
                AppLog.i(TAG, "Rootfs missing, resetting shell status: id=${workspace.id}")
                updateShellState(workspace.id, WorkspaceShellStatus.DISABLED.name)
            }
        }
    }

    // 注意：这里**不要**加行缓存。曾试过「写时失效」的进程内缓存来省掉一次文件类工具调用里的
    // 重复 Room 查询，收益是毫秒级，但失效点很难覆盖全：漏掉 setTags /
    // setShellCompatibilityMode 以及 saveSshImpl 的写路径后，会表现为「配置已更新，
    // 但工具仍按旧值判断路径边界」，属于极难排查的一类问题。宁可多一次查询。
    suspend fun getById(id: String): WorkspaceEntity? = dao.getById(id)

    /** 所有工作区（按创建顺序）。授权写沙箱 token 时取第一个（主工作区）。 */
    suspend fun getAll(): List<WorkspaceEntity> = dao.getAll()

    /**
     * 把「工作区 id 或 label」解析成工作区 id；解析不了返回 null。
     *
     * 模型在 `subagent_dispatch(workspace=…)` / `workspace_shell(workspace=…)` 里用
     * `workspace_list` 返回的 **label**（`name#id前8位`，见
     * [WorkspaceEntity.label]）指代目标工作区。只用名称的话，工作区改名或删除
     * 后名称可被另一个工作区复用，旧调用会静默落到另一台机器上；label 把名称
     * 与 id 前缀绑在一起，对不上返回 null，由调用方明确报错并列候选
     * （[describeWorkspaces]），不执行、不猜。纯名称同样返回 null——它无法
     * 区分复用前后的两个工作区。
     *
     * 顺序：id 精确命中 → label 唯一命中。label 不唯一（同名且 id 前缀相同，
     * 只可能是外部导入的数据）返回 null，防御性不猜。
     */
    suspend fun resolveWorkspaceId(requested: String): String? {
        val query = requested.trim()
        if (query.isEmpty()) return null
        getById(query)?.let { return it.id }
        return getAll()
            .filter { it.matchesLabel(query) }
            .singleOrNull()
            ?.id
    }

    /** `label (id)` 清单，供「未知工作区」报错时给模型/用户列候选。 */
    suspend fun describeWorkspaces(): String =
        getAll().joinToString(", ") { "${it.label()} (${it.id})" }

    suspend fun create(name: String): WorkspaceEntity {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val finalName = name.trim().ifBlank { "Workspace" }
        require(!isNameTaken(finalName, excludeId = null)) {
            "Workspace name already exists: $finalName"
        }
        val workspace = WorkspaceEntity(
            id = id,
            name = finalName,
            root = id,
            createdAt = now,
            updatedAt = now,
            lastAccessAt = null,
        )
        manager.ensureWorkspace(workspace.root)
        try {
            dao.upsert(workspace)
        } catch (e: CancellationException) {
            // 取消不是写库失败：upsert 可能已经提交，删目录反而会造出"记录在、目录没了"。
            // 取消时把目录留着，最坏是孤儿（workspace_list 可列出并清理）。
            throw e
        } catch (e: Throwable) {
            // 目录先建、DB 后写：写库失败就把刚建的目录删掉。
            // 否则目录还在、记录没了 → UI 只列 DB，那个目录既看不见也删不掉（成孤儿）。
            runCatching { manager.deleteWorkspace(workspace.root) }
            throw e
        }
        return workspace
    }

    suspend fun probeSsh(id: String?, draft: SshWorkspaceDraft): SshProbeResult = probeSshImpl(id, draft)

    suspend fun saveSsh(id: String?, draft: SshWorkspaceDraft): WorkspaceEntity = saveSshImpl(id, draft)

    /** 创建自托管沙箱工作区，宿主复用已有 SSH 工作区的连接配置。 */
    suspend fun createSandboxSelfHosted(
        name: String,
        sourceWorkspaceId: String,
        config: me.rerere.workspace.sandbox.SandboxConfig =
            me.rerere.workspace.sandbox.SandboxConfig(
                providerType = me.rerere.workspace.sandbox.SandboxProviderType.SELF_HOSTED,
            ),
    ): WorkspaceEntity = createSandboxSelfHostedImpl(name, sourceWorkspaceId, config)

    /** 创建外部云沙箱工作区（E2B / 千问 / 自定义），只建档、会话首次使用时创建。 */
    suspend fun createSandboxCloud(
        name: String,
        config: me.rerere.workspace.sandbox.SandboxConfig,
    ): WorkspaceEntity = createSandboxCloudImpl(name, config)

    /** 凭证库条目名清单（只回名字），供创建云沙箱时选择 apiKeyRef。 */
    suspend fun sandboxCredentialNames(): List<String> = sandboxCredentialNamesImpl()

    /** 更新已有沙箱工作区的配置（端点/模板/引用/超时/端口等），providerType 不可改。 */
    suspend fun updateSandboxConfig(
        id: String,
        config: me.rerere.workspace.sandbox.SandboxConfig,
    ): WorkspaceEntity = updateSandboxConfigImpl(id, config)

    /** 沙箱会话当前状态；无会话返回 null，不为查状态而建会话。 */
    suspend fun sandboxState(id: String) = sandboxStateImpl(id)

    /** 开关云沙箱凭证注入许可（默认禁；开启后仍走既有 env 注入审批）。 */
    suspend fun setSandboxCredentialInjection(id: String, allowed: Boolean) =
        setSandboxCredentialInjectionImpl(id, allowed)

    suspend fun pauseSandbox(id: String) = pauseSandboxImpl(id)

    suspend fun resumeSandbox(id: String) = resumeSandboxImpl(id)

    /** 显式重置沙箱会话（会话丢失后的恢复入口，不自动重跑旧命令）。 */
    suspend fun resetSandboxSession(id: String) = resetSandboxSessionImpl(id)

    /**
     * 改公网端口开关：自托管热开关（关闭即断映射），云档创建时生效、
     * 已有会话时须重置删文件（未确认时返回 REQUIRES_RESET 不改动）。
     */
    suspend fun setSandboxPublicTraffic(
        id: String,
        allowed: Boolean,
        resetConfirmed: Boolean = false,
    ) = setSandboxPublicTrafficImpl(id, allowed, resetConfirmed)

    /** 设置自托管档自有反代/隧道域名后缀。 */
    suspend fun setSandboxPublicHostBase(id: String, publicHostBase: String?) =
        setSandboxPublicHostBaseImpl(id, publicHostBase)

    /** 声明端口映射（持久化 + 会话存在时立即登记）。 */
    suspend fun declareSandboxPort(id: String, containerPort: Int) =
        declareSandboxPortImpl(id, containerPort)

    /** 移除端口声明（自托管同时断映射）。 */
    suspend fun removeSandboxPort(id: String, containerPort: Int) =
        removeSandboxPortImpl(id, containerPort)

    /** 已声明端口映射列表（链接复制来源）。 */
    suspend fun sandboxPortMappings(id: String) = sandboxPortMappingsImpl(id)

    /** 距闲置自动暂停剩余毫秒；未知为 null。 */
    suspend fun sandboxIdleRemaining(id: String) = sandboxIdleRemainingImpl(id)

    suspend fun rename(id: String, name: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        val finalName = name.trim().ifBlank { workspace.name }
        require(!isNameTaken(finalName, excludeId = id)) {
            "Workspace name already exists: $finalName"
        }
        dao.upsert(
            workspace.copy(
                name = finalName,
                updatedAt = System.currentTimeMillis(),
            )
        )
        return true
    }

    /** 名字是否已被其他 workspace 占用（trim 后精确匹配，排除 [excludeId] 自身） */
    suspend fun isNameTaken(name: String, excludeId: String?): Boolean {
        val target = name.trim()
        return dao.getAll().any { it.id != excludeId && it.name.trim() == target }
    }

    suspend fun setShellCompatibilityMode(id: String, enabled: Boolean) {
        dao.setShellCompatibilityMode(id, enabled, System.currentTimeMillis())
    }

    /**
     * 保存共享存储挂载列表, 路径规范化后按路径去重; 只对下次执行的命令和新开的终端生效。
     * 新加入的路径必须是可访问的目录, 已保存的路径不再校验, 这样 SD 卡拔出后仍能删除或修改其他条目。
     */
    suspend fun setStorageMounts(id: String, mounts: List<WorkspaceStorageMount>) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        require(workspace.capabilities().rootfs) { "Storage mounts are only available for local workspaces" }
        val savedPaths = workspace.storageMountList().mapTo(HashSet()) { it.path }
        val normalized = mounts
            .map { it.copy(path = normalizeStorageMountPath(it.path)) }
            .distinctBy { it.path }
        withContext(Dispatchers.IO) {
            normalized.filterNot { it.path in savedPaths }.forEach { mount ->
                require(File(mount.path).isDirectory) {
                    "Folder does not exist, or all files access is not granted: ${mount.path}"
                }
            }
        }
        dao.upsert(
            workspace.copy(
                storageMounts = JsonInstant.encodeToString(normalized),
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    suspend fun setToolApproval(id: String, toolName: String, needsApproval: Boolean): Boolean {
        val workspace = dao.getById(id) ?: return false
        val overrides = workspace.toolApprovalOverrides() + (toolName to needsApproval)
        dao.upsert(
            workspace.copy(
                toolApprovals = JsonInstant.encodeToString(overrides),
                updatedAt = System.currentTimeMillis(),
            )
        )
        return true
    }

    private fun postInstallSetup(root: String) {
        val linuxDir = manager.linuxDir(root)
        me.rerere.workspace.applyWorkspaceMirrors(linuxDir, mirrorsNow())
            .onFailure { AppLog.w("Workspace", "post-install mirror setup failed for $root", it) }
        me.rerere.workspace.installCaCerts(linuxDir, force = false)
            .onFailure { AppLog.w("Workspace", "post-install CA setup failed for $root", it) }
    }

    private suspend fun executeRootfsMutation(
        id: String,
        featureName: String?,
        restoreStateOnFailure: Boolean,
        logTag: String,
        block: (WorkspaceEntity) -> Unit,
    ): Boolean {
        val workspace = dao.getById(id) ?: return false
        if (featureName != null) {
            requireLocalRootfs(workspace, featureName)
        }
        updateShellState(workspace, WorkspaceShellStatus.INSTALLING.name)
        try {
            runInterruptible(Dispatchers.IO) {
                block(workspace)
                postInstallSetup(workspace.root)
            }
            updateShellState(workspace, WorkspaceShellStatus.READY.name)
            refreshWorkspaceStats(id)
            return true
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw e
        } catch (e: InterruptedException) {
            withContext(NonCancellable) {
                restoreShellState(workspace)
            }
            throw CancellationException("Rootfs operation cancelled").also { it.initCause(e) }
        } catch (e: Throwable) {
            AppLog.e(TAG, "$logTag failed: workspace=${workspace.id}, root=${workspace.root}", e)
            if (restoreStateOnFailure) {
                restoreShellState(workspace)
            } else {
                updateShellState(workspace, WorkspaceShellStatus.BROKEN.name)
            }
            throw e
        }
    }

    /** 从本地归档文件安装 rootfs（离线/内网分发场景，无需下载）。 */
    suspend fun installRootfsFromFile(
        id: String,
        archivePath: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean =
        executeRootfsMutation(
            id = id,
            featureName = "Rootfs install from file",
            restoreStateOnFailure = false,
            logTag = "installRootfsFromFile($archivePath)",
        ) { workspace ->
            rootfsInstaller.installFromFile(workspace.root, File(archivePath), onProgress)
        }

    suspend fun installRootfs(
        id: String,
        url: String,
        expectedSha256: String? = null,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean =
        executeRootfsMutation(
            id = id,
            featureName = null,
            restoreStateOnFailure = false,
            logTag = "installRootfs($url)",
        ) { workspace ->
            rootfsInstaller.install(workspace.root, url, expectedSha256, onProgress)
        }

    /** 无损覆盖更新发行版 rootfs（保留用户数据目录与已有镜像/证书配置）。 */
    suspend fun updateRootfs(
        id: String,
        url: String,
        expectedSha256: String? = null,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean =
        executeRootfsMutation(
            id = id,
            featureName = "Rootfs update",
            restoreStateOnFailure = true,
            logTag = "updateRootfs($url)",
        ) { workspace ->
            rootfsInstaller.update(workspace.root, url, expectedSha256, onProgress)
        }

    /** 从本地归档无损覆盖更新发行版 rootfs。 */
    suspend fun updateRootfsFromFile(
        id: String,
        archivePath: String,
        onProgress: (RootfsInstallProgress) -> Unit = {},
    ): Boolean =
        executeRootfsMutation(
            id = id,
            featureName = "Rootfs update from file",
            restoreStateOnFailure = true,
            logTag = "updateRootfsFromFile($archivePath)",
        ) { workspace ->
            rootfsInstaller.updateFromFile(workspace.root, File(archivePath), onProgress)
        }

    /** 在现有发行版内通过系统包管理器（apk/apt/dnf/pacman）原位升级已安装软件包。 */
    suspend fun upgradeDistroPackages(id: String): WorkspaceCommandResult {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireLocalRootfs(workspace, "Distro package upgrade")
        val linuxDir = manager.linuxDir(workspace.root)
        withContext(Dispatchers.IO) {
            runCatching { me.rerere.workspace.applyWorkspaceMirrors(linuxDir, mirrorsNow()) }
            runCatching { me.rerere.workspace.installCaCerts(linuxDir, force = false) }
        }
        val upgradeCmd =
            "if command -v apk >/dev/null 2>&1; then " +
                "apk update && apk upgrade --available; " +
                "elif command -v apt-get >/dev/null 2>&1; then " +
                "export DEBIAN_FRONTEND=noninteractive && apt-get update && " +
                "apt-get dist-upgrade -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold; " +
                "elif command -v dnf >/dev/null 2>&1; then " +
                "dnf upgrade -y; " +
                "elif command -v pacman >/dev/null 2>&1; then " +
                "pacman -Syu --noconfirm; " +
                "else echo \"Unsupported package manager\" >&2; exit 127; fi"
        val result = executeCommand(id = id, command = upgradeCmd, timeoutMillis = 600_000L)
        refreshWorkspaceStats(id)
        return result
    }

    /** 工作区在执行环境内的目录约定, 工作区不存在时返回 null; 不解密凭据也不建立连接 */
    suspend fun layout(id: String): WorkspaceLayout? = dao.getById(id)?.let { workspace ->
        when {
            workspace.isSsh() ->
                workspace.sshSettings()?.let { SshWorkspaceBackend.layoutOf(it.remoteDir) }

            workspace.isSandbox() -> workspace.workspaceDir()?.let { SshWorkspaceBackend.layoutOf(it) }
            else -> manager.layout(workspace.extraBindMounts())
        }
    }

    suspend fun listFiles(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        limit: Int? = null,
    ): List<WorkspaceFileEntry> {
        val workspace = dao.getById(id) ?: return emptyList()
        return readFromBackend(workspace) { it.listFiles(area, path, limit) }
    }

    /** 与 [listFiles] 相同, 但额外返回是否因上限截断以及截断前的总数。 */
    suspend fun listFilesDetailed(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        limit: Int? = null,
    ): WorkspaceListResult {
        val workspace = dao.getById(id) ?: return WorkspaceListResult(emptyList(), false, 0)
        return readFromBackend(workspace) { it.listFilesDetailed(area, path, limit) }
    }

    suspend fun readText(
        id: String,
        path: String,
    ): String {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return readFromBackend(workspace) { it.readText(path) }
    }

    suspend fun writeText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withBackend(workspace) { it.writeText(path, text, overwrite) }
    }

    /**
     * 读取文本用于应用内预览/编辑, 支持两个存储区.
     * FILES 区走 [WorkspaceBackend.readText] (自带大小保护); LINUX 区通过 exportFile 读入内存,
     * 因此这里对 LINUX 区显式做大小限制, 避免大文件撑爆内存.
     */
    suspend fun readTextForPreview(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): String {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return readFromBackend(workspace) { backend ->
            when (area) {
                WorkspaceStorageArea.FILES -> backend.readText(path)
                WorkspaceStorageArea.LINUX -> {
                    val size = backend.fileSize(area, path)
                    require(size <= MAX_PREVIEW_BYTES) {
                        "File too large, cannot preview (${size} bytes)"
                    }
                    ByteArrayOutputStream().use { out ->
                        backend.exportFile(area, path, out)
                        out.toString(Charsets.UTF_8.name())
                    }
                }
            }
        }
    }

    suspend fun importFile(
        id: String,
        area: WorkspaceStorageArea,
        destinationPath: String,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withBackend(workspace) { it.importFile(area, destinationPath, fileName, inputStream) }
    }

    suspend fun fileSize(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): Long {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return readFromBackend(workspace) { it.fileSize(area, path) }
    }

    /** 宿主机上可直接访问的文件; 没有本地落点的工作区返回 null */
    suspend fun resolveFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
    ): File? {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withBackend(workspace) { it.localFile(area, path) }
    }

    suspend fun exportFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        outputStream: OutputStream,
    ) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        withBackend(workspace) { it.exportFile(area, path, outputStream) }
    }

    /** 按环境内绝对路径读取文件大小, 本地工作区支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun absoluteFileSize(
        id: String,
        path: String,
    ): Long {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return readFromBackend(workspace) { it.absoluteFileSize(path) }
    }

    /** 按环境内绝对路径导出文件内容, 本地工作区支持 /workspace、bind mount 与 Rootfs 内部路径 */
    suspend fun exportAbsoluteFile(
        id: String,
        path: String,
        outputStream: OutputStream,
    ) {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        readFromBackend(workspace) { it.exportAbsoluteFile(path, outputStream) }
    }

    /**
     * 按环境内绝对路径写入 UTF-8 文本; 本地工作区在 Rootfs 内用 shell 写, 因此和命令一样支持取消。
     * [mode] 是已校验的八进制权限, 为空表示不改权限。
     */
    suspend fun writeAbsoluteText(
        id: String,
        path: String,
        text: String,
        overwrite: Boolean,
        mode: String? = null,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return readFromBackend(workspace) { it.writeAbsoluteText(path, text, overwrite, mode) }
    }

    /** 按环境内绝对路径写入原始字节（二进制文件凭证注入用）；语义同 [writeAbsoluteText]。 */
    suspend fun writeAbsoluteBytes(
        id: String,
        path: String,
        bytes: ByteArray,
        overwrite: Boolean,
        mode: String? = null,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return readFromBackend(workspace) { it.writeAbsoluteBytes(path, bytes, overwrite, mode) }
    }

    /** 按环境内绝对路径创建目录, 已是目录时返回该条目 */
    suspend fun createAbsoluteFolder(
        id: String,
        path: String,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withBackend(workspace) { it.createAbsoluteFolder(path) }
    }

    /** 按环境内绝对路径取宿主机上的文件; 不存在、不是文件或没有本地落点时返回 null */
    suspend fun resolveAbsoluteFile(
        id: String,
        path: String,
    ): File? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        runCatching { backendOf(workspace).localAbsoluteFile(path) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
            ?.takeIf { it.isFile }
    }

    /** 执行命令实际使用的 shell 路径; 远程工作区要先连接, 没有 Rootfs 的本地工作区返回 null */
    suspend fun readShellPath(id: String): String? = withContext(Dispatchers.IO) {
        val workspace = dao.getById(id) ?: return@withContext null
        if (!workspace.isSsh() && !workspace.isSandbox() && !manager.hasRootfs(workspace.root)) {
            return@withContext null
        }
        runCatching { backendOf(workspace).shell() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
    }

    /**
     * 读取执行环境的发行版信息：本机工作区读 Rootfs 目录，远程工作区连上主机读 `/etc/os-release`。
     * 读不到（无 rootfs、主机不可达、文件缺失）时返回 null。
     */
    suspend fun readDistroInfo(id: String): WorkspaceDistroInfo? {
        val workspace = dao.getById(id) ?: return null
        if (workspace.isSsh()) {
            // 凭据缺失（如一次性凭据在进程重启后失效）、主机不可达都算“读不到”：
            // 这一路会被界面加载直接调用，抛异常会冒到主线程崩溃；真正需要凭据时由执行路径报错。
            return runCatching { readRemoteDistroInfo(workspace) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
        }
        if (!workspace.capabilities().rootfs) return null
        return withContext(Dispatchers.IO) {
            runCatching { manager.readDistroInfo(workspace.root) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
        }
    }

    suspend fun readEnvironmentInfo(id: String): WorkspaceEnvironmentInfo? = readEnvironmentInfoImpl(id)

    suspend fun deleteFile(
        id: String,
        area: WorkspaceStorageArea,
        path: String,
        recursive: Boolean,
    ): Boolean {
        val workspace = dao.getById(id) ?: return false
        return withBackend(workspace) { it.deleteFile(area, path, recursive) }
    }

    suspend fun moveFile(
        id: String,
        source: String,
        target: String,
        overwrite: Boolean,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withBackend(workspace) { it.moveFile(area, source, target, overwrite) }
    }

    suspend fun copyFile(
        id: String,
        source: String,
        target: String,
        overwrite: Boolean,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): WorkspaceFileEntry {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        return withBackend(workspace) { it.copyFile(area, source, target, overwrite) }
    }

    suspend fun executeCommand(
        id: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        targetId: String? = null,
        env: Map<String, String> = emptyMap(),
    ): WorkspaceCommandResult {
        // 多工作区：targetId 指定时在目标工作区执行（默认当前工作区）
        val executeId = targetId ?: id
        // shell 触碰手机存储的留痕（文件工具已由路径解析层覆盖；此处覆盖命令串）
        if (command.contains("/sdcard") || cwd.startsWith("/sdcard")) {
            AppLog.i("WorkspaceSdcard", "shell: cwd=$cwd cmd=$command")
        }
        val workspace = dao.getById(executeId) ?: error("Workspace not found: $executeId")
        // env 注入两条路：本地经 Rootfs 的 env -i 参数传入，远程经 SFTP 上传的 0600 临时文件
        // 传入（见 SshWorkspaceBackend.executeCommand），命令结束后删除；值不进命令行。
        // runInterruptible 让协程取消转化为线程中断，从而打断阻塞的 Process.waitFor 并杀掉进程
        // ⚠ backendOf 是 suspend（可能要解析 SSH 凭证），必须在 runInterruptible 之外先取好；
        //   后端方法本身都是阻塞调用，所以 lambda 里只放非 suspend 的调用。
        // 沙箱同样走 backendOf（会话隔离包装），不能落到本地 manager。
        val sshBackend = if (workspace.isSsh() || workspace.isSandbox()) backendOf(workspace) else null
        return runInterruptible(Dispatchers.IO) {
            if (sshBackend != null) {
                sshBackend.executeCommand(command, cwd, timeoutMillis, stdin, env)
            } else {
                manager.executeCommand(
                    workspace.root, command, cwd, timeoutMillis, stdin,
                    env = env,
                    shellCompatibilityMode = workspace.shellCompatibilityMode,
                    extraMounts = workspace.extraBindMounts(),
                )
            }
        }
    }

    /**
     * 打开 SSH 工作区的交互式 shell, 阻塞到连接和 shell 都建立好, 不能在主线程调用。
     * suspend：建连要解析凭证库（见 backendOf）。
     */
    suspend fun openSshShell(workspace: WorkspaceEntity, columns: Int, rows: Int): SshShell {
        val backend = backendOf(workspace) as? SshWorkspaceBackend
            ?: error("Not an SSH workspace: ${workspace.id}")
        return backend.openShell(columns, rows)
    }

    /**
     * 打开云沙箱工作区的交互式 shell：还没有会话时自动创建并回填，
     * 暂停的先唤醒。阻塞到 shell 建立好，不能在主线程调用。
     */
    suspend fun openSandboxShell(
        workspace: WorkspaceEntity,
        columns: Int,
        rows: Int,
    ): me.rerere.workspace.sandbox.SandboxShell =
        openSandboxShellImpl(workspace, columns, rows)

    suspend fun readFolderTree(
        id: String,
        path: String,
        maxDepth: Int = 10,
    ): WorkspaceTreeResult {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        if (workspace.capabilities().localFiles) {
            return withContext(Dispatchers.IO) {
                manager.ensureWorkspace(workspace.root)
                manager.rootfsTree(workspace.root, path, maxDepth)
            }
        }
        // 非本地工作区 (SSH / 云沙箱 / 自托管沙箱): 走后端 folderTree,
        // SSH 有 SFTP 原生遍历, 沙箱用接口默认实现逐层 listFiles 拼树。
        return readFromBackend(workspace) { backend -> backend.folderTree(path, maxDepth) }
    }

    /**
     * 启动后台任务。
     *
     * 用 NonCancellable 而非 runInterruptible（与 executeCommand 相反）：这里的进程要在工具
     * 调用结束后继续跑，取消（例如回合预算到期）绝不能打断启动或丢弃刚拿到的 id——否则进程
     * 已经起来（端口已占），调用方却永远拿不到 id 去查询或停止它。
     */
    suspend fun startBackground(
        id: String,
        command: String,
        cwd: String = "",
        env: Map<String, String> = emptyMap(),
    ): BackgroundStatus {
        val workspace = dao.getById(id) ?: error("Workspace not found: $id")
        requireBackgroundShell(workspace, "background tasks")
        if (workspace.isSsh()) {
            // ⚠ backendOf 是 suspend（可能要解析 SSH 凭证），必须在 withContext
            // 之外先取好；后端方法本身都是阻塞调用。
            val backend = backendOf(workspace) as? SshWorkspaceBackend
                ?: error("Not an SSH workspace: ${workspace.id}")
            return withContext(NonCancellable + Dispatchers.IO) {
                remoteBackgroundTasks.start(backend, workspace.id, command, cwd, env)
            }
        }
        return withContext(NonCancellable + Dispatchers.IO) {
            manager.ensureWorkspace(workspace.root)
            manager.startBackground(workspace.root, command, cwd, env, workspace.extraBindMounts())
        }
    }

    suspend fun backgroundStatus(id: String, taskId: String): BackgroundStatus? {
        val workspace = dao.getById(id) ?: return null
        requireBackgroundShell(workspace, "background tasks")
        if (workspace.isSsh()) {
            val backend = backendOf(workspace) as? SshWorkspaceBackend ?: return null
            return withContext(Dispatchers.IO) { remoteBackgroundTasks.status(backend, workspace.id, taskId) }
        }
        return withContext(Dispatchers.IO) { manager.backgroundStatus(workspace.root, taskId) }
    }

    suspend fun listBackground(id: String): List<BackgroundStatus> {
        val workspace = dao.getById(id) ?: return emptyList()
        requireBackgroundShell(workspace, "background tasks")
        if (workspace.isSsh()) {
            val backend = backendOf(workspace) as? SshWorkspaceBackend ?: return emptyList()
            return withContext(Dispatchers.IO) { remoteBackgroundTasks.list(backend, workspace.id) }
        }
        return withContext(Dispatchers.IO) { manager.listBackground(workspace.root) }
    }

    suspend fun killBackground(id: String, taskId: String): Boolean {
        val workspace = dao.getById(id) ?: return false
        requireBackgroundShell(workspace, "background tasks")
        if (workspace.isSsh()) {
            val backend = backendOf(workspace) as? SshWorkspaceBackend ?: return false
            return withContext(Dispatchers.IO) { remoteBackgroundTasks.kill(backend, workspace.id, taskId) }
        }
        return withContext(Dispatchers.IO) { manager.killBackground(workspace.root, taskId) }
    }

    /**
     * 列出没有数据库记录的工作区目录（孤儿）。
     *
     * 成因：创建流程先建目录再写库，写库失败会留下目录；恢复旧备份后也可能出现。
     * 这些目录在 UI 里看不到，只能靠这里发现与清理。返回（目录名，字节数）。
     */
    suspend fun listOrphanWorkspaces(): List<Pair<String, Long>> = withContext(Dispatchers.IO) {
        val knownRoots = getAll().map { it.root }.toSet()
        manager.listOrphanWorkspaceDirs(knownRoots).map { dir ->
            dir.name to dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
    }

    /** 删除孤儿目录：只接受确实没有记录的名字，避免误删真实工作区。 */
    suspend fun deleteOrphanWorkspace(root: String): Boolean = withContext(Dispatchers.IO) {
        if (getAll().any { it.root == root }) return@withContext false
        manager.deleteWorkspace(root)
    }

    /**
     * 把所有 SSH 工作区里指向 [oldName] 的凭据引用改成 [newName]（含 `$$old.endpoint` 形式）。
     *
     * 工作区的 `ssh_config` 存的是 `$$条目名` 文本；凭证改名不同步这里，引用会静默悬空，
     * 直到连接时才报「凭据不可用」。返回改动的条目数。
     *
     * 先算好全量再一次提交：逐工作区 upsert 时中途失败会留部分已改、部分未改的
     * 混杂态；一次提交则要么全写、要么由 upsertAll 的事务整批回滚。连接池的
     * 关闭是改写后的清理动作（让旧凭据的连接不再复用），不参与事务，批量写完后统一做。
     */
    suspend fun renameCredentialReferences(oldName: String, newName: String): Int {
        if (oldName.isBlank() || newName.isBlank() || oldName == newName) return 0
        val renamed = dao.getAll().mapNotNull { workspace ->
            if (!workspace.isSsh()) return@mapNotNull null
            val settings = workspace.sshSettings() ?: return@mapNotNull null
            fun swap(ref: String?): String? {
                val text = ref?.trim().orEmpty()
                if (text.isEmpty()) return ref
                val suffix = if (text.endsWith(".endpoint")) ".endpoint" else ""
                val name = text.removePrefix(VAULT_REF_PREFIX).removeSuffix(".endpoint")
                return if (name == oldName) "$VAULT_REF_PREFIX$newName$suffix" else ref
            }
            val updated = settings.copy(
                passwordRef = swap(settings.passwordRef),
                privateKeyRef = swap(settings.privateKeyRef),
                passphraseRef = swap(settings.passphraseRef),
            )
            if (updated == settings) null
            else workspace.copy(sshConfig = JsonInstant.encodeToString(updated))
        }
        if (renamed.isEmpty()) return 0
        dao.upsertAll(renamed)
        renamed.forEach { sshPool.close(it.id) }
        return renamed.size
    }

    /**
     * 把所有以 [oldName] 作跳板的 SSH 工作区改成 [newName]。
     *
     * `ssh_config.jumpHost` 存的是**已保存主机名**（与 SshHostsTool.resolveJump 同口径，
     * 去掉首尾空白后精确比对）。主机改名不同步这里，引用会静默悬空，直到连接时才报
     * 「Jump host '…' does not exist」。返回改动的工作区数。
     *
     * 与 [renameCredentialReferences] 同口径：先算全量再一次提交，中途失败整批回滚。
     * 连接池不关：跳板换名不改连接参数，池里的连接照样有效。
     * 删除主机不走这里——把引用悄悄清掉等于把流量改成直连，宁可让连接报错。
     */
    suspend fun renameJumpHostReferences(oldName: String, newName: String): Int {
        if (oldName.isBlank() || newName.isBlank() || oldName == newName) return 0
        val renamed = dao.getAll().mapNotNull { workspace ->
            if (!workspace.isSsh()) return@mapNotNull null
            val settings = workspace.sshSettings() ?: return@mapNotNull null
            if (settings.jumpHost?.trim() != oldName) return@mapNotNull null
            workspace.copy(sshConfig = JsonInstant.encodeToString(settings.copy(jumpHost = newName)))
        }
        if (renamed.isEmpty()) return 0
        dao.upsertAll(renamed)
        return renamed.size
    }

    /**
     * 删除工作区。沙箱工作区连带终止会话；终止失败且 [force] 为 false 时抛
     * SandboxTerminationException 明示并保留记录，force=true 时仍然删除
     * （宿主上可能残留会话目录）。
     */
    suspend fun delete(id: String, force: Boolean = false): Boolean {
        val workspace = dao.getById(id) ?: return false
        if (workspace.isSandbox()) {
            terminateSandboxForDelete(workspace, force)
        }
        sshPool.close(id)
        // 远程后台任务：工作区删掉时顺带杀掉它的远端任务（尽力而为，杀不掉只记日志
        // 不阻断删除）；无论杀没杀掉，指向已删工作区的记录都清掉，不留悬空记录。
        if (workspace.isSsh()) {
            runCatching {
                val backend = backendOf(workspace) as? SshWorkspaceBackend
                if (backend != null) {
                    withContext(Dispatchers.IO) { remoteBackgroundTasks.killAllForWorkspace(backend, workspace.id) }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.w("WorkspaceRepository", "delete: remote background tasks cleanup failed for ${workspace.id}: ${it.message}")
            }
            runCatching { remoteBackgroundTasks.dropAllRecords(workspace.id) }
                .onFailure { if (it is CancellationException) throw it }
        }
        // 远程工作区在本机没有文件可删; 有本地落点的先删文件再删 DB，
        // 文件删除失败则不删 DB（UI 可重试），避免孤儿目录残留
        if (workspace.capabilities().localFiles) {
            val fileDeleted = withContext(Dispatchers.IO) {
                manager.deleteWorkspace(workspace.root)
            }
            if (!fileDeleted) return false
        }
        dao.deleteById(id)
        // 一次性凭据的明文只在这个工作区的生命周期内有意义：删工作区就同步清掉，
        // 避免内存里残留已删工作区的密码/私钥（否则要等进程结束才消失）。
        SshInlineCredentials.remove(id)
        // 终端快捷命令的连接专属套同理：删工作区就清掉它的键，不留孤儿数据；
        // 清理失败只记日志，不阻断删除（下次打开终端时按 id 找不到仍会回落默认）。
        runCatching {
            settingsStore.update { settings ->
                settings.copy(
                    terminalQuickCommandsByWorkspace = settings.terminalQuickCommandsByWorkspace - id,
                )
            }
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.w("WorkspaceRepository", "delete: terminal quick commands cleanup failed for $id: ${it.message}")
        }
        cleanupAssistantReferences(id)
        return true
    }

    internal val remoteEnvironments = ConcurrentHashMap<String, RemoteEnvironment>()

    companion object {
        private const val TAG = "WorkspaceRepository"
        private const val MAX_PREVIEW_BYTES = 512L * 1024

        /** 发行版识别顺序: 远程主机上 /etc/os-release 可能不存在（如部分 Alpine 只有 /usr/lib） */
        internal val OS_RELEASE_CANDIDATES = listOf("/etc/os-release", "/usr/lib/os-release")
        internal const val MAX_OS_RELEASE_BYTES = 8L * 1024

        /** 远程主机连不上时，多久内不再为构建提示词重试 */
        internal const val REMOTE_ENV_RETRY_MS = 60_000L

        /** 缓存 TTL：超过则详情页进入时后台重采（结果落地后覆盖）。 */
        private const val STATS_TTL_MS = 24 * 60 * 60 * 1000L

        private data class CachedStats(
            val rootBytes: Long? = null,
            val packageCount: Int? = null,
            val kernel: String? = null,
            val at: Long = 0,
        )

        private fun parseCache(json: String): Map<String, CachedStats> = runCatching {
            JsonInstant.decodeFromString<Map<String, CachedStats>>(json)
        }.getOrDefault(emptyMap())
    }
}
