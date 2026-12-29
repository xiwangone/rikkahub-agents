package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.content.Context
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import java.util.concurrent.atomic.AtomicLong
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.network.NetworkScope
import me.rerere.rikkahub.data.repository.SshCredentialUnavailableException
import me.rerere.rikkahub.data.network.proxyShellEnvVars
import me.rerere.rikkahub.data.network.resolveProxyPasswordForAuth
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceMountUnavailableException

/**
 * Owns workspace terminal sessions independently from the terminal page lifecycle.
 *
 * A page only attaches a [com.termux.view.TerminalView] to the selected tab. Navigating away
 * therefore keeps every shell and its screen buffer alive; a session is finished only when its
 * tab is explicitly closed (or the shell exits by itself).
 *
 * 会话内部仍以工作区 root 为键（root 是文件区与终端会话的稳定标识）；入口收实体，
 * 因为创建分支要看能力位（SSH 走 ShellTerminalTransport，本机走 proot 进程）。
 */
class WorkspaceTerminalSessionManager internal constructor(
    context: Context,
    private val appScope: AppScope,
    private val workspaceRepository: WorkspaceRepository,
    private val settingsStore: SettingsStore,
) {
    private val appContext = context.applicationContext
    private val workspaceStates = MutableStateFlow<Map<String, WorkspaceTerminalTabsState>>(emptyMap())
    private val nextTabId = AtomicLong(1)
    private val creationJobs = mutableMapOf<String, Job>()

    internal fun observeWorkspace(root: String): Flow<WorkspaceTerminalTabsState> =
        workspaceStates
            .map { states -> states[root] ?: WorkspaceTerminalTabsState() }
            .distinctUntilChanged()

    /**
     * 一次性消费凭据错误标记。
     *
     * `credentialErrorAt` 只应由"某一次连接失败"触发一次；页面弹过输入框后不来清，
     * 标记就会一直留着，凭据补好、重新进终端页仍会再弹一次（时间戳只用于去重，
     * 没有时效含义，所以不能靠时间判断）。
     */
    internal fun acknowledgeCredentialError(root: String) {
        workspaceStates.update { states ->
            val state = states[root] ?: return@update states
            if (state.credentialErrorAt == null) states
            else states + (root to state.copy(credentialErrorAt = null))
        }
    }

    internal fun ensureSession(workspace: WorkspaceEntity) {
        launchCreateTab(workspace = workspace, onlyIfEmpty = true)
    }

    internal fun createTab(workspace: WorkspaceEntity) {
        launchCreateTab(workspace = workspace, onlyIfEmpty = false)
    }

    internal fun selectTab(root: String, tabId: Long) {
        updateState(root) { state ->
            if (state.tabs.none { it.id == tabId }) state else state.copy(selectedTabId = tabId)
        }
    }

    internal fun closeTab(root: String, tabId: Long) {
        var closedTab: WorkspaceTerminalTab? = null
        updateState(root) { state ->
            val closedIndex = state.tabs.indexOfFirst { it.id == tabId }
            if (closedIndex < 0) return@updateState state

            closedTab = state.tabs[closedIndex]
            val remainingTabs = state.tabs.filterNot { it.id == tabId }
            // 关掉当前页签后选谁：先接手原位置那一个（右侧邻居顶上），没有才回退到左边。
            // 两个分支都基于"移除后"的下标，所以不会取到已移除的 tab；只剩空列表时给 null，
            // UI 落回空态而不是停在一个不存在的 id 上。
            val selectedTabId = if (state.selectedTabId == tabId) {
                remainingTabs.getOrNull(closedIndex)?.id
                    ?: remainingTabs.getOrNull(closedIndex - 1)?.id
            } else {
                state.selectedTabId
            }
            state.copy(
                tabs = remainingTabs,
                selectedTabId = selectedTabId,
            )
        }

        // Remove it from observable state before finishing so the finish callback cannot put it
        // back into the UI while the selected TerminalView is being disposed.
        closedTab?.let { tab ->
            tab.client.terminalView = null
            tab.session.finishIfRunning()
        }
    }

    /**
     * Stops all sessions owned by [root] before its rootfs is replaced or the workspace is deleted.
     */
    internal suspend fun closeWorkspace(root: String) = withContext(Dispatchers.Main.immediate) {
        // Wait for rootfs preparation to leave its IO section before callers delete or replace the
        // same files. CancellationException is deliberately rethrown by createTab().
        creationJobs[root]?.cancelAndJoin()

        val state = workspaceStates.getAndUpdate { states -> states - root }[root]
            ?: return@withContext
        state.tabs.forEach { tab ->
            tab.client.terminalView = null
            tab.session.finishIfRunning()
        }
    }

    private fun launchCreateTab(workspace: WorkspaceEntity, onlyIfEmpty: Boolean) {
        val root = workspace.root
        if (root in creationJobs) return

        lateinit var job: Job
        job = appScope.launch(start = CoroutineStart.LAZY) {
            try {
                createTab(cachedWorkspace = workspace, onlyIfEmpty = onlyIfEmpty)
            } finally {
                creationJobs.remove(root, job)
            }
        }
        creationJobs[root] = job
        job.start()
    }

    private suspend fun createTab(cachedWorkspace: WorkspaceEntity, onlyIfEmpty: Boolean) = withContext(Dispatchers.Main.immediate) {
        // 重新读一次: 挂载列表可能在页签打开后改过, 旧快照里的挂载表不可信
        val workspace = workspaceRepository.getById(cachedWorkspace.id) ?: cachedWorkspace
        val root = workspace.root
        val initialState = currentState(root)
        if (initialState.isCreating || (onlyIfEmpty && initialState.tabs.isNotEmpty())) {
            return@withContext
        }
        updateState(root) { it.copy(isCreating = true, errorMessage = null) }

        // 远程工作区没有本机 rootfs 可准备，跳过；本机已就绪的也不重复准备
        val prepared = if (!workspace.capabilities().rootfs ||
            initialState.readiness == WorkspaceTerminalReadiness.Ready
        ) {
            true
        } else {
            try {
                withContext(Dispatchers.IO) {
                    if (!workspaceRootfsReady(appContext, root)) {
                        false
                    } else {
                        prepareWorkspaceTerminalSession(appContext, root)
                        true
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                AppLog.e(TAG, "Failed to prepare terminal for workspace $root", error)
                false
            }
        }

        if (!prepared) {
            updateState(root) {
                it.copy(
                    readiness = WorkspaceTerminalReadiness.NotInstalled,
                    isCreating = false,
                )
            }
            return@withContext
        }

        val tabId = nextTabId.getAndIncrement()
        val tabNumber = currentState(root).nextTabNumber
        val client = WorkspaceTerminalSessionClient(
            context = appContext,
            onTitleUpdated = { title -> updateTitle(root, tabId, title) },
            onFinished = { markFinished(root = root, tabId = tabId) },
        )
        val sessionResult = runCatching {
            createSessionFor(workspace, root, client)
        }.onFailure { error ->
            AppLog.e(TAG, "Failed to create terminal for workspace $root", error)
        }
        val session = sessionResult.getOrNull()

        if (session == null) {
            updateState(root) {
                it.copy(
                    isCreating = false,
                    errorMessage = when (val error = sessionResult.exceptionOrNull()) {
                        is WorkspaceMountUnavailableException ->
                            appContext.getString(
                                R.string.workspace_terminal_mounts_unavailable,
                                error.targets.joinToString(),
                            )
                        is SshCredentialUnavailableException ->
                            appContext.getString(R.string.workspace_credential_missing_error)
                        else -> error?.message ?: appContext.getString(R.string.workspace_terminal_start_failed)
                    },
                )
            }
            return@withContext
        }

        val tab = WorkspaceTerminalTab(
            id = tabId,
            number = tabNumber,
            session = session,
            client = client,
        )
        val removedTabs = addSuccessfulTab(root, tab)
        finishRemovedTabs(removedTabs)
    }

    /** 按工作区类型建终端会话：SSH 与云沙箱走 shell 传输，本机走 proot 进程。 */
    private fun createSessionFor(
        workspace: WorkspaceEntity,
        root: String,
        client: WorkspaceTerminalSessionClient,
    ): TerminalSession = when {
        workspace.isSsh() -> {
            val settings = workspace.sshSettings()
                ?: error("SSH workspace settings missing: ${workspace.id}")
            createWorkspaceTerminalSession(
                transport = ShellTerminalTransport(
                    address = "${settings.username}@${settings.host}:${settings.port}",
                ) { columns, rows ->
                    runCatching { workspaceRepository.openSshShell(workspace, columns, rows) }
                        .onFailure { failure ->
                            // 终端里的失败被库吞成一行文本，用户没法重输：这里把“需要凭据”传给页面
                            if (needsCredentialPrompt(failure, settings.inlineCredential)) {
                                updateState(root) { it.copy(credentialErrorAt = System.currentTimeMillis()) }
                            }
                        }
                        .getOrThrow()
                },
                root = root,
                client = client,
            )
        }

        workspace.isSandbox() -> createWorkspaceTerminalSession(
            transport = ShellTerminalTransport(address = "cloud sandbox") { columns, rows ->
                workspaceRepository.openSandboxShell(workspace, columns, rows)
            },
            root = root,
            client = client,
        )

        else -> createWorkspaceTerminalSession(
            context = appContext,
            root = root,
            client = client,
            shellCompatibilityMode = workspace.shellCompatibilityMode,
            extraMounts = workspace.extraBindMounts(),
            proxyEnv = shellProxyEnv(),
        )
    }

    /**
     * 新会话建出后的状态更新：已结束的旧标签不再占位，返回被移除的旧标签（调用方再停掉其 shell）。
     * 抽成函数是为了不让 createTab 越过复杂度阈值。
     */
    private fun addSuccessfulTab(root: String, tab: WorkspaceTerminalTab): List<WorkspaceTerminalTab> {
        var removedTabs: List<WorkspaceTerminalTab> = emptyList()
        updateState(root) { state ->
            removedTabs = state.tabs.filter { it.finished }
            state.withSuccessfulTab(tab)
        }
        return removedTabs
    }

    /**
     * 已结束的旧标签已不在可见状态里，解绑 TerminalView 并停掉其 shell（与 closeTab 同样的顺序：
     * 先拿掉再停，避免 finish 回调在 view 释放期间又把它放回界面）。
     */
    private fun finishRemovedTabs(tabs: List<WorkspaceTerminalTab>) {
        tabs.forEach { oldTab ->
            oldTab.client.terminalView = null
            oldTab.session.finishIfRunning()
        }
    }

    /**
     * Proxy environment entries for a new local shell, from the current shell
     * route. Empty unless the shell route is PROXY and a proxy is configured.
     * Read live at session creation; a running shell does not pick up later
     * route changes (new terminals do).
     */
    private fun shellProxyEnv(): List<String> {
        val net = settingsStore.settingsFlow.value.networkSetting
        val route = net.routing.resolveRoute(scope = NetworkScope.SHELL)
        val password = resolveProxyPasswordForAuth(net.proxyPassword)
        return proxyShellEnvVars(route, net.proxyUrl, net.proxyUsername, password)
            .map { (key, value) -> "$key=$value" }
    }

    private fun updateTitle(root: String, tabId: Long, title: String?) {
        val normalizedTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        workspaceStates.update { states ->
            val state = states[root] ?: return@update states
            if (state.tabs.none { it.id == tabId }) return@update states

            states + (root to state.copy(
                tabs = state.tabs.map { tab ->
                    if (tab.id == tabId) tab.copy(title = normalizedTitle) else tab
                },
            ))
        }
    }

    private fun markFinished(root: String, tabId: Long) {
        workspaceStates.update { states ->
            val state = states[root] ?: return@update states
            if (state.tabs.none { it.id == tabId }) return@update states

            states + (root to state.copy(
                tabs = state.tabs.map { tab ->
                    if (tab.id == tabId) tab.copy(finished = true) else tab
                },
            ))
        }
    }

    private fun currentState(root: String): WorkspaceTerminalTabsState =
        workspaceStates.value[root] ?: WorkspaceTerminalTabsState()

    private inline fun updateState(
        root: String,
        transform: (WorkspaceTerminalTabsState) -> WorkspaceTerminalTabsState,
    ) {
        workspaceStates.update { states ->
            states + (root to transform(states[root] ?: WorkspaceTerminalTabsState()))
        }
    }

    private companion object {
        // 类名 24 字符, 超过 23 字符会被 logcat 截断, Terminal 缩写为 Term。
        const val TAG = "WorkspaceTermManager"
    }
}

/**
 * 终端侧的失败是否该请用户重输凭据：一次性凭据缺失，或认证失败（密码输错）。
 * 抽成函数是为了不让 [WorkspaceTerminalSessionManager] 的建会话逻辑越过复杂度阈值。
 */
private fun needsCredentialPrompt(failure: Throwable, inlineCredential: Boolean): Boolean =
    failure is SshCredentialUnavailableException || shouldRepromptInlineCredential(failure, inlineCredential)

internal data class WorkspaceTerminalTabsState(
    val tabs: List<WorkspaceTerminalTab> = emptyList(),
    val selectedTabId: Long? = null,
    val readiness: WorkspaceTerminalReadiness = WorkspaceTerminalReadiness.Loading,
    val isCreating: Boolean = false,
    val nextTabNumber: Int = 1,
    /** 上次建会话失败的原因, 成功建出会话或开始重试时清掉 */
    val errorMessage: String? = null,
    /** 认证失败/凭据缺失的时间戳：页面据此弹输入框（终端里只有一行英文，用户没地方重输） */
    val credentialErrorAt: Long? = null,
) {
    /**
     * 新会话建出后的状态：已结束的旧标签不再占位（认证失败重试会反复建标签，不清会越攒越多）。
     * 被移除的旧标签由调用方解绑 TerminalView 并停掉其 shell。
     */
    fun withSuccessfulTab(tab: WorkspaceTerminalTab): WorkspaceTerminalTabsState =
        copy(
            tabs = tabs.filterNot { it.finished } + tab,
            selectedTabId = tab.id,
            readiness = WorkspaceTerminalReadiness.Ready,
            isCreating = false,
            errorMessage = null,
            nextTabNumber = tab.number + 1,
        )
}

internal data class WorkspaceTerminalTab(
    val id: Long,
    val number: Int,
    val session: TerminalSession,
    val client: WorkspaceTerminalSessionClient,
    val title: String? = null,
    val finished: Boolean = false,
)

internal enum class WorkspaceTerminalReadiness {
    Loading,
    Ready,
    NotInstalled,
}
