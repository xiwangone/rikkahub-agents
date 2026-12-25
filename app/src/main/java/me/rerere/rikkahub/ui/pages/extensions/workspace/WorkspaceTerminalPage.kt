package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.widget.Toast
import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.termux.view.TerminalView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.deployCommandFor
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.TerminalCustomKey
import me.rerere.rikkahub.data.model.TerminalQuickCommand
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.repository.resolveSshPlatform
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.ui.components.vault.VaultCredentialPickerDialog
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import me.rerere.rikkahub.data.model.SshInlineCredentials
import me.rerere.workspace.ssh.SshAuthType
import java.io.File

@Composable
fun WorkspaceTerminalPage(id: String) {
    val vm: WorkspaceDetailVM = koinViewModel(parameters = { parametersOf(id) })
    val state by vm.state.collectAsStateWithLifecycle()
    val sessionManager: WorkspaceTerminalSessionManager = koinInject()
    val navController = LocalNavController.current
    val root = state.workspace?.root
    val terminalStateFlow =
        remember(root, sessionManager) {
            root?.let(sessionManager::observeWorkspace) ?: flowOf(WorkspaceTerminalTabsState())
        }
    val terminalState by terminalStateFlow.collectAsStateWithLifecycle(
        initialValue = WorkspaceTerminalTabsState(),
    )
    var pendingCloseTabId by remember(root) { mutableStateOf<Long?>(null) }
    var showBackgroundTasks by remember { mutableStateOf(false) }
    val needsCredential by vm.needsCredential.collectAsStateWithLifecycle()

    // 终端侧认证失败/凭据缺失：终端里只有一行英文，无法重输 → 直接弹输入框。
    // 弹过即消费：标记不清就会一直留着，凭据补好重进页面还会再弹一次。
    // 真又失败（密码错等）会重新写入新时间戳，所以"每次失败弹一次"不丢提醒。
    LaunchedEffect(terminalState.credentialErrorAt) {
        if (terminalState.credentialErrorAt != null) {
            vm.requestCredential()
            root?.let(sessionManager::acknowledgeCredentialError)
        }
    }

    LaunchedEffect(state.workspace) {
        val workspace = state.workspace ?: return@LaunchedEffect
        // 一次性凭据随进程消失：先让用户输，否则终端只会打一行英文错误
        if (workspace.sshSettings()?.inlineCredential == true &&
            SshInlineCredentials.get(workspace.id) == null
        ) {
            vm.requestCredential()
            return@LaunchedEffect
        }
        sessionManager.ensureSession(workspace)
    }

    if (needsCredential) {
        val authType = state.workspace?.sshSettings()?.authType ?: SshAuthType.PASSWORD
        WorkspaceCredentialInputDialog(
            authType = authType,
            onDismiss = vm::dismissCredentialPrompt,
            onSubmit = { password, privateKey, passphrase ->
                vm.submitInlineCredential(authType, password, privateKey, passphrase)
                // 用 createTab 而不是 ensureSession：失败的旧标签还占着位，ensureSession 不会重建
                state.workspace?.let { sessionManager.createTab(it) }
            },
        )
    }

    RikkahubTheme(colorMode = ColorMode.DARK) {
        Scaffold { innerPadding ->
            WorkspaceTerminalContent(
                workspace = state.workspace,
                state = terminalState,
                contentPadding = innerPadding,
                onCreateTab = { state.workspace?.let { sessionManager.createTab(it) } },
                onShowBackgroundTasks = { showBackgroundTasks = true },
                onSelectTab = { tabId ->
                    root?.let { sessionManager.selectTab(it, tabId) }
                },
                onCloseTab = { tabId ->
                    pendingCloseTabId = tabId
                },
                // 已退出的会话直接重开：关掉已结束的标签再建一个新会话，不用先关标签
                // （还要再过一次确认弹窗）、再新建。
                onRestartTab = { tabId ->
                    root?.let { sessionManager.closeTab(it, tabId) }
                    state.workspace?.let { sessionManager.createTab(it) }
                },
                // 未装 rootfs 时的安装入口在详情页：回详情页找安装入口。
                onGoInstall = { navController.popBackStack() },
            )
        }

        val pendingCloseTab = terminalState.tabs.firstOrNull { it.id == pendingCloseTabId }
        if (pendingCloseTab != null) {
            AlertDialog(
                onDismissRequest = { pendingCloseTabId = null },
                title = {
                    Text(
                        stringResource(
                            R.string.workspace_terminal_close_confirm_title,
                            pendingCloseTab.number,
                        ),
                    )
                },
                text = {
                    Text(stringResource(R.string.workspace_terminal_close_confirm_message))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            root?.let { sessionManager.closeTab(it, pendingCloseTab.id) }
                            pendingCloseTabId = null
                        },
                    ) {
                        Text(stringResource(R.string.workspace_terminal_close))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingCloseTabId = null }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                },
            )
        }
        if (showBackgroundTasks) {
            WorkspaceBackgroundTasksSheet(
                workspaceId = id,
                onDismiss = { showBackgroundTasks = false },
            )
        }
    }
}

