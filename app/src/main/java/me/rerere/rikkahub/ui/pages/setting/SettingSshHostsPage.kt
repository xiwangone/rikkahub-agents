package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.SshTestConnectionResult
import me.rerere.rikkahub.data.ai.tools.local.testSshHostConnection
import me.rerere.rikkahub.data.ai.tools.local.withAcpSubagentHostDeleted
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SshHostProbeMode
import me.rerere.rikkahub.data.datastore.SshHostSort
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject
import androidx.compose.material3.TopAppBar
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * SSH 主机管理页（Material 3 Expressive 分组卡片样式）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingSshHostsPage() {
    val sshHostRepository: SshHostRepository = koinInject()
    val settingsStore: SettingsStore = koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val vaultRepo: me.rerere.rikkahub.data.vault.CredentialVaultRepository = koinInject()
    val navController = LocalNavController.current
    val appContext = LocalContext.current
    val scope = rememberCoroutineScope()
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    // Format strings resolved configuration-aware at composition time; the
    // dynamic argument is substituted at the call site so the message stays current.
    val loadFailedFormat = stringResource(R.string.setting_ssh_hosts_load_failed)
    val saveFailedFormat = stringResource(R.string.ssh_hosts_save_failed)
    val hostDeletedFormat = stringResource(R.string.setting_ssh_host_deleted)
    val hostDeletedWithRefsFormat = stringResource(R.string.setting_ssh_host_deleted_with_refs_cleaned)
    val hostNotFoundFormat = stringResource(R.string.setting_ssh_host_not_found)
    val deleteFailedFormat = stringResource(R.string.setting_ssh_host_delete_failed)
    val testOkFormat = stringResource(R.string.setting_ssh_host_test_ok)
    val testFailedFormat = stringResource(R.string.setting_ssh_host_test_failed)
    val lastConnectedFormat = stringResource(R.string.setting_ssh_host_last_connected)
    val lastFailedFormat = stringResource(R.string.setting_ssh_host_last_failed)
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    var hosts by remember { mutableStateOf<List<SshHostEntity>>(emptyList()) }
    var editing by remember { mutableStateOf<SshHostEntity?>(null) }
    var showEdit by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<SshHostEntity?>(null) }
    // 连接地址选择：主机配了备用地址时先选走哪条路（自动切换或单独某个地址）。
    var connectTarget by remember { mutableStateOf<SshHostEntity?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    // 正在测连通性的主机名（一次只测一台，测完才允许再点，避免并发握手互相干扰）。
    var testingHost by remember { mutableStateOf<String?>(null) }

    // 列表排序（偏好持久化在 settings.sshHostSort）：最近连接在先时从未连过的排最后，
    // 再按标题排；按标题时忽略大小写；按创建时间时新的在先。
    val sortedHosts = remember(hosts, settings.sshHostSort) {
        sortSshHosts(hosts, settings.sshHostSort)
    }

    LaunchedEffect(Unit) {
        runCatching {
            sshHostRepository.getAll()
        }.onSuccess { list ->
            AppLog.d("SshHostsPage", "加载主机列表: ${list.size} 个 ${list.map { it.name }}")
            hosts = list
            loadError = null
        }.onFailure { e ->
            AppLog.w("SshHostsPage", "加载主机列表失败: ${e.message}")
            loadError = e.message ?: e.javaClass.simpleName
            toaster.show(loadFailedFormat.format(loadError!!))
        }
    }

    fun reload() {
        scope.launch {
            runCatching {
                sshHostRepository.getAll()
            }.onSuccess { list ->
                AppLog.d("SshHostsPage", "刷新主机列表: ${list.size} 个")
                hosts = list
                loadError = null
            }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w("SshHostsPage", "刷新主机列表失败: ${e.message}")
                loadError = e.message ?: e.javaClass.simpleName
                toaster.show(loadFailedFormat.format(loadError!!))
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_ssh_hosts_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(
                        onClick = {
                            editing = null
                            showEdit = true
                        },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Add01,
                            contentDescription = stringResource(R.string.setting_ssh_host_add),
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            if (loadError != null) {
                item("sshLoadError") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                        ) {
                            Text(
                                text = stringResource(R.string.setting_ssh_hosts_load_failed, loadError!!),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(
                                onClick = {
                                    loadError = null
                                    reload()
                                },
                            ) {
                                Text(stringResource(R.string.common_retry))
                            }
                        }
                    }
                }
            }

            item("sshDefaultPlatform") {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                    Text(
                        text = stringResource(R.string.setting_ssh_default_platform),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SshPlatform.entries.forEachIndexed { index, platform ->
                            SegmentedButton(
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = SshPlatform.entries.size),
                                selected = settings.defaultSshPlatform == platform,
                                onClick = {
                                    scope.launch {
                                        settingsStore.update { it.copy(defaultSshPlatform = platform) }
                                    }
                                },
                            ) {
                                Text(stringResource(sshPlatformLabelRes(platform)))
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.setting_ssh_default_platform_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }

            item("sshHostProbe") {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                    Text(
                        text = stringResource(R.string.setting_ssh_host_probe),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SshHostProbeMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = SshHostProbeMode.entries.size),
                                selected = settings.sshHostProbe == mode,
                                onClick = {
                                    scope.launch {
                                        settingsStore.update { it.copy(sshHostProbe = mode) }
                                    }
                                },
                            ) {
                                Text(stringResource(sshHostProbeModeLabelRes(mode)))
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.setting_ssh_host_probe_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }

            item("sshHostSort") {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                    Text(
                        text = stringResource(R.string.setting_ssh_host_sort),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SshHostSort.entries.forEachIndexed { index, sort ->
                            SegmentedButton(
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = SshHostSort.entries.size),
                                selected = settings.sshHostSort == sort,
                                onClick = {
                                    scope.launch {
                                        settingsStore.update { it.copy(sshHostSort = sort) }
                                    }
                                },
                            ) {
                                Text(stringResource(sshHostSortLabelRes(sort)))
                            }
                        }
                    }
                }
            }

            item("sshHostsGroup") {
                // ⚠ CardGroup 内部用 `remember { CardGroupScopeImpl() }` 缓存条目列表，而该列表不是 State：
                // 列表数据（hosts）从空加载成 N 个时，LazyColumn 的 item 不保证会让 CardGroup 的 scope 重建，
                // 表现为“数据已加载（日志可见）但页面空白、新加主机也不显示”。用 key(hosts) 强制重建。
                key(sortedHosts) {
                    CardGroup(
                        title = { Text(stringResource(R.string.setting_ssh_hosts_title)) },
                    ) {
                        sortedHosts.forEach { host ->
                        item(
                            onClick = {
                                editing = host
                                showEdit = true
                            },
                            leadingContent = { CardGroupIcon(HugeIcons.ServerStack01) },
                            headlineContent = { Text(host.displayTitle()) },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.micro)) {
                                    Text(
                                        text = host.displayEndpoint(),
                                        fontFamily = FontFamily.Monospace,
                                    )
                                    val fallbackTargets = host.dialTargets().drop(1)
                                    if (fallbackTargets.isNotEmpty()) {
                                        Text(
                                            text = stringResource(
                                                R.string.setting_ssh_host_fallback_summary,
                                                fallbackTargets.joinToString(", ") { (addrHost, addrPort) ->
                                                    me.rerere.workspace.ssh.SshFallbackAddress(addrHost, addrPort)
                                                        .displayAddress(host.port)
                                                },
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontFamily = FontFamily.Monospace,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    // 上次连通状态：绿点 = 上次连通、红点 = 上次连接类失败，
                                    // 后面跟“上次连通的是哪个地址 + 什么时候”。从未连过不显示这行。
                                    if (host.lastConnectedAtMs != null) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(8.dp)
                                                    .background(
                                                        color = if (host.lastConnectionOk == true) Color(0xFF43A047) else MaterialTheme.colorScheme.error,
                                                        shape = CircleShape,
                                                    ),
                                            )
                                            Text(
                                                text = if (host.lastConnectionOk == true) {
                                                    lastConnectedFormat.format(
                                                        host.lastConnectedAddress.orEmpty(),
                                                        formatSshHostTime(host.lastConnectedAtMs),
                                                    )
                                                } else {
                                                    lastFailedFormat.format(
                                                        host.lastConnectedAddress.orEmpty(),
                                                        formatSshHostTime(host.lastConnectedAtMs),
                                                    )
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            },
                            trailingContent = {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    // 一键测连通性：不用进终端，按主地址 → 备用地址逐个握手；
                                    // 结果进 toast，连接记录随之更新（列表状态点用）。
                                    // 测连通性本身设计为返回结果不抛错；解析/落盘层漏出的异常也
                                    // 在这里兜成失败结果进 toast（取消除外，照常上抛）。
                                    IconButton(
                                        onClick = {
                                            if (testingHost != null) return@IconButton
                                            testingHost = host.name
                                            scope.launch {
                                                try {
                                                    val result = runCatching {
                                                        testSshHostConnection(appContext, sshHostRepository, vaultRepo, host)
                                                    }.getOrElse { e ->
                                                        if (e is CancellationException) throw e
                                                        SshTestConnectionResult(
                                                            ok = false,
                                                            address = host.host,
                                                            latencyMs = 0,
                                                            error = e.message ?: e.javaClass.simpleName,
                                                            tried = emptyList(),
                                                        )
                                                    }
                                                    runCatching { reload() }
                                                    if (result.ok) {
                                                        toaster.show(testOkFormat.format(result.address, result.latencyMs))
                                                    } else {
                                                        toaster.show(testFailedFormat.format(result.address, result.error.orEmpty()))
                                                    }
                                                } finally {
                                                    testingHost = null
                                                }
                                            }
                                        },
                                        enabled = testingHost == null,
                                    ) {
                                        if (testingHost == host.name) {
                                            CircularProgressIndicator(modifier = Modifier.size(18.dp))
                                        } else {
                                            Icon(
                                                imageVector = HugeIcons.Link01,
                                                contentDescription = stringResource(R.string.setting_ssh_host_test),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                    FilledTonalButton(
                                        onClick = {
                                            if (host.dialTargets().size > 1) {
                                                connectTarget = host
                                            } else {
                                                navController.navigate(Screen.SshTerminal(host.name))
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ComputerTerminal01,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            text = stringResource(R.string.setting_ssh_host_connect),
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                    }
                                    IconButton(
                                        onClick = { deleteTarget = host },
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.Delete01,
                                            contentDescription = stringResource(R.string.setting_ssh_host_delete),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            },
                        )
                    }
                    item(
                        onClick = {
                            editing = null
                            showEdit = true
                        },
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Add01,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        },
                        headlineContent = {
                            Text(
                                stringResource(R.string.setting_ssh_host_add),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        },
                    )
                }
                }
            }

            item("sshHint") {
                Text(
                    text = stringResource(R.string.setting_ssh_host_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }

    if (showEdit) {
        SshHostEditDialog(
            initial = editing,
            vaultRepo = vaultRepo,
            savedHosts = hosts,
            onOpenTerminal = { hostName ->
                showEdit = false
                val target = hosts.firstOrNull { it.name == hostName }
                if (target != null && target.dialTargets().size > 1) {
                    connectTarget = target
                } else {
                    navController.navigate(Screen.SshTerminal(hostName))
                }
            },
            onDismiss = { showEdit = false },
            onSave = { entity ->
                val previousName = editing?.name
                scope.launch {
                    runCatching {
                        // 改名时把旧名带上：仓储层 upsert 新行后删旧行，不留重复行。
                        sshHostRepository.upsert(entity, previousName = previousName)
                    }.onSuccess {
                        // ACP 所选主机名与工作区跳板引用由仓储层在改名时同步，
                        // 同步失败会从 upsert 抛错走下面的失败提示，不在这里重复同步。
                        reload()
                        showEdit = false
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.w(
                            "SshHostsPage",
                            "failed to save SSH host: name=${entity.name} err=${e.message}",
                        )
                        toaster.show(saveFailedFormat.format(e.message ?: e.javaClass.simpleName))
                    }
                }
            },
        )
    }

    connectTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { connectTarget = null },
            title = { Text(stringResource(R.string.setting_ssh_host_connect_via)) },
            text = {
                Column {
                    TextButton(
                        onClick = {
                            connectTarget = null
                            navController.navigate(Screen.SshTerminal(target.name))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.setting_ssh_host_connect_auto),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    target.dialTargets().forEachIndexed { index, (addrHost, addrPort) ->
                        val address = me.rerere.workspace.ssh.SshFallbackAddress(addrHost, addrPort)
                            .displayAddress(target.port)
                        TextButton(
                            onClick = {
                                connectTarget = null
                                navController.navigate(
                                    Screen.SshTerminal(target.name, dialAddress = address),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(
                                    if (index == 0) R.string.setting_ssh_host_connect_primary
                                    else R.string.setting_ssh_host_connect_fallback,
                                    address,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { connectTarget = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.setting_ssh_host_delete_title),
        confirmText = stringResource(R.string.common_delete),
        dismissText = stringResource(R.string.common_cancel),
        onConfirm = {
            val target = deleteTarget
            deleteTarget = null
            if (target != null) {
                scope.launch {
                    // 与 onSave 同口径：删除失败（仓储抛错）不静默跳过，报“删除失败”；
                    // 删一个不存在的名字报“未找到”，不再误报“已删除”。
                    runCatching {
                        sshHostRepository.deleteByName(target.name)
                    }.onSuccess { result ->
                        reload()
                        if (result.deleted) {
                            // Clear a stale ACP selection for the deleted
                            // host. The host is already gone, so a failed
                            // settings write is reported as a save failure,
                            // never as a failed delete.
                            runCatching {
                                settingsStore.update { s ->
                                    s.withAcpSubagentHostDeleted(target.name)
                                }
                            }.onFailure { e ->
                                if (e is CancellationException) throw e
                                AppLog.w(
                                    "SshHostsPage",
                                    "failed to clear ACP host after delete: err=${e.message}",
                                )
                                toaster.show(
                                    saveFailedFormat.format(
                                        e.message ?: e.javaClass.simpleName,
                                    ),
                                )
                            }
                        }
                        if (!result.deleted) {
                            toaster.show(hostNotFoundFormat.format(target.name))
                        } else if (result.cleanedReferences.isEmpty()) {
                            toaster.show(hostDeletedFormat.format(target.name))
                        } else {
                            // 引用被清理掉的主机配置变了，必须让用户知道（否则下次拨号
                            // 走了别的通道却不知道为什么）。
                            toaster.show(hostDeletedWithRefsFormat.format(target.name, result.cleanedReferences.size))
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        AppLog.w(
                            "SshHostsPage",
                            "failed to delete SSH host: name=${target.name} err=${e.message}",
                        )
                        toaster.show(deleteFailedFormat.format(e.message ?: e.javaClass.simpleName))
                    }
                }
            }
        },
        onDismiss = { deleteTarget = null },
    ) {
        Text(stringResource(R.string.common_delete_confirm_message, deleteTarget?.name ?: ""))
    }
}

/** 上次连接时间格式化（`MM-dd HH:mm`，本机时区；与 VaultPage 同口径）。 */
private fun formatSshHostTime(ms: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.getDefault())
        .withZone(ZoneId.systemDefault())
        .format(Instant.ofEpochMilli(ms))

/**
 * SSH 主机列表排序：
 * - RECENT（默认）：最近连接在先，从未连过的排最后（同时间按标题排）；
 * - NAME：按显示标题（忽略大小写）；
 * - CREATED：按创建时间，新的在先。
 */
internal fun sortSshHosts(hosts: List<SshHostEntity>, sort: SshHostSort): List<SshHostEntity> =
    when (sort) {
        SshHostSort.RECENT -> hosts.sortedWith(
            compareByDescending<SshHostEntity> { it.lastConnectedAtMs ?: Long.MIN_VALUE }
                .thenBy { it.displayTitle().lowercase() },
        )
        SshHostSort.NAME -> hosts.sortedBy { it.displayTitle().lowercase() }
        SshHostSort.CREATED -> hosts.sortedByDescending { it.createdAtMs }
    }
