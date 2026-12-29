package me.rerere.rikkahub.ui.pages.backup.tabs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.hugeicons.stroke.Upload02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.setting.DeferredTextField
import me.rerere.rikkahub.ui.components.vault.SecretRefField
import me.rerere.rikkahub.data.sync.S3BackupItem
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.RikkaDeleteConfirmDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.backup.BackupRunState
import me.rerere.rikkahub.ui.pages.backup.keyboardSettingsBackupErrorRes
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.backup.S3BackupItemsSelector
import me.rerere.rikkahub.ui.pages.backup.components.BackupEncryptionDialog
import me.rerere.rikkahub.ui.pages.backup.components.PasswordPromptDialog
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.utils.onError
import me.rerere.rikkahub.utils.onLoading
import me.rerere.rikkahub.utils.onSuccess
import me.rerere.rikkahub.utils.toLocalDateTime
import java.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun S3Tab(
    vm: BackupVM,
    onShowRestartDialog: () -> Unit,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val s3Config = settings.activeS3Config()
    val s3Configs = settings.s3Configs
    val backupItemsState by vm.s3BackupItems.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    var showBackupFiles by remember { mutableStateOf(false) }
    var restoringItemId by remember { mutableStateOf<String?>(null) }
    // 恢复加密备份：需输口令的待处理项
    var pendingPasswordItem by remember { mutableStateOf<S3BackupItem?>(null) }
    var pendingPasswordEncFile by remember { mutableStateOf<java.io.File?>(null) }
    var pendingPasswordError by remember { mutableStateOf<String?>(null) }
    var isBackingUp by remember { mutableStateOf(false) }
    var configMenuExpanded by remember { mutableStateOf(false) }
    var showDeleteConfigConfirm by remember { mutableStateOf(false) }
    // 备份缺口令：弹加密设置框；设好口令后自动重试备份
    var showEncryptionDialog by remember { mutableStateOf(false) }
    var pendingBackupRetryAfterPassword by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    // 最近一次字段提交写入的配置（见 runWithCommittedFields）
    var pendingCommit by remember { mutableStateOf<S3Config?>(null) }

    /** 发起一次 S3 备份（备份按钮与"设好口令后自动重试"共用）。 */
    fun startBackup() {
        isBackingUp = true
        vm.runBackupToS3 { state ->
            when (state) {
                is BackupRunState.Running -> isBackingUp = true
                is BackupRunState.BackupSucceeded -> {
                    isBackingUp = false
                    val undecryptable = state.stats.undecryptableCredentials
                    state.stats.keyboardSettingsError?.let { keyboardError ->
                        toaster.show(
                            resources.getString(
                                keyboardSettingsBackupErrorRes(keyboardError),
                            ),
                            type = ToastType.Warning,
                        )
                    }
                    if (state.stats.excludedEntryCount > 0) {
                        toaster.show(
                            resources.getString(
                                R.string.backup_page_backup_excluded_entries,
                                state.stats.excludedEntryCount,
                            ),
                            type = ToastType.Warning,
                        )
                    }
                    if (undecryptable > 0) {
                        toaster.show(
                            resources.getString(
                                R.string.backup_page_backup_success_partial_credentials,
                                undecryptable,
                            ),
                            type = ToastType.Warning,
                        )
                    } else {
                        toaster.show(
                            resources.getString(R.string.backup_page_backup_success),
                            type = ToastType.Success,
                        )
                    }
                }

                is BackupRunState.Cancelled -> {
                    isBackingUp = false
                    toaster.show(
                        resources.getString(R.string.backup_page_operation_cancelled),
                    )
                }
                is BackupRunState.NeedsPassword -> {
                    isBackingUp = false
                    showEncryptionDialog = true
                }
                is BackupRunState.Failed -> {
                    isBackingUp = false
                    val error = state.error
                    toaster.show(
                        if (error.isOutOfMemory()) {
                            resources.getString(R.string.backup_page_backup_oom)
                        } else {
                            resources.getString(
                                R.string.backup_page_backup_failed,
                                error?.message
                                    ?: resources.getString(R.string.backup_page_unknown_error),
                            )
                        },
                        type = ToastType.Error,
                    )
                }
                else -> {}
            }
        }
    }

    // 设好口令后自动重试备份：等口令真正落盘（DataStore 写是异步的）再发起，
    // 5 秒内没落盘就放弃重试（用户可手动再点备份），不留悬挂标志。
    LaunchedEffect(pendingBackupRetryAfterPassword) {
        if (!pendingBackupRetryAfterPassword) return@LaunchedEffect
        val saved = withTimeoutOrNull(5_000L) {
            // 等口令真正可用（可解）再重试：旧密文解不开时非空判据会立即放行、
            // 抢在新口令落盘前重试并再次失败。
            vm.settings.first { vm.hasUsableBackupEncryptionPassword }
        } != null
        pendingBackupRetryAfterPassword = false
        if (saved) startBackup()
    }

    /** 把一份 S3 配置写回列表与单字段兼容槽：合并读最新值，避免并发写互相覆盖。 */
    fun mergeS3Config(current: Settings, newConfig: S3Config): Settings {
        val cfgList = current.s3Configs
        val effectiveId =
            if (cfgList.isEmpty()) {
                current.s3Config.id.ifBlank { kotlin.uuid.Uuid.random().toString() }
            } else {
                newConfig.id.ifBlank { kotlin.uuid.Uuid.random().toString() }
            }
        val cfg = newConfig.copy(id = effectiveId)
        val newList =
            if (cfgList.any { it.id == effectiveId }) {
                cfgList.map { if (it.id == effectiveId) cfg else it }
            } else {
                cfgList + cfg
            }
        return current.copy(
            s3Config = cfg,
            s3Configs = newList,
            activeS3ConfigId = effectiveId,
        )
    }

    /** 编辑当前配置：同步到列表与单字段兼容槽。 */
    fun updateS3Config(newConfig: S3Config) {
        pendingCommit = newConfig
        vm.updateSettings { current -> mergeS3Config(current, newConfig) }
    }

    /**
     * 按钮动作前先提交仍在编辑的字段：文本框失焦才写回，点按钮不抢焦点，直接跑会用旧配置。
     * clearFocus() 同步触发失焦提交，但设置写 DataStore 是异步的，而 VM 动作立即读
     * settings.value，所以等刚提交的配置落盘（最多 2 秒）再执行。
     */
    fun runWithCommittedFields(action: () -> Unit) {
        focusManager.clearFocus()
        val expected = pendingCommit
        pendingCommit = null
        if (expected == null) {
            action()
            return
        }
        scope.launch {
            withTimeoutOrNull(2_000L) {
                vm.settings.first { it.activeS3Config().copy(id = expected.id) == expected }
            }
            action()
        }
    }

    /** 路径样式开关：取反读最新持久值，快速连点不写错末态。 */
    fun toggleS3PathStyle() {
        vm.updateSettings { current ->
            val active = current.activeS3Config()
            mergeS3Config(current, active.copy(pathStyle = !active.pathStyle))
        }
    }

    /** 切换当前配置。 */
    fun selectS3Config(cfgId: String) {
        vm.updateSettings { current ->
            current.copy(
                activeS3ConfigId = cfgId,
                s3Config = s3Configs.firstOrNull { it.id == cfgId } ?: current.s3Config,
            )
        }
    }

    /** 新增配置并切换过去。 */
    fun addS3Config() {
        val newCfg = S3Config(id = kotlin.uuid.Uuid.random().toString())
        vm.updateSettings { current ->
            current.copy(
                s3Config = newCfg,
                s3Configs = s3Configs + newCfg,
                activeS3ConfigId = newCfg.id,
            )
        }
    }

    /** 删除配置（保留至少一个：删最后一个时 withoutS3Config 返回 null，不做改动）。 */
    fun removeS3Config(cfgId: String) {
        vm.updateSettings { current ->
            current.withoutS3Config(cfgId) ?: current
        }
    }

    val lastBackupText =
        if (settings.backupReminderConfig.lastBackupTime == 0L) {
            stringResource(R.string.backup_page_reminder_no_record)
        } else {
            stringResource(
                R.string.backup_page_reminder_last_time,
                Instant.ofEpochMilli(settings.backupReminderConfig.lastBackupTime).toLocalDateTime(),
            )
        }
    val backupFileSummary =
        when (val state = backupItemsState) {
            is UiState.Success -> "${stringResource(R.string.backup_page_files)}: ${state.data.totalCount}" +
                if (state.data.truncated) " (${stringResource(R.string.backup_page_s3_list_truncated)})" else ""
            UiState.Loading -> "${stringResource(R.string.backup_page_files)}: ..."
            UiState.Idle -> "${stringResource(R.string.backup_page_files)}: -"
            is UiState.Error -> "${stringResource(R.string.backup_page_files)}: -"
        }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .imePadding(),
    ) {
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BackupStatusCard(
                title = stringResource(R.string.backup_page_s3_backup),
                lastBackupText = lastBackupText,
                fileSummaryText = backupFileSummary,
            )

            // 多配置：下拉切换 + 新增
            val allConfigs = if (s3Configs.isEmpty()) listOf(s3Config) else s3Configs
            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_select_config)) },
                    supportingContent = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ExposedDropdownMenuBox(
                                expanded = configMenuExpanded,
                                onExpandedChange = { configMenuExpanded = it },
                                modifier = Modifier.weight(1f),
                            ) {
                                OutlinedTextField(
                                    value = s3Config.displayName.ifBlank { stringResource(R.string.backup_config_unnamed) },
                                    onValueChange = {},
                                    readOnly = true,
                                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = configMenuExpanded) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                                    singleLine = true,
                                )
                                ExposedDropdownMenu(
                                    expanded = configMenuExpanded,
                                    onDismissRequest = { configMenuExpanded = false },
                                ) {
                                    allConfigs.forEach { cfg ->
                                        DropdownMenuItem(
                                            text = { Text(cfg.displayName.ifBlank { stringResource(R.string.backup_config_unnamed) }) },
                                            onClick = {
                                                configMenuExpanded = false
                                                selectS3Config(cfg.id.ifBlank { cfg.displayName })
                                            },
                                        )
                                    }
                                }
                            }
                            IconButton(onClick = { addS3Config() }) {
                                Icon(HugeIcons.PlusSign, contentDescription = stringResource(R.string.backup_page_add_config))
                            }
                            // 删除当前配置：先弹确认；仅剩一个时禁用（保留至少一个）。
                            IconButton(
                                onClick = { showDeleteConfigConfirm = true },
                                enabled = allConfigs.size > 1,
                            ) {
                                Icon(HugeIcons.Delete01, contentDescription = stringResource(R.string.backup_page_delete_s3_config))
                            }
                        }
                    },
                )
            }

            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_config_name)) },
                    supportingContent = {
                        DeferredTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.name,
                            onCommit = { updateS3Config(s3Config.copy(name = it)); true },
                            transform = { it.trim() },
                            placeholder = { Text(s3Config.displayName.ifBlank { stringResource(R.string.backup_config_unnamed) }) },
                            singleLine = true,
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_endpoint)) },
                    supportingContent = {
                        DeferredTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.endpoint,
                            onCommit = { updateS3Config(s3Config.copy(endpoint = it)); true },
                            transform = { it.trim() },
                            placeholder = { Text("https://s3.amazonaws.com") },
                            singleLine = true,
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_access_key_id)) },
                    supportingContent = {
                        DeferredTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.accessKeyId,
                            onCommit = { updateS3Config(s3Config.copy(accessKeyId = it)); true },
                            transform = { it.trim() },
                            singleLine = true,
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_secret_access_key)) },
                    supportingContent = {
                        // 统一为"引用 / 粘贴即入库"输入：默认不在此留存明文
                        SecretRefField(
                            value = s3Config.secretAccessKey,
                            onValueChange = { updateS3Config(s3Config.copy(secretAccessKey = it.trim())) },
                            label = stringResource(R.string.backup_page_s3_secret_access_key),
                            nameHint = "S3_SECRET_KEY",
                            singleLine = true,
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_bucket)) },
                    supportingContent = {
                        DeferredTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = s3Config.bucket,
                            onCommit = { updateS3Config(s3Config.copy(bucket = it)); true },
                            transform = { it.trim() },
                            placeholder = { Text(stringResource(R.string.s3_config_bucket_placeholder)) },
                            singleLine = true,
                        )
                    },
                )
                item(
                    onClick = { toggleS3PathStyle() },
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_path_style)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_s3_path_style_desc)) },
                    trailingContent = {
                        Switch(
                            checked = s3Config.pathStyle,
                            onCheckedChange = { toggleS3PathStyle() },
                        )
                    },
                )
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_s3_region)) },
                    supportingContent = {
                        Column {
                            DeferredTextField(
                                modifier = Modifier.fillMaxWidth(),
                                value = s3Config.region,
                                onCommit = { updateS3Config(s3Config.copy(region = it)); true },
                                transform = { it.trim() },
                                placeholder = { Text(stringResource(R.string.s3_config_region_placeholder)) },
                                singleLine = true,
                            )
                            Text(
                                text = stringResource(R.string.backup_page_s3_region_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            }

            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_backup_items)) },
                    supportingContent = {
                        S3BackupItemsSelector(
                            allItems = S3Config.BackupItem.entries.toList(),
                            selectedItems = s3Config.items,
                            onChange = { newItems ->
                                updateS3Config(s3Config.copy(items = newItems))
                            },
                        )
                    },
                )
            }
        }

        HorizontalDivider()
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    runWithCommittedFields {
                        vm.runTestS3 { result ->
                            result.onSuccess {
                                toaster.show(
                                    resources.getString(R.string.backup_page_connection_success),
                                    type = ToastType.Success,
                                )
                            }.onFailure { e ->
                                toaster.show(
                                    resources.getString(
                                        R.string.backup_page_connection_failed,
                                        e.message ?: "",
                                    ),
                                    type = ToastType.Error,
                                )
                            }
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.backup_page_test_connection))
            }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                onClick = {
                    vm.loadS3BackupFileItems()
                    showBackupFiles = true
                },
            ) {
                Text(stringResource(R.string.backup_page_restore), maxLines = 1)
            }
            }
            Button(
                onClick = { runWithCommittedFields { startBackup() } },
                enabled = !isBackingUp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isBackingUp) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(18.dp),
                    )
                } else {
                    Icon(HugeIcons.Upload02, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    if (isBackingUp) {
                        stringResource(R.string.backup_page_backing_up)
                    } else {
                        stringResource(R.string.backup_page_backup_now)
                    },
                )
            }
            if (isBackingUp) {
                OutlinedButton(
                    onClick = { vm.cancelActiveBackup() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.backup_page_cancel_operation))
                }
            }
        }
    }

    if (showBackupFiles) {
        ModalBottomSheet(
            onDismissRequest = {
                showBackupFiles = false
            },
            sheetState =
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                ),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.72f)
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    stringResource(R.string.backup_page_s3_backup_files),
                    modifier = Modifier.fillMaxWidth(),
                )
                backupItemsState
                    .onSuccess {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(it.items) { item ->
                                S3BackupItemCard(
                                    item = item,
                                    isRestoring = restoringItemId == item.displayName,
                                    onDelete = {
                                        vm.runDeleteS3BackupFile(item) { state ->
                                            when (state) {
                                                is BackupRunState.Success -> {
                                                    toaster.show(
                                                        resources.getString(R.string.backup_page_delete_success),
                                                        type = ToastType.Success,
                                                    )
                                                }

                                                is BackupRunState.Failed -> {
                                                    toaster.show(
                                                        resources.getString(
                                                            R.string.backup_page_delete_failed,
                                                            state.error?.message ?: "",
                                                        ),
                                                        type = ToastType.Error,
                                                    )
                                                }

                                                else -> {}
                                            }
                                        }
                                    },
                                    onRestore = { restoreItem ->
                                        restoringItemId = restoreItem.displayName
                                        vm.runRestoreFromS3(restoreItem) { state ->
                                            when (state) {
                                                is BackupRunState.Running -> {
                                                    restoringItemId = restoreItem.displayName
                                                }

                                                is BackupRunState.RestoreSucceeded -> {
                                                    restoringItemId = null
                                                    if (state.outcome.isPartial) {
                                                        toaster.show(
                                                            resources.getString(
                                                                R.string.backup_page_restore_partial,
                                                                state.outcome.skippedEntryCount,
                                                                state.outcome.snapshotUndecryptableCredentials,
                                                            ),
                                                            type = ToastType.Warning,
                                                        )
                                                    }
                                                    showBackupFiles = false
                                                    onShowRestartDialog()
                                                }

                                                is BackupRunState.Cancelled -> {
                                                    restoringItemId = null
                                                    toaster.show(
                                                        resources.getString(R.string.backup_page_operation_cancelled),
                                                    )
                                                }

                                                is BackupRunState.NeedsPassword -> {
                                                    restoringItemId = null
                                                    pendingPasswordItem = restoreItem
                                                    pendingPasswordEncFile = state.encFile
                                                    pendingPasswordError = null
                                                }

                                                is BackupRunState.Failed -> {
                                                    restoringItemId = null
                                                    toaster.show(
                                                        resources.getString(
                                                            R.string.backup_page_restore_failed,
                                                            state.error?.message ?: "",
                                                        ),
                                                        type = ToastType.Error,
                                                    )
                                                }
                                                else -> {}
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }.onError {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.backup_page_loading_failed, it.message ?: ""),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }.onLoading {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularWavyProgressIndicator()
                        }
                    }
            }
        }
    }

    // 恢复加密备份需口令：弹输入框
    pendingPasswordItem?.let { item ->
        PasswordPromptDialog(
            onDismiss = {
                pendingPasswordItem = null
                pendingPasswordEncFile = null
                pendingPasswordError = null
            },
            onConfirm = { password ->
                pendingPasswordError = null
                restoringItemId = item.displayName
                vm.runRestoreFromS3WithPassword(
                    item = item,
                    password = password,
                    encFile = pendingPasswordEncFile,
                ) { state ->
                    when (state) {
                        is BackupRunState.Running -> restoringItemId = item.displayName
                        is BackupRunState.RestoreSucceeded -> {
                            restoringItemId = null
                            pendingPasswordItem = null
                            pendingPasswordEncFile = null
                            if (state.outcome.isPartial) {
                                toaster.show(
                                    resources.getString(
                                        R.string.backup_page_restore_partial,
                                        state.outcome.skippedEntryCount,
                                        state.outcome.snapshotUndecryptableCredentials,
                                    ),
                                    type = ToastType.Warning,
                                )
                            }
                            showBackupFiles = false
                            onShowRestartDialog()
                        }
                        is BackupRunState.NeedsPassword -> {
                            restoringItemId = null
                            pendingPasswordError =
                                resources.getString(R.string.backup_page_encryption_wrong_password)
                        }
                        is BackupRunState.Failed -> {
                            restoringItemId = null
                            pendingPasswordItem = null
                            pendingPasswordEncFile = null
                            toaster.show(
                                resources.getString(
                                    R.string.backup_page_restore_failed,
                                    state.error?.message ?: "",
                                ),
                                type = ToastType.Error,
                            )
                        }
                        else -> {}
                    }
                }
            },
            errorMessage = pendingPasswordError,
        )
    }

    // 删除当前配置：与删除备份文件同一确认样式；仅剩一个时按钮已禁用，这里只作兜底。
    RikkaDeleteConfirmDialog(
        show = showDeleteConfigConfirm,
        title = stringResource(R.string.backup_page_delete),
        message = stringResource(
            R.string.backup_delete_s3_config_confirm,
            s3Config.displayName.ifBlank { stringResource(R.string.backup_config_unnamed) },
        ),
        onConfirm = {
            showDeleteConfigConfirm = false
            removeS3Config(s3Config.id)
        },
        onDismiss = { showDeleteConfigConfirm = false },
    )

    // 备份缺口令：弹加密设置框让用户设口令，设好后自动重试备份。
    if (showEncryptionDialog) {
        BackupEncryptionDialog(
            vm = vm,
            onDismiss = { showEncryptionDialog = false },
            onPasswordSaved = { pendingBackupRetryAfterPassword = true },
            showRequiredHint = true,
        )
    }
}