/**
 * 页签标题：工作区名 + “终端”，多页签时序号放最前面。
 *
 * 序号放前面是为截断服务的：顶栏一排按钮挤占后页签只剩约 130dp，标题一定会被
 * 截；序号在末尾时末尾省略会先把序号切掉，两个页签看起来一模一样，
 * 序号在前面时末尾省略只切掉相同的“终端”二字，序号与工作区名都留得住。
 * 工作区名未加载时回落到 shell 标题或“终端 N”（序号已在回落文案里）。
 */
internal fun workspaceTerminalTabTitle(
    workspaceName: String?,
    shellTitle: String?,
    tabNumber: Int,
    terminalWord: String,
    fallbackDescription: String,
): String {
    val name = workspaceName?.takeIf { it.isNotBlank() }
    if (name != null) {
        return if (tabNumber > 1) "$tabNumber · $name $terminalWord" else "$name $terminalWord"
    }
    return shellTitle?.takeIf { it.isNotBlank() } ?: fallbackDescription
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun WorkspaceTerminalContent(
    workspace: WorkspaceEntity?,
    state: WorkspaceTerminalTabsState,
    contentPadding: PaddingValues,
    onCreateTab: () -> Unit,
    onShowBackgroundTasks: () -> Unit,
    onSelectTab: (Long) -> Unit,
    onCloseTab: (Long) -> Unit,
    onRestartTab: (Long) -> Unit,
    onGoInstall: () -> Unit,
) {
    val root = workspace?.root
    val workspaceName = workspace?.name
    val workspaceRepository: WorkspaceRepository = koinInject()
    val vaultRepo: CredentialVaultRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val settings = LocalSettings.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    // 离开终端页就收键盘：键盘是 TerminalView 直调 IMM 弹起的
    //（WorkspaceTerminalSession.kt:346 focusAndShowKeyboard），导航不会自己收；
    // 目标页（快捷命令/自定义键管理页、设置页）都不消费 IME inset，键盘留着会
    // 盖住底部 FAB 与列表末行。两行都要：clearFocus 管 Compose 侧的查找输入框，
    // hide 管 TerminalView 的焦点（ChatPage.kt:131-132 同款双保险）。
    // 返回键/系统返回同样走 onDispose，比逐个导航点更兜底；导航点那次是立即收，
    // 不等转场跑完才落下。
    fun hideTerminalKeyboard() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }
    DisposableEffect(Unit) {
        onDispose { hideTerminalKeyboard() }
    }
    // 部署公钥：只走「已连接的终端」这条路（与 SSH 主机终端同口径）：命令写进当前页签的
    // shell，写入结果由终端直接回显；不需要「用哪把凭据登录」这个前置条件。
    var showDeploySheet by remember(workspace?.id) { mutableStateOf(false) }
    var sshKeyEntries by remember(workspace?.id) { mutableStateOf<List<VaultCredentialEntity>>(emptyList()) }
    LaunchedEffect(workspace?.id) {
        sshKeyEntries =
            runCatching { vaultRepo.getAll() }.getOrDefault(emptyList())
                .filter { it.publicKey.trim().let { pk -> listOf("ssh-", "ecdsa-", "sk-").any(pk::startsWith) } }
    }
    // 字号覆盖：即时反馈用 override（内存值，连点不卡），同时写回设置持久化——
    // 之前只存 override，离开页面就丢，跟设置页「终端字号」滑块互不同步。
    // 字号是页级观感不是会话属性，切页签不换字号。范围与 SSH 侧对齐到 7-24sp。
    var textSizeSpOverride by remember(workspace?.id) { mutableStateOf<Int?>(null) }
    val effectiveTextSizeSp = (textSizeSpOverride ?: settings.displaySetting.terminalTextSize).coerceIn(7, 24)

    fun adjustTerminalTextSize(delta: Int) {
        val next = (effectiveTextSizeSp + delta).coerceIn(7, 24)
        if (next == effectiveTextSizeSp) return
        textSizeSpOverride = next
        scope.launch {
            settingsStore.update { current ->
                current.copy(displaySetting = current.displaySetting.copy(terminalTextSize = next))
            }
        }
    }
    // 远端是否 Windows：与仓库层建连用同一条决议链（工作区显式 > 已保存主机 >
    // 探针缓存 > 全局默认），快捷命令栏与后端实际连的平台一致；本机 proot 一律 Linux。
    // null 表示尚未判定（AUTO 全落空），栏回退到 POSIX 套并给手动切换。
    var isWindowsRemote by remember(workspace?.id) { mutableStateOf<Boolean?>(null) }
    // 平台未判定时用户在页内手动选一次：快捷命令栏按手动值走（与 SSH 主机终端同口径）。
    var platformOverride by remember(workspace?.id) { mutableStateOf<Boolean?>(null) }
    val isWindowsEffective = platformOverride ?: isWindowsRemote
    LaunchedEffect(workspace?.id) {
        val current = workspace ?: return@LaunchedEffect
        isWindowsRemote = if (!current.isSsh()) {
            false
        } else {
            val sshSettings = current.sshSettings() ?: return@LaunchedEffect
            terminalPlatformFlag(
                workspaceRepository.resolveSshPlatform(
                    sshSettings.host,
                    sshSettings.port,
                    sshSettings.platform,
                    sshSettings.username,
                ),
            )
        }
    }
    // 当前连接生效的快捷命令：专属套 > 全局默认 > 系统预设；切页签不换工作区，
    // 同一工作区的各页签共用同一套。
    val effectiveQuickCommands =
        effectiveTerminalQuickCommands(
            workspaceId = workspace?.id.orEmpty(),
            byWorkspace = settings.terminalQuickCommandsByWorkspace,
            globalDefault = settings.terminalQuickCommandsDefault,
            isWindows = isWindowsEffective,
        )
    val selectedIndex =
        state.tabs
            .indexOfFirst { it.id == state.selectedTabId }
            .takeIf { it >= 0 }
            ?: 0
    val selectedTab = state.tabs.getOrNull(selectedIndex)

    // 查找输出：状态按页签记，换页签清空；匹配行号是回滚区的绝对行号（负数），
    // 查一次读一遍回滚记录（上限 2000 行），输入变化与上下翻时重算。
    var searchVisible by remember(state.selectedTabId) { mutableStateOf(false) }
    var searchQuery by remember(state.selectedTabId) { mutableStateOf("") }
    var searchMatches by remember(state.selectedTabId) { mutableStateOf<List<Int>>(emptyList()) }
    var searchIndex by remember(state.selectedTabId) { mutableStateOf(0) }

    // 同步扫全量回滚（上限 2000 行）是有意的：只在输入变化和翻页时跑，一次在毫秒级；
    // 改成异步反而要处理"结果回来时页签/查询已经变了"的乱序。真要优化也是先加防抖，
    // 别单独把它挪到 IO 线程。
    fun refreshSearchMatches() {
        val tab = selectedTab ?: return
        searchMatches = findTerminalMatches(tab.session, searchQuery)
        searchIndex = 0
        searchMatches.firstOrNull()?.let { jumpToTerminalMatch(tab.client.terminalView, tab.session, it) }
    }

    fun stepSearchMatch(step: Int) {
        val tab = selectedTab ?: return
        // 翻页前重算一次：输出一直在涨，旧的匹配表会过期。
        searchMatches = findTerminalMatches(tab.session, searchQuery)
        if (searchMatches.isEmpty()) return
        searchIndex = stepSearchIndex(searchIndex, step, searchMatches.size)
        jumpToTerminalMatch(tab.client.terminalView, tab.session, searchMatches[searchIndex])
    }

    // 外层不用黑色：终端卡片是黑色圆角，底色必须是主题 surface 卡片边缘才看得出来
    //（与 SSH 主机终端同口径）。
    Surface(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .consumeWindowInsets(contentPadding)
                // Resize to the final IME height at animation start so the toolbar moves immediately
                // and terminal rows stay stable instead of sending a SIGWINCH for every frame.
                .windowInsetsPadding(WindowInsets.imeAnimationTarget),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton()
                // 工作区名不再单独占一格：直接写进页签标题（第一签"<工作区名> 终端"，多签加序号）。
                Box(modifier = Modifier.weight(1f)) {
                    if (selectedTab != null) {
                        SecondaryScrollableTabRow(
                            selectedTabIndex = selectedIndex,
                            modifier = Modifier.fillMaxWidth(),
                            edgePadding = 4.dp,
                            minTabWidth = 96.dp,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            divider = {},
                            // 去掉选中页签下那条长指示线：选中态靠图标主色区分即可。
                            indicator = {},
                        ) {
                            state.tabs.forEach { tab ->
                                val tabDescription =
                                    stringResource(
                                        R.string.workspace_terminal_tab,
                                        tab.number,
                                    )
                                // 页签标题显示工作区名：第一签"<工作区名> 终端"，多签序号放前面
                                //（"2 · <工作区名> 终端"，见 workspaceTerminalTabTitle）；
                                // 工作区名未加载时回落到 shell 标题或"终端 N"。
                                val tabTitle = workspaceTerminalTabTitle(
                                    workspaceName = workspaceName,
                                    shellTitle = tab.title,
                                    tabNumber = tab.number,
                                    terminalWord = stringResource(R.string.workspace_terminal_title),
                                    fallbackDescription = tabDescription,
                                )
                                val isSelected = selectedTab.id == tab.id
                                Tab(
                                    selected = isSelected,
                                    onClick = { onSelectTab(tab.id) },
                                    modifier =
                                        Modifier
                                            .height(52.dp)
                                            // 页签最宽 132dp：顶栏一排按钮（返回/时钟/查找/部署/A-/A+/新建）
                                            // 挤占后页签只剩约 130dp，220dp 的页签会被可滚动页签行居中裁掉
                                            // 两头（图标与关闭按钮一起没，连标题自己的省略都来不及生效）。
                                            // 132dp 内标题用末尾省略截断，图标与关闭按钮始终可见。
                                            .widthIn(min = 96.dp, max = 132.dp)
                                            .semantics {
                                                contentDescription = tabTitle
                                            },
                                ) {
                                    Row(
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(start = 8.dp, end = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ComputerTerminal01,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                            tint =
                                                if (isSelected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.onSurfaceVariant
                                                },
                                        )
                                        // 不使用无限循环的 basicMarquee：它不仅把 "root@localhost:/workspace"
                                        // 截成 "rkspace   root@local" 影响辨识，还会在终端打开期间持续产生 60fps UI 重绘。
                                        // 末尾省略：序号与工作区名在前（见 workspaceTerminalTabTitle），
                                        // 切掉的只是各页签都相同的“终端”二字。
                                        Text(
                                            text = tabTitle,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                                            fontFamily = FontFamily.Monospace,
                                        )
                                        val closeDescription =
                                            stringResource(
                                                R.string.workspace_terminal_close_tab,
                                                tab.number,
                                            )
                                        IconButton(
                                            onClick = { onCloseTab(tab.id) },
                                            modifier =
                                                Modifier
                                                    .size(28.dp)
                                                    .semantics {
                                                        contentDescription = closeDescription
                                                    },
                                        ) {
                                            Icon(
                                                imageVector = HugeIcons.Cancel01,
                                                contentDescription = null,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val newTabDescription = stringResource(R.string.workspace_terminal_new_tab)
                // 后台任务入口：本地与远程同一张表（仓库层按类型分流），放查找与新建标签旁边。
                val backgroundTasksDescription = stringResource(R.string.workspace_background_tasks_title)
                IconButton(
                    onClick = onShowBackgroundTasks,
                    enabled = root != null,
                    modifier =
                        Modifier
                            .size(40.dp)
                            .semantics { contentDescription = backgroundTasksDescription },
                ) {
                    Icon(
                        imageVector = HugeIcons.Clock02,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
                // 查找输出开关：只在有页签时可用。
                val searchHint = stringResource(R.string.workspace_terminal_search_hint)
                IconButton(
                    onClick = { searchVisible = !searchVisible },
                    enabled = selectedTab != null,
                    modifier =
                        Modifier
                            .size(40.dp)
                            .semantics { contentDescription = searchHint },
                ) {
                    Icon(
                        imageVector = HugeIcons.Search01,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (searchVisible) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
                // 部署公钥：仅远程 SSH 工作区、且当前页签会话未退出时显示（本机 proot 无远端可部署）。
                val deployDescription = stringResource(R.string.setting_ssh_deploy_button)
                if (workspace?.isSsh() == true && selectedTab != null && !selectedTab.finished) {
                    IconButton(
                        onClick = { showDeploySheet = true },
                        modifier =
                            Modifier
                                .size(40.dp)
                                .semantics { contentDescription = deployDescription },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Key01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                // 字号 A-/A+：与 SSH 主机终端同口径（步进 2，范围 7-24，到限禁用）；整页共用。
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier =
                                Modifier
                                    .clickable(enabled = effectiveTextSizeSp > 7) {
                                        adjustTerminalTextSize(-2)
                                    }
                                    // 字号钮横向内边距 10dp→6dp：给页签行多留 16dp，标题少截一点；
                                    // 与 SSH 主机终端的字号钮同尺寸。
                                    .padding(horizontal = 6.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "A-",
                                style = MaterialTheme.typography.labelLarge,
                                color =
                                    if (effectiveTextSizeSp > 7) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                    },
                            )
                        }
                        Box(
                            modifier =
                                Modifier
                                    .width(1.dp)
                                    .height(14.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant),
                        )
                        Box(
                            modifier =
                                Modifier
                                    .clickable(enabled = effectiveTextSizeSp < 24) {
                                        adjustTerminalTextSize(2)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "A+",
                                style = MaterialTheme.typography.labelLarge,
                                color =
                                    if (effectiveTextSizeSp < 24) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                                    },
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onCreateTab,
                    // 未装 rootfs 时新建标签是静默失败（createTab 里准备失败就直接回 NotInstalled），
                    // 这里直接禁用，原因由下方的未安装态 + 安装入口说明。
                    // `root != null` 看着像会禁掉 SSH 工作区，其实不会：WorkspaceEntity.root 是非空
                    // String，这里只防工作区还没加载完；SSH 工作区在 createTab 里靠
                    // capabilities().rootfs == false 跳过 rootfs 准备，与这个判断无关，别按"修 SSH 建不了页签"
                    // 的理由把它删掉。
                    enabled = root != null && !state.isCreating &&
                        state.readiness != WorkspaceTerminalReadiness.NotInstalled,
                    modifier =
                        Modifier
                            .size(40.dp)
                            .semantics { contentDescription = newTabDescription },
                ) {
                    Icon(
                        imageVector = HugeIcons.Add01,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            // 查找栏：输入即搜，上下翻在匹配间跳转（循环），关掉即清空。
            if (searchVisible && selectedTab != null) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { newQuery ->
                            searchQuery = newQuery
                            refreshSearchMatches()
                        },
                        placeholder = { Text(stringResource(R.string.workspace_terminal_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    if (searchQuery.isNotBlank()) {
                        Text(
                            text = if (searchMatches.isEmpty()) {
                                "0/0"
                            } else {
                                "${searchIndex + 1}/${searchMatches.size}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = { stepSearchMatch(-1) },
                        enabled = searchMatches.isNotEmpty(),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowUp01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = { stepSearchMatch(1) },
                        enabled = searchMatches.isNotEmpty(),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.ArrowDown01,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = {
                            searchVisible = false
                            searchQuery = ""
                            searchMatches = emptyList()
                        },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (selectedTab != null) {
                WorkspaceTerminalTabContent(
                    tab = selectedTab,
                    workspaceId = workspace?.id,
                    textSizeSp = effectiveTextSizeSp,
                    quickCommands = effectiveQuickCommands,
                    customKeys = LocalSettings.current.terminalCustomKeys,
                    isWindowsRemote = isWindowsRemote,
                    platformOverride = platformOverride,
                    onPlatformOverride = { platformOverride = it },
                    onManageQuickCommands = {
                        hideTerminalKeyboard()
                        val workspaceId = workspace?.id ?: return@WorkspaceTerminalTabContent
                        navController.navigate(
                            Screen.TerminalQuickCommands(
                                workspaceId = workspaceId,
                                isWindows = isWindowsEffective,
                            ),
                        )
                    },
                    onManageCustomKeys = {
                        hideTerminalKeyboard()
                        navController.navigate(Screen.TerminalCustomKeys)
                    },
                    onRestart = { onRestartTab(selectedTab.id) },
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                )
            } else {
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(
                            text =
                                when {
                                    state.errorMessage != null -> state.errorMessage
                                    root == null || state.isCreating || state.readiness == WorkspaceTerminalReadiness.Loading -> {
                                        stringResource(R.string.workspace_terminal_loading)
                                    }

                                    state.readiness == WorkspaceTerminalReadiness.NotInstalled -> {
                                        stringResource(R.string.workspace_terminal_not_installed)
                                    }

                                    else -> stringResource(R.string.workspace_terminal_no_tabs)
                                },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f),
                        )
                        // 未装 rootfs 时给明确的安装入口，不要只有一句话。
                        if (state.readiness == WorkspaceTerminalReadiness.NotInstalled) {
                            TextButton(onClick = onGoInstall) {
                                Text(stringResource(R.string.workspace_detail_install_rootfs))
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDeploySheet) {
        // 只走「已连接的终端」这条路：命令写进当前页签的 shell，写入结果由终端直接回显。
        // Vault 为空时 picker 只显示 0 / 0，不崩不白屏；点选瞬间再守一次 finished，
        // 防状态翻转的瞬间把命令写进刚退出的会话。
        VaultCredentialPickerDialog(
            entries = sshKeyEntries,
            onPick = { entry ->
                showDeploySheet = false
                val pub = entry.publicKey.trim()
                if (pub.isNotEmpty()) {
                    val tab = selectedTab
                    if (tab != null && !tab.finished) {
                        tab.session.writeText(deployCommandFor(pub, isWindowsEffective == true) + "\n")
                    }
                }
            },
            // 直接粘贴公钥：与凭证库路径同一机制（命令写进当前页签直接执行），
            // 会话守卫与上面一致；公钥已在对话框里校验过，这里不再重复校验。
            onPickCustomPublicKey = { pub ->
                showDeploySheet = false
                val tab = selectedTab
                if (tab != null && !tab.finished) {
                    tab.session.writeText(deployCommandFor(pub, isWindowsEffective == true) + "\n")
                }
            },
            onDismiss = { showDeploySheet = false },
            initialTypeFilter = "ssh-key",
            titleRes = R.string.setting_ssh_pick_deploy_public_key,
        )
    }
}

@Composable
private fun WorkspaceTerminalTabContent(
    tab: WorkspaceTerminalTab,
    workspaceId: String?,
    textSizeSp: Int,
    quickCommands: List<TerminalQuickCommand>,
    customKeys: List<TerminalCustomKey>,
    isWindowsRemote: Boolean?,
    platformOverride: Boolean?,
    onPlatformOverride: (Boolean) -> Unit,
    onManageQuickCommands: () -> Unit,
    onManageCustomKeys: () -> Unit,
    onRestart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val terminalTextSizePx = with(LocalDensity.current) {
        textSizeSp.sp.roundToPx()
    }
    // 终端字体独立于聊天字体：选中条目可用就用它，否则回退内置等宽（与 SSH 主机终端同口径）。
    // 字体只在会话挂载时应用：设置里改字体后，已打开的页签下次重开才换字体；字号改动立即生效。
    val terminalFontSetting = LocalSettings.current.displaySetting
    val activeTerminalFontPath =
        terminalFontSetting.terminalFonts
            .firstOrNull { it.id == terminalFontSetting.activeTerminalFontId }
            ?.relativePath
    val terminalTypeface =
        remember(context, activeTerminalFontPath) {
            activeTerminalFontPath
                ?.takeIf { it.isNotBlank() }
                ?.let { rel ->
                    runCatching { Typeface.createFromFile(File(context.filesDir, rel)) }.getOrNull()
                }
                ?: ResourcesCompat.getFont(context, R.font.jetbrains_mono)
                ?: Typeface.MONOSPACE
        }
    val workspaceRepository: WorkspaceRepository = koinInject()
    val scope = rememberCoroutineScope()
    // NodeCheck 脚本传输中标志：仓库写入接口没有字节级进度回调，这里只显示
    // 传输中状态（SSH 主机终端走 SFTP 通道、有百分比）。
    var nodeCheckTransferring by remember(tab.id) { mutableStateOf(false) }
    var controlDown by remember(tab.id) { mutableStateOf(false) }
    // 上次已应用到 terminalView 的字号（px）：字号是可变状态而非会话初始化参数，
    // 设置变化时即应用，不必等会话切换。
    var lastAppliedTextSizePx by remember(tab.id) { mutableStateOf(-1) }
    var altDown by remember(tab.id) { mutableStateOf(false) }
    var shiftDown by remember(tab.id) { mutableStateOf(false) }
    val viewClient =
        remember(tab.id) {
            WorkspaceTerminalViewClient(context)
        }
    viewClient.controlDown = controlDown
    viewClient.altDown = altDown
    viewClient.shiftDown = shiftDown

    DisposableEffect(tab.id, viewClient) {
        onDispose {
            if (tab.client.terminalView === viewClient.terminalView) {
                tab.client.terminalView = null
            }
            viewClient.terminalView = null
        }
    }

    // 与 SSH 主机终端同口径：外 16dp、内 12dp，终端套 20dp 圆角黑色卡片。
    Column(
        modifier =
            modifier
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
            shape = RoundedCornerShape(20.dp),
            color = Color.Black,
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(14.dp),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { viewContext ->
                        TerminalView(viewContext, null).apply {
                            isFocusable = true
                            isFocusableInTouchMode = true
                            setTextSize(terminalTextSizePx)
                            setTypeface(terminalTypeface)
                            setTerminalViewClient(viewClient)
                            attachSession(tab.session)
                            tab.client.terminalView = this
                            viewClient.terminalView = this
                            post {
                                viewClient.focusAndShowKeyboard()
                            }
                        }
                    },
                    update = { terminalView ->
                        tab.client.terminalView = terminalView
                        viewClient.terminalView = terminalView
                        if (terminalView.currentSession !== tab.session) {
                            terminalView.setTypeface(terminalTypeface)
                            terminalView.setTerminalViewClient(viewClient)
                            terminalView.attachSession(tab.session)
                            terminalView.onScreenUpdated()
                        }
                        if (lastAppliedTextSizePx != terminalTextSizePx) {
                            terminalView.setTextSize(terminalTextSizePx)
                            lastAppliedTextSizePx = terminalTextSizePx
                            terminalView.onScreenUpdated()
                        }
                    },
                )
                if (tab.finished) {
                    // 已退出的会话给「重新打开」入口：之前要先关标签（还要再过一次确认弹窗）、
                    // 再新建，点两轮才能重开。
                    WorkspaceTerminalExitRow(onReopen = onRestart)
                }
            }
        }
        if (!tab.finished) {
            // 平台行常驻：自动探测判定后仍可手动覆盖（只影响本页快捷命令与
            // NodeCheck 选套，不改工作区设置）；未判定时文案明说。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        if ((platformOverride ?: isWindowsRemote) == null) {
                            R.string.ssh_terminal_platform_unknown
                        } else {
                            R.string.ssh_terminal_platform_label
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                FilterChip(
                    selected = (platformOverride ?: isWindowsRemote) == false,
                    onClick = { onPlatformOverride(false) },
                    label = { Text(stringResource(R.string.setting_ssh_platform_linux)) },
                )
                FilterChip(
                    selected = (platformOverride ?: isWindowsRemote) == true,
                    onClick = { onPlatformOverride(true) },
                    label = { Text(stringResource(R.string.setting_ssh_platform_windows)) },
                )
            }
            // 快捷命令是往当前页签的会话里发文本（带回车），不再按条执行：交互问答
            // 与全屏程序都能继续用。命令原样发送，不转义、不拆分。
            // 会话已退出时整栏不显示，点不到已死的会话；点击里仍守一次 finished，
            // 防状态翻转的瞬间把命令写进刚退出的会话。
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // NodeCheck 按平台选内嵌脚本：Windows 跑 ps1，Linux/未判定跑 sh。
                // 脚本经仓库文件接口静默落到环境内家目录下 .yao/nodecheck（内容哈希命名，
                // 同版本已测过直接命中、不重复传输），终端里只发短运行命令，
                // 不再整段 base64 刷屏；Windows 整段命令超 cmd 上限会卡住。
                AssistChip(
                    enabled = !nodeCheckTransferring,
                    onClick = {
                        if (!tab.finished && !nodeCheckTransferring) {
                            val isWindows = platformOverride ?: isWindowsRemote
                            val scriptBytes = runCatching {
                                context.assets.open(nodeCheckAssetForPlatform(isWindows))
                                    .use { it.readBytes() }
                            }.getOrNull()
                            if (scriptBytes == null) {
                                Toast.makeText(
                                    context,
                                    R.string.terminal_quick_command_nodecheck_failed,
                                    Toast.LENGTH_SHORT,
                                ).show()
                                return@AssistChip
                            }
                            nodeCheckTransferring = true
                            scope.launch {
                                fun handleDeployFailure(e: Throwable) {
                                    if (isWindows == true) {
                                        // Windows 没有可用的终端直传兜底（命令超长会卡住），
                                        // 失败明示原因，不把整段脚本塞进终端。
                                        Toast.makeText(
                                            context,
                                            resources.getString(
                                                R.string.terminal_quick_command_nodecheck_transfer_failed,
                                                e.message ?: e.javaClass.simpleName,
                                            ),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else if (tab.finished) {
                                        Toast.makeText(
                                            context,
                                            R.string.terminal_quick_command_nodecheck_terminal_closed,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else {
                                        Toast.makeText(
                                            context,
                                            R.string.terminal_quick_command_nodecheck_transfer_fallback,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                        tab.session.writeText(
                                            nodeCheckShellCommand(scriptBytes) + "\n",
                                        )
                                    }
                                }
                                try {
                                    val deployResult = withContext(Dispatchers.IO) {
                                        val id = workspaceId
                                            ?: throw IllegalStateException("workspace not loaded")
                                        // 家目录单独目录（~/.yao/nodecheck，Windows 为
                                        // AppData/Local/Yao/nodecheck），不放 /tmp 防清理后重传；
                                        // 绝对路径接口需要先探环境内的家目录。
                                        val homeResult = workspaceRepository.executeCommand(
                                            id = id,
                                            command = if (isWindows == true) {
                                                "Write-Output \$env:USERPROFILE"
                                            } else {
                                                "printf %s \"\$HOME\""
                                            },
                                            timeoutMillis = 15_000,
                                        )
                                        val home = homeResult.stdout.trim()
                                            .replace('\\', '/').trimEnd('/')
                                        val homeValid = homeResult.exitCode == 0 &&
                                            '\n' !in home && '\r' !in home &&
                                            (home.startsWith("/") ||
                                                Regex("^[A-Za-z]:/").containsMatchIn(home))
                                        if (!homeValid) {
                                            throw java.io.IOException(
                                                "could not resolve home directory",
                                            )
                                        }
                                        val cacheDir =
                                            home + "/" + nodeCheckCacheDirRelative(isWindows)
                                        val cachePath = cacheDir + "/" +
                                            nodeCheckCacheFileName(scriptBytes, isWindows)
                                        val cachedSize = try {
                                            workspaceRepository.absoluteFileSize(id, cachePath)
                                        } catch (e: IllegalArgumentException) {
                                            // 缓存文件不存在即未命中，走下面的传输。
                                            me.rerere.rikkahub.data.log.AppLog.w(
                                                "WorkspaceTerm",
                                                "nodecheck cache probe miss: ${e.message}",
                                            )
                                            null
                                        } catch (e: java.io.IOException) {
                                            me.rerere.rikkahub.data.log.AppLog.w(
                                                "WorkspaceTerm",
                                                "nodecheck cache probe failed: ${e.message}",
                                            )
                                            null
                                        }
                                        // 同名同大小不算命中：读回内容逐字节一致才
                                        // 用缓存，内容被改动或读回失败都重新传输覆盖。
                                        val cacheContentMatches = try {
                                            if (cachedSize != scriptBytes.size.toLong()) {
                                                false
                                            } else {
                                                val sink =
                                                    BoundedByteSink(scriptBytes.size + 1)
                                                workspaceRepository.exportAbsoluteFile(
                                                    id,
                                                    cachePath,
                                                    sink,
                                                )
                                                !sink.overflowed &&
                                                    nodeCheckCacheContentMatches(
                                                        scriptBytes,
                                                        sink.toByteArray(),
                                                    )
                                            }
                                        } catch (e: kotlinx.coroutines.CancellationException) {
                                            throw e
                                        } catch (e: java.io.IOException) {
                                            me.rerere.rikkahub.data.log.AppLog.w(
                                                "WorkspaceTerm",
                                                "nodecheck cache verify failed: ${e.message}",
                                            )
                                            false
                                        } catch (e: IllegalArgumentException) {
                                            me.rerere.rikkahub.data.log.AppLog.w(
                                                "WorkspaceTerm",
                                                "nodecheck cache verify failed: ${e.message}",
                                            )
                                            false
                                        }
                                        if (cacheContentMatches) {
                                            cachePath to true
                                        } else {
                                            workspaceRepository.createAbsoluteFolder(
                                                id,
                                                cacheDir,
                                            )
                                            workspaceRepository.writeAbsoluteBytes(
                                                id = id,
                                                path = cachePath,
                                                bytes = scriptBytes,
                                                overwrite = true,
                                                mode = if (isWindows == true) null else "600",
                                            )
                                            cachePath to false
                                        }
                                    }
                                    val (cachePath, fromCache) = deployResult
                                    if (tab.finished) {
                                        // 传输期间终端已退出：明示，不静默丢弃。
                                        Toast.makeText(
                                            context,
                                            R.string.terminal_quick_command_nodecheck_terminal_closed,
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } else {
                                        if (fromCache) {
                                            Toast.makeText(
                                                context,
                                                R.string.terminal_quick_command_nodecheck_cached,
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                        tab.session.writeText(
                                            nodeCheckRunCommand(cachePath, isWindows) + "\n",
                                        )
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: java.io.IOException) {
                                    handleDeployFailure(e)
                                } catch (e: IllegalStateException) {
                                    handleDeployFailure(e)
                                } catch (e: IllegalArgumentException) {
                                    handleDeployFailure(e)
                                } finally {
                                    nodeCheckTransferring = false
                                }
                            }
                        }
                    },
                    label = {
                        Text(
                            text = stringResource(
                                if (nodeCheckTransferring) {
                                    R.string.terminal_quick_command_nodecheck_transferring_plain
                                } else {
                                    R.string.terminal_quick_command_nodecheck
                                },
                            ),
                            fontFamily = JetbrainsMono,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
                quickCommands.forEach { preset ->
                    AssistChip(
                        onClick = {
                            if (!tab.finished) {
                                val resolved = resolveQuickCommandText(
                                    preset.command,
                                    java.io.File(context.filesDir, "quick-scripts"),
                                )
                                me.rerere.rikkahub.data.files.QuickCommandHistoryStore(
                                    java.io.File(context.filesDir, "quick-scripts"),
                                ).append(
                                    me.rerere.rikkahub.data.files.QuickCommandHistoryEntry(
                                        host = "workspace",
                                        label = preset.label,
                                        scriptId = quickScriptId(preset.command),
                                        time = System.currentTimeMillis(),
                                        result = if (resolved != null) "sent" else "load_failed",
                                    ),
                                )
                                if (resolved != null) {
                                    tab.session.writeText(resolved + "\n")
                                } else {
                                    Toast.makeText(
                                        context,
                                        R.string.terminal_quick_command_nodecheck_failed,
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                        },
                        label = {
                            Text(
                                text = preset.label,
                                fontFamily = JetbrainsMono,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
                val manageDescription = stringResource(R.string.terminal_quick_commands_title)
                AssistChip(
                    onClick = onManageQuickCommands,
                    label = { Text("+") },
                    modifier =
                        Modifier.semantics {
                            contentDescription = manageDescription
                        },
                )
            }
            // NodeCheck 传输中状态：仓库写入没有字节级进度，用不定进度条加
            // 文案明示正在传，传完自动消失；命中缓存时只闪一下。
            if (nodeCheckTransferring) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LinearProgressIndicator(modifier = Modifier.weight(1f))
                    Text(
                        text = stringResource(
                            R.string.terminal_quick_command_nodecheck_transferring_plain,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        TerminalExtraKeysBar(
            controlDown = controlDown,
            altDown = altDown,
            shiftDown = shiftDown,
            onControlToggle = { controlDown = !controlDown },
            onAltToggle = { altDown = !altDown },
            onShiftToggle = { shiftDown = !shiftDown },
            // 这里不判 tab.finished：会话退出后 TerminalSession.write 会在 !isRunning() 时直接
            // return（TerminalSession.java:223），写不进死会话也不抛异常。上面快捷命令条要判，
            // 是因为它拼了 "\n" 会显得像"执行了但没反应"，不是防崩溃。
            onSendText = { tab.session.writeText(it) },
            customKeys = customKeys,
            onManageCustomKeys = onManageCustomKeys,
            // 键栏页码按页签记：切走再回来恢复该页签的页码。
            tabId = tab.id,
            modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerLow),
        )
    }
}
