package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.CloudServer
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Cpu
import me.rerere.hugeicons.stroke.Database02
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.Edit02
import me.rerere.hugeicons.stroke.FileEdit
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.FolderAdd
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.Wrench01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.WorkspaceStorageMount
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.CardGroupValue
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.workspace.MirrorProbe
import me.rerere.workspace.MirrorSpeedResult
import me.rerere.workspace.RootfsInstallProgress
import me.rerere.workspace.RootfsInstallStage
import me.rerere.workspace.WorkspaceDistroInfo
import me.rerere.workspace.WorkspaceMirrorPresets
import me.rerere.workspace.WorkspaceMirrors
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceShellBackend
import me.rerere.workspace.WorkspaceStats
import me.rerere.workspace.measureMirrorSpeeds
import me.rerere.workspace.resolveMirrorProbeUrl
import me.rerere.workspace.sandbox.SandboxPortMapping
import me.rerere.workspace.sandbox.SandboxProviderType
import me.rerere.workspace.sandbox.SandboxSessionState

@Composable
internal fun WorkspaceBasicPage(
    workspace: WorkspaceEntity?,
    distro: WorkspaceDistroInfo?,
    stats: WorkspaceStats?,
    installProgress: RootfsInstallProgress?,
    onEditSsh: () -> Unit,
    mirrors: WorkspaceMirrors,
    onInstallRootfs: () -> Unit,
    onUpdateRootfs: () -> Unit = {},
    upgradingPackages: Boolean = false,
    onToolApprovalChange: (String, Boolean) -> Unit,
    onShellCompatibilityModeChange: (Boolean) -> Unit,
    onStorageMountsChange: (List<WorkspaceStorageMount>) -> Unit,
    onApplyMirrors: (WorkspaceMirrors) -> Unit,
    onRepairCaCerts: () -> Unit,
    sdcardEnabled: Boolean,
    onSdcardAccessChange: (Boolean) -> Unit,
    chrootEnabled: Boolean,
    chrootBackendReady: Boolean,
    onChrootEnabledChange: (Boolean) -> Unit,
    onSetTags: (List<String>) -> Unit,
    backend: WorkspaceShellBackend = if (chrootEnabled) WorkspaceShellBackend.ROOT_CHROOT else WorkspaceShellBackend.PROOT,
    effectiveBackend: WorkspaceShellBackend = if (chrootEnabled && chrootBackendReady) WorkspaceShellBackend.ROOT_CHROOT else WorkspaceShellBackend.PROOT,
    backendFallbackReason: String? = null,
    onBackendChange: (WorkspaceShellBackend) -> Unit = { target ->
        onChrootEnabledChange(target == WorkspaceShellBackend.ROOT_CHROOT)
    },
    sandboxState: SandboxSessionState? = null,
    onPauseSandbox: () -> Unit = {},
    onResumeSandbox: () -> Unit = {},
    onResetSandbox: () -> Unit = {},
    onSandboxCredentialInjectionChange: (Boolean) -> Unit = {},
    sandboxPortMappings: List<SandboxPortMapping> = emptyList(),
    sandboxIdleRemainingMillis: Long? = null,
    onSandboxPublicTrafficChange: (Boolean, Boolean) -> Unit = { _, _ -> },
    onSandboxPublicHostBaseChange: (String?) -> Unit = {},
    onDeclareSandboxPort: (Int) -> Unit = {},
    onRemoveSandboxPort: (Int) -> Unit = {},
) {
    var mirrorPicker by remember { mutableStateOf<MirrorPick?>(null) }
    val scope = rememberCoroutineScope()
    val speedResults = remember { mutableStateMapOf<MirrorPick, Map<String, MirrorSpeedResult>>() }
    var speedTestingPick by remember { mutableStateOf<MirrorPick?>(null) }
    var tagEditing by remember { mutableStateOf(false) }
    var showChrootConfirm by remember { mutableStateOf(false) }
    val shellStatus = workspace?.shellStatus
    val remote = workspace?.isSsh() == true
    val sandbox = workspace?.isSandbox() == true
    val remoteSettings = if (remote) workspace?.sshSettings() else null
    val installing = installProgress != null || shellStatus == WorkspaceShellStatus.INSTALLING.name || upgradingPackages
    val rootfsReady = shellStatus == WorkspaceShellStatus.READY.name
    val installButtonText =
        when {
            upgradingPackages -> stringResource(R.string.workspace_detail_upgrading_packages)
            installing -> stringResource(R.string.workspace_detail_installing)
            rootfsReady -> stringResource(R.string.workspace_detail_reinstall_rootfs)
            else -> stringResource(R.string.workspace_detail_install_rootfs)
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            CardGroup(
                title = { Text(stringResource(R.string.workspace_detail_workspace_info)) },
            ) {
                item(
                    leadingContent = { CardGroupIcon(HugeIcons.Folder01) },
                    headlineContent = { Text(stringResource(R.string.workspace_detail_name)) },
                    supportingContent = {
                        Text(workspace?.name ?: stringResource(R.string.workspace_detail_loading))
                    },
                    trailingContent =
                        if (!remote) {
                            { ShellStatusBadge(status = shellStatus, isInstalling = installing) }
                        } else {
                            null
                        },
                )
                distro?.let { info ->
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.Cpu) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_distro)) },
                        supportingContent = { Text(info.prettyName) },
                    )
                }
                if (remote) {
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.CloudServer) },
                        headlineContent = { Text(stringResource(R.string.workspace_ssh_host)) },
                        supportingContent = {
                            Text(remoteSettings?.let { "${it.username}@${it.host}:${it.port}" } ?: "-")
                        },
                    )
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.Folder01) },
                        headlineContent = { Text(stringResource(R.string.workspace_ssh_remote_dir)) },
                        supportingContent = {
                            Text(remoteSettings?.remoteDir ?: workspace?.workspaceDir() ?: "-")
                        },
                    )
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.Key01) },
                        headlineContent = { Text(stringResource(R.string.workspace_ssh_host_key_column)) },
                        supportingContent = {
                            val hostKey = remoteSettings?.hostKey
                            Text(
                                text = hostKey?.fingerprint ?: stringResource(R.string.workspace_ssh_host_key_missing),
                                fontFamily = if (hostKey != null) FontFamily.Monospace else null,
                            )
                        },
                    )
                    item(
                        onClick = onEditSsh,
                        leadingContent = { CardGroupIcon(HugeIcons.PencilEdit01) },
                        headlineContent = { Text(stringResource(R.string.workspace_ssh_edit_connection)) },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                } else if (!sandbox) {
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.Database02) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_stats_disk)) },
                        trailingContent = {
                            CardGroupValue(stats?.rootBytes?.fileSizeToString() ?: "-")
                        },
                    )
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.Package01) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_stats_packages)) },
                        trailingContent = {
                            CardGroupValue(stats?.packageCount?.toString() ?: "-")
                        },
                    )
                    item(
                        leadingContent = { CardGroupIcon(HugeIcons.Settings03) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_stats_kernel)) },
                        supportingContent = {
                            Text(
                                text = stats?.kernel ?: "-",
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                }
                item(
                    onClick = { tagEditing = true },
                    leadingContent = { CardGroupIcon(HugeIcons.Pin) },
                    headlineContent = { Text(stringResource(R.string.workspace_detail_tags)) },
                    supportingContent = {
                        val tags = workspace?.workspaceTags().orEmpty()
                        if (tags.isEmpty()) {
                            Text("-")
                        } else {
                            FlowRow(
                                modifier = Modifier.padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                tags.fastForEach { tag ->
                                    Surface(
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    ) {
                                        Text(
                                            text = tag,
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    },
                    trailingContent = {
                        Icon(
                            imageVector = HugeIcons.Edit02,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                )
            }
        }

        if (!remote && !sandbox) {
            item {
                CardGroup(
                    title = { Text(stringResource(R.string.workspace_detail_enable_shell)) },
                ) {
                    formItem(
                        leadingContent = { CardGroupIcon(HugeIcons.Bash) },
                        headlineContent = {
                            Text(distro?.prettyName ?: stringResource(R.string.workspace_detail_area_rootfs))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.workspace_detail_enable_shell_desc))
                        },
                        trailingContent = {
                            ShellStatusBadge(status = shellStatus, isInstalling = installing)
                        },
                    ) {
                        if (rootfsReady && !installing) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Button(
                                    onClick = onUpdateRootfs,
                                    enabled = workspace != null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Refresh01,
                                        contentDescription = null,
                                        modifier = Modifier.size(ButtonDefaults.IconSize),
                                    )
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(
                                        text = stringResource(R.string.workspace_detail_update_distro),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = onInstallRootfs,
                                    enabled = workspace != null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Bash,
                                        contentDescription = null,
                                        modifier = Modifier.size(ButtonDefaults.IconSize),
                                    )
                                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                    Text(
                                        text = installButtonText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        } else {
                            Button(
                                onClick = onInstallRootfs,
                                enabled = workspace != null && !installing,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Bash,
                                    contentDescription = null,
                                    modifier = Modifier.size(ButtonDefaults.IconSize),
                                )
                                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                                Text(installButtonText)
                            }
                        }
                        installProgress?.let { progress ->
                            RootfsProgress(progress)
                        }
                    }
                    switchItem(
                        checked = sdcardEnabled,
                        onCheckedChange = onSdcardAccessChange,
                        leadingContent = { CardGroupIcon(HugeIcons.SmartPhone01) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_sdcard_access)) },
                        supportingContent = {
                            Text(stringResource(R.string.workspace_detail_sdcard_access_desc))
                        },
                    )
                    switchItem(
                        checked = workspace?.shellCompatibilityMode ?: false,
                        onCheckedChange = onShellCompatibilityModeChange,
                        enabled = workspace != null,
                        leadingContent = { CardGroupIcon(HugeIcons.Wrench01) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_compatibility_mode)) },
                        supportingContent = {
                            Text(stringResource(R.string.workspace_detail_compatibility_mode_desc))
                        },
                    )
                    val fallbackActive =
                        !backendFallbackReason.isNullOrBlank() ||
                            (backend == WorkspaceShellBackend.ROOT_CHROOT && (!chrootBackendReady || effectiveBackend == WorkspaceShellBackend.PROOT))
                    formItem(
                        leadingContent = { CardGroupIcon(HugeIcons.Shield01) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_chroot)) },
                        supportingContent = {
                            if (fallbackActive) {
                                Text(
                                    text = stringResource(R.string.workspace_detail_chroot_simulated_banner),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        },
                    ) {
                        val backendOptions = listOf(
                            WorkspaceShellBackend.PROOT to R.string.workspace_detail_backend_proot,
                            WorkspaceShellBackend.ROOT_CHROOT to R.string.workspace_detail_backend_root_chroot,
                            WorkspaceShellBackend.DISABLED to R.string.workspace_detail_backend_disabled,
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            backendOptions.forEachIndexed { index, (option, labelRes) ->
                                SegmentedButton(
                                    shape = SegmentedButtonDefaults.itemShape(index = index, count = backendOptions.size),
                                    selected = backend == option,
                                    onClick = {
                                        if (backendSwitchNeedsConfirmation(backend, option)) {
                                            showChrootConfirm = true
                                        } else {
                                            onBackendChange(option)
                                        }
                                    },
                                    modifier = Modifier.testTag("workspace_backend_${option.name.lowercase()}"),
                                ) {
                                    Text(stringResource(labelRes))
                                }
                            }
                        }
                        Text(
                            text = stringResource(backendDescriptionRes(backend)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (fallbackActive) {
                            Text(
                                text = stringResource(chrootFallbackTextRes(backendFallbackReason)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                if (showChrootConfirm) {
                    AlertDialog(
                        onDismissRequest = { showChrootConfirm = false },
                        title = { Text(stringResource(R.string.workspace_detail_chroot)) },
                        text = { Text(stringResource(R.string.workspace_detail_chroot_confirm)) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showChrootConfirm = false
                                    onBackendChange(WorkspaceShellBackend.ROOT_CHROOT)
                                },
                            ) {
                                Text(stringResource(android.R.string.ok))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showChrootConfirm = false }) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        },
                    )
                }
            }

            item {
                WorkspaceStorageMountCard(
                    workspace = workspace,
                    onMountsChange = onStorageMountsChange,
                )
            }

            item {
                CardGroup(
                    title = { Text(stringResource(R.string.workspace_detail_mirrors)) },
                ) {
                    MirrorRow(
                        icon = HugeIcons.Package01,
                        title = stringResource(R.string.workspace_detail_mirror_apk),
                        current = mirrors.apk,
                        presets = WorkspaceMirrorPresets.APK,
                        onClick = { mirrorPicker = MirrorPick.APK },
                    )
                    MirrorRow(
                        icon = HugeIcons.ServerStack01,
                        title = stringResource(R.string.workspace_detail_mirror_apt),
                        current = mirrors.apt,
                        presets = WorkspaceMirrorPresets.APT,
                        onClick = { mirrorPicker = MirrorPick.APT },
                    )
                    MirrorRow(
                        icon = HugeIcons.Code,
                        title = stringResource(R.string.workspace_detail_mirror_pip),
                        current = mirrors.pip,
                        presets = WorkspaceMirrorPresets.PIP,
                        onClick = { mirrorPicker = MirrorPick.PIP },
                    )
                    MirrorRow(
                        icon = HugeIcons.Earth,
                        title = stringResource(R.string.workspace_detail_mirror_npm),
                        current = mirrors.npm,
                        presets = WorkspaceMirrorPresets.NPM,
                        onClick = { mirrorPicker = MirrorPick.NPM },
                    )
                    item(
                        onClick = onRepairCaCerts,
                        leadingContent = { CardGroupIcon(HugeIcons.Shield01) },
                        headlineContent = { Text(stringResource(R.string.workspace_detail_repair_cacerts)) },
                        supportingContent = { Text(stringResource(R.string.workspace_detail_repair_cacerts_desc)) },
                        trailingContent = {
                            Icon(
                                imageVector = HugeIcons.ArrowRight01,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                }
            }
        }

        if (sandbox && workspace != null) {
            item {
                SandboxDetailCard(
                    workspace = workspace,
                    sandboxState = sandboxState,
                    onPauseSandbox = onPauseSandbox,
                    onResumeSandbox = onResumeSandbox,
                    onResetSandbox = onResetSandbox,
                    onCredentialInjectionChange = onSandboxCredentialInjectionChange,
                    portMappings = sandboxPortMappings,
                    idleRemainingMillis = sandboxIdleRemainingMillis,
                    onPublicTrafficChange = onSandboxPublicTrafficChange,
                    onPublicHostBaseChange = onSandboxPublicHostBaseChange,
                    onDeclarePort = onDeclareSandboxPort,
                    onRemovePort = onRemoveSandboxPort,
                )
            }
        }

        item {
            WorkspaceToolApprovalCard(
                workspace = workspace,
                onToolApprovalChange = onToolApprovalChange,
            )
        }
    }

    MirrorPickerDialog(
        pick = mirrorPicker,
        mirrors = mirrors,
        speedResults = mirrorPicker?.let { speedResults[it] }.orEmpty(),
        speedTesting = speedTestingPick != null && speedTestingPick == mirrorPicker,
        onDismiss = { mirrorPicker = null },
        onSpeedTest = onSpeedTest@{
            val pick = mirrorPicker ?: return@onSpeedTest
            if (speedTestingPick != null) return@onSpeedTest
            val probes =
                pick.presets().mapNotNull { preset ->
                    resolveMirrorProbeUrl(preset, distro?.prettyName)?.let { MirrorProbe(preset.id, it) }
                }
            if (probes.isEmpty()) return@onSpeedTest
            speedResults.remove(pick)
            speedTestingPick = pick
            scope.launch {
                val results =
                    withContext(Dispatchers.IO) {
                        measureMirrorSpeeds(probes)
                    }
                speedResults[pick] = results.associate { it.id to it }
                speedTestingPick = null
            }
        },
        onSelect = { url ->
            onApplyMirrors(
                when (mirrorPicker) {
                    MirrorPick.APK -> mirrors.copy(apk = url)
                    MirrorPick.APT -> mirrors.copy(apt = url)
                    MirrorPick.PIP -> mirrors.copy(pip = url)
                    MirrorPick.NPM -> mirrors.copy(npm = url)
                    null -> mirrors
                },
            )
            mirrorPicker = null
        },
    )

    if (tagEditing) {
        TagEditDialog(
            initial = workspace?.workspaceTags().orEmpty(),
            onDismiss = { tagEditing = false },
            onSave = { tags ->
                onSetTags(tags)
                tagEditing = false
            },
        )
    }
}

@Composable
private fun WorkspaceToolApprovalCard(
    workspace: WorkspaceEntity?,
    onToolApprovalChange: (String, Boolean) -> Unit,
) {
    val overrides = workspace?.toolApprovalOverrides().orEmpty()

    CardGroup(
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.workspace_detail_tool_approval))
                Text(
                    text = stringResource(R.string.workspace_detail_tool_approval_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        workspaceToolApprovalItems().forEach { (toolName, label, icon) ->
            switchItem(
                checked = resolveWorkspaceToolApproval(toolName, overrides),
                onCheckedChange = { onToolApprovalChange(toolName, it) },
                enabled = workspace != null,
                leadingContent = { CardGroupIcon(icon) },
                headlineContent = { Text(label) },
                supportingContent = {
                    Text(
                        text = toolName,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

@Composable
private fun workspaceToolApprovalItems(): List<Triple<String, String, ImageVector>> =
    listOf(
        Triple("workspace_list", stringResource(R.string.workspace_detail_tool_list_files), HugeIcons.LeftToRightListBullet),
        Triple("workspace_read_folder", stringResource(R.string.workspace_detail_tool_read_folder), HugeIcons.Folder01),
        Triple("workspace_search_code", stringResource(R.string.workspace_detail_tool_search_code), HugeIcons.Search01),
        Triple("workspace_read_file", stringResource(R.string.workspace_detail_tool_read_file), HugeIcons.FileView),
        Triple("workspace_write_file", stringResource(R.string.workspace_detail_tool_write_file), HugeIcons.PencilEdit01),
        Triple("workspace_create_folder", stringResource(R.string.workspace_detail_tool_create_folder), HugeIcons.FolderAdd),
        Triple("workspace_edit_file", stringResource(R.string.workspace_detail_tool_edit_file), HugeIcons.FileEdit),
        Triple("workspace_shell", stringResource(R.string.workspace_detail_tool_shell), HugeIcons.ComputerTerminal01),
        Triple("workspace_run_background", stringResource(R.string.workspace_detail_tool_run_background), HugeIcons.Play),
        Triple("workspace_background_status", stringResource(R.string.workspace_detail_tool_background_status), HugeIcons.Clock02),
        Triple("workspace_background_kill", stringResource(R.string.workspace_detail_tool_background_kill), HugeIcons.StopCircle),
    )

@Composable
private fun ShellStatusBadge(
    status: String?,
    isInstalling: Boolean,
) {
    val isReady = status == WorkspaceShellStatus.READY.name
    val isBroken = status == WorkspaceShellStatus.BROKEN.name
    val colorScheme = MaterialTheme.colorScheme
    val (containerColor, contentColor) =
        when {
            isInstalling -> colorScheme.tertiaryContainer to colorScheme.onTertiaryContainer
            isReady -> colorScheme.primaryContainer to colorScheme.onPrimaryContainer
            isBroken -> colorScheme.errorContainer to colorScheme.onErrorContainer
            else -> colorScheme.secondaryContainer to colorScheme.onSecondaryContainer
        }
    Surface(
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = status?.toShellStatusLabel() ?: stringResource(R.string.workspace_detail_loading),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
        )
    }
}

@Composable
private fun RootfsProgress(progress: RootfsInstallProgress) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val fraction =
            progress.totalBytes?.takeIf { it > 0 }?.let {
                (progress.bytesRead.toFloat() / it).coerceIn(0f, 1f)
            }
        if (fraction != null && progress.stage == RootfsInstallStage.DOWNLOADING) {
            LinearWavyProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Text(
            text =
                when (progress.stage) {
                    RootfsInstallStage.DOWNLOADING -> {
                        val total = progress.totalBytes?.let { " / ${it.fileSizeToString()}" }.orEmpty()
                        stringResource(
                            R.string.workspace_detail_downloading,
                            progress.bytesRead.fileSizeToString(),
                            total,
                        )
                    }

                    RootfsInstallStage.EXTRACTING -> {
                        val entry = progress.currentEntry?.let { " · $it" }.orEmpty()
                        stringResource(R.string.workspace_detail_extracting, progress.entriesExtracted, entry)
                    }

                    RootfsInstallStage.INSTALLED -> {
                        stringResource(R.string.workspace_detail_install_complete)
                    }
                },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 沙箱详情卡：provider / 会话状态（运行/暂停/丢失）/ 计费与数据边界 /
 * 闲置倒计时 / 公网开关（云档改动重置确认、自托管热开关）/
 * 自有反代域名 / 端口列表与链接复制 / 丢失恢复入口（重建确认，
 * 不自动重跑）/ 凭证注入开关（默认禁）/ 立即暂停 / 恢复 / 重置。
 */
@Composable
private fun SandboxDetailCard(
    workspace: WorkspaceEntity,
    sandboxState: SandboxSessionState?,
    portMappings: List<SandboxPortMapping>,
    idleRemainingMillis: Long?,
    onPauseSandbox: () -> Unit,
    onResumeSandbox: () -> Unit,
    onResetSandbox: () -> Unit,
    onCredentialInjectionChange: (Boolean) -> Unit,
    onPublicTrafficChange: (Boolean, Boolean) -> Unit,
    onPublicHostBaseChange: (String?) -> Unit,
    onDeclarePort: (Int) -> Unit,
    onRemovePort: (Int) -> Unit,
) {
    val config = runCatching { workspace.sandboxSettings() }.getOrNull()
    val provider = config?.providerType
    val isCloud = provider != null && provider != SandboxProviderType.SELF_HOSTED
    val hasSession = workspace.sandboxId != null
    var showResetConfirm by remember { mutableStateOf(false) }
    var pendingPublicTraffic by remember { mutableStateOf<Boolean?>(null) }
    var hostBaseDraft by remember(config?.publicHostBase) {
        mutableStateOf(config?.publicHostBase.orEmpty())
    }
    var portDraft by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    // No session start timestamp is stored; show how long this page has
    // observed the RUNNING state, labelled as such, ticking each second
    // so a billing meter is never mistaken for a stopped one.
    var observedRunningSeconds by remember(workspace.id) { mutableStateOf(0L) }
    LaunchedEffect(sandboxState) {
        if (sandboxState == SandboxSessionState.RUNNING) {
            while (true) {
                delay(1_000)
                observedRunningSeconds += 1
            }
        }
    }
    val stateLabel = when (sandboxState) {
        null -> stringResource(R.string.workspace_sandbox_state_not_created)
        SandboxSessionState.CREATING -> stringResource(R.string.workspace_sandbox_state_creating)
        SandboxSessionState.RUNNING -> stringResource(R.string.workspace_sandbox_state_running)
        SandboxSessionState.PAUSED -> stringResource(R.string.workspace_sandbox_state_paused)
        SandboxSessionState.TERMINATED -> stringResource(R.string.workspace_sandbox_state_terminated)
        SandboxSessionState.LOST -> stringResource(R.string.workspace_sandbox_state_lost)
    }
    CardGroup(
        title = { Text(stringResource(R.string.workspace_sandbox_detail_title)) },
    ) {
        item(
            leadingContent = { CardGroupIcon(HugeIcons.CloudServer) },
            headlineContent = {
                Text(
                    stringResource(
                        R.string.workspace_sandbox_detail_provider,
                        provider?.name ?: "-",
                    ),
                )
            },
            supportingContent = {
                Column {
                    Text(
                        stringResource(R.string.workspace_sandbox_detail_state, stateLabel),
                        style = MaterialTheme.typography.titleSmall,
                        color = if (sandboxState == SandboxSessionState.RUNNING) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    if (sandboxState == SandboxSessionState.RUNNING) {
                        Text(
                            stringResource(
                                R.string.workspace_sandbox_observed_running,
                                formatSandboxCountdown(observedRunningSeconds * 1000),
                            ),
                            style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    Text(
                        stringResource(
                            if (isCloud) {
                                R.string.workspace_sandbox_billing_cloud
                            } else {
                                R.string.workspace_sandbox_billing_self
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isCloud &&
                            sandboxState == SandboxSessionState.RUNNING
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (config?.allowPublicTraffic == true) {
                        Text(stringResource(R.string.workspace_sandbox_public_traffic_on))
                    }
                }
            },
        )
        item(
            leadingContent = { CardGroupIcon(HugeIcons.Shield01) },
            headlineContent = {
                Text(
                    stringResource(
                        if (isCloud) {
                            R.string.workspace_sandbox_cloud_boundary
                        } else {
                            R.string.workspace_sandbox_boundary
                        },
                    ),
                )
            },
        )
        if (sandboxState == SandboxSessionState.LOST ||
            sandboxState == SandboxSessionState.TERMINATED
        ) {
            item(
                leadingContent = { CardGroupIcon(HugeIcons.Refresh01) },
                headlineContent = {
                    Text(stringResource(R.string.workspace_sandbox_lost_title))
                },
                supportingContent = {
                    Column {
                        Text(stringResource(R.string.workspace_sandbox_lost_body))
                        OutlinedButton(onClick = { showResetConfirm = true }) {
                            Text(stringResource(R.string.workspace_sandbox_lost_rebuild))
                        }
                    }
                },
            )
        }
        if (config != null) {
            item(
                leadingContent = { CardGroupIcon(HugeIcons.Clock02) },
                headlineContent = {
                    Text(
                        stringResource(
                            R.string.workspace_sandbox_idle_config,
                            config.idleTimeoutSeconds,
                        ),
                    )
                },
                supportingContent = {
                    Text(
                        when {
                            config.idleTimeoutSeconds <= 0 ->
                                stringResource(R.string.workspace_sandbox_idle_off)

                            sandboxState == SandboxSessionState.RUNNING &&
                                idleRemainingMillis != null ->
                                stringResource(
                                    R.string.workspace_sandbox_idle_countdown,
                                    formatSandboxCountdown(idleRemainingMillis),
                                )

                            else -> stringResource(R.string.workspace_sandbox_idle_unknown)
                        },
                    )
                },
            )
            switchItem(
                checked = config.allowPublicTraffic,
                onCheckedChange = { requested ->
                    // 云档已有会话：开关创建时生效，改动先二次确认重置删文件；
                    // 自托管热开关、云档未建会话直接生效。
                    if (isCloud && hasSession) {
                        pendingPublicTraffic = requested
                    } else {
                        onPublicTrafficChange(requested, false)
                    }
                },
                leadingContent = { CardGroupIcon(HugeIcons.Earth) },
                supportingContent = {
                    Text(
                        stringResource(
                            if (isCloud) {
                                R.string.workspace_sandbox_public_traffic_desc
                            } else {
                                R.string.workspace_sandbox_public_traffic_hot_desc
                            },
                        ),
                    )
                },
                headlineContent = {
                    Text(stringResource(R.string.workspace_sandbox_public_traffic))
                },
            )
            if (!isCloud) {
                formItem {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hostBaseDraft,
                            onValueChange = { hostBaseDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = {
                                Text(
                                    stringResource(
                                        R.string.workspace_sandbox_public_host_base_label,
                                    ),
                                )
                            },
                            supportingText = {
                                Text(
                                    stringResource(
                                        R.string.workspace_sandbox_public_host_base_hint,
                                    ),
                                )
                            },
                            singleLine = true,
                        )
                        OutlinedButton(
                            onClick = {
                                onPublicHostBaseChange(
                                    hostBaseDraft.trim().takeIf { it.isNotEmpty() },
                                )
                            },
                            enabled = hostBaseDraft.trim() != config.publicHostBase.orEmpty(),
                        ) {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                }
            }
            item(
                leadingContent = { CardGroupIcon(HugeIcons.LeftToRightListBullet) },
                headlineContent = {
                    Text(stringResource(R.string.workspace_sandbox_ports_title))
                },
                supportingContent = {
                    if (portMappings.isEmpty()) {
                        Text(stringResource(R.string.workspace_sandbox_ports_empty))
                    } else if (config.allowPublicTraffic) {
                        Text(stringResource(R.string.workspace_sandbox_port_link_hint))
                    }
                },
            )
            portMappings.forEach { mapping ->
                item(
                    headlineContent = { Text(mapping.containerPort.toString()) },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val url = mapping.publicUrl
                            if (url != null) {
                                Text(url)
                            } else {
                                Text(
                                    stringResource(
                                        when {
                                            !config.allowPublicTraffic ->
                                                R.string.workspace_sandbox_port_no_link_off

                                            !hasSession ->
                                                R.string.workspace_sandbox_port_no_session

                                            !isCloud && config.publicHostBase.isNullOrBlank() ->
                                                R.string.workspace_sandbox_port_no_link_no_host

                                            else ->
                                                R.string.workspace_sandbox_port_no_link_unknown
                                        },
                                    ),
                                )
                            }
                            mapping.tunnelState?.let { tunnelState ->
                                Text(
                                    stringResource(
                                        R.string.workspace_sandbox_port_state,
                                        tunnelState.name,
                                    ),
                                )
                            }
                            mapping.reason?.let { Text(it) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (url != null) {
                                    OutlinedButton(
                                        onClick = {
                                            clipboard.setText(AnnotatedString(url))
                                        },
                                    ) {
                                        Text(
                                            stringResource(
                                                R.string.workspace_sandbox_port_copy,
                                            ),
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = { onRemovePort(mapping.containerPort) },
                                ) {
                                    Text(
                                        stringResource(
                                            R.string.workspace_sandbox_port_remove,
                                        ),
                                    )
                                }
                            }
                        }
                    },
                )
            }
            formItem {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = portDraft,
                        onValueChange = { value ->
                            portDraft = value.filter { it.isDigit() }.take(5)
                        },
                        modifier = Modifier.weight(1f),
                        label = {
                            Text(stringResource(R.string.workspace_sandbox_port_label))
                        },
                        singleLine = true,
                    )
                    OutlinedButton(
                        onClick = {
                            portDraft.toIntOrNull()?.let { port ->
                                onDeclarePort(port)
                                portDraft = ""
                            }
                        },
                        enabled = portDraft.toIntOrNull() in 1..65535,
                    ) {
                        Text(stringResource(R.string.workspace_sandbox_port_add))
                    }
                }
            }
        }
        if (isCloud && config != null) {
            switchItem(
                checked = config.credentialInjectionAllowed,
                onCheckedChange = onCredentialInjectionChange,
                leadingContent = { CardGroupIcon(HugeIcons.Key01) },
                supportingContent = {
                    Text(stringResource(R.string.workspace_sandbox_credential_injection_desc))
                },
                headlineContent = {
                    Text(stringResource(R.string.workspace_sandbox_credential_injection))
                },
            )
        }
        formItem {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (sandboxState == SandboxSessionState.PAUSED) {
                    OutlinedButton(onClick = onResumeSandbox) {
                        Text(stringResource(R.string.workspace_sandbox_resume_now))
                    }
                } else {
                    OutlinedButton(
                        onClick = onPauseSandbox,
                        enabled = sandboxState == SandboxSessionState.RUNNING,
                    ) {
                        Text(stringResource(R.string.workspace_sandbox_pause_now))
                    }
                }
                OutlinedButton(onClick = { showResetConfirm = true }) {
                    Text(stringResource(R.string.workspace_sandbox_reset))
                }
            }
        }
    }
    pendingPublicTraffic?.let { requested ->
        AlertDialog(
            onDismissRequest = { pendingPublicTraffic = null },
            title = { Text(stringResource(R.string.workspace_sandbox_public_reset_title)) },
            text = { Text(stringResource(R.string.workspace_sandbox_public_reset_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingPublicTraffic = null
                        onPublicTrafficChange(requested, true)
                    },
                ) {
                    Text(stringResource(R.string.workspace_sandbox_public_reset_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPublicTraffic = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(stringResource(R.string.workspace_sandbox_reset_confirm_title)) },
            text = { Text(stringResource(R.string.workspace_sandbox_reset_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetConfirm = false
                        onResetSandbox()
                    },
                ) {
                    Text(stringResource(R.string.workspace_sandbox_reset))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/** 闲置倒计时 mm:ss 展示（纯格式化，不冒充剩余时间来源）。 */
internal fun formatSandboxCountdown(remainingMillis: Long): String {
    val totalSeconds = (remainingMillis.coerceAtLeast(0) + 999) / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}