@Composable
private fun BackupStatusCard(
    title: String,
    lastBackupText: String,
    fileSummaryText: String,
) {
    CardGroup {
        item(
            headlineContent = {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            supportingContent = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = lastBackupText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = fileSummaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
        )
    }
}

@Composable
private fun S3BackupItemCard(
    item: S3BackupItem,
    isRestoring: Boolean = false,
    onDelete: (S3BackupItem) -> Unit = {},
    onRestore: (S3BackupItem) -> Unit = {},
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }
    CardGroup {
        item(
            headlineContent = {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            supportingContent = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = item.lastModified.toLocalDateTime(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = item.size.fileSizeToString(),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = {
                                showDeleteConfirm = true
                            },
                            enabled = !isRestoring,
                        ) {
                            Text(
                                stringResource(R.string.backup_page_delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Button(
                            onClick = {
                                onRestore(item)
                            },
                            enabled = !isRestoring,
                        ) {
                            if (isRestoring) {
                                CircularWavyProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                if (isRestoring) {
                                    stringResource(R.string.backup_page_restoring)
                                } else {
                                    stringResource(R.string.backup_page_restore_now)
                                },
                            )
                        }
                    }
                }
            },
        )
    }

    RikkaDeleteConfirmDialog(
        show = showDeleteConfirm,
        title = stringResource(R.string.backup_page_delete),
        message = stringResource(R.string.backup_delete_remote_confirm, item.displayName),
        onConfirm = {
            showDeleteConfirm = false
            onDelete(item)
        },
        onDismiss = { showDeleteConfirm = false },
    )
}

/** 异常链里是否有内存溢出（备份包过大时平台 AES/GCM 会把整包缓冲到堆上）。 */
private fun Throwable?.isOutOfMemory(): Boolean =
    this is OutOfMemoryError || this?.cause?.isOutOfMemory() == true
