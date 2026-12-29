package me.rerere.rikkahub.ui.pages.backup.tabs

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract

import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import android.content.res.Resources
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.File01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.BackupCorruptException
import me.rerere.rikkahub.data.sync.BackupProgress
import me.rerere.rikkahub.data.sync.BackupProgressStage
import me.rerere.rikkahub.data.sync.BackupNeedsPasswordException
import me.rerere.rikkahub.data.sync.MigrationManifestVersionException
import me.rerere.rikkahub.data.sync.NotMigrationPackageException
import me.rerere.rikkahub.data.sync.copyToCancellable
import me.rerere.rikkahub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.StickyHeader
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.backup.keyboardSettingsBackupErrorRes
import me.rerere.rikkahub.ui.pages.backup.WebDavBackupItemsSelector
import me.rerere.rikkahub.ui.pages.backup.components.PasswordPromptDialog
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private const val TAG = "ImportExportTab"

private data class PendingPasswordRequest(
    val mode: String, // "local", "migration", "cloud_migration"
    val file: File?,
    val cloudItem: WebDavBackupItem? = null,
)

@Composable
fun ImportExportTab(
    vm: BackupVM,
    onShowRestartDialog: () -> Unit,
) {
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：直接 LocalContext.current.getString 会被 lint 的
    // LocalContextGetResourceValueCall 判为「配置变化后可能返回过期值」（本项目其余页面同此写法）。
    val resources = LocalResources.current
    val selectedBackupItems by vm.localBackupItems.collectAsStateWithLifecycle()
    val lastRollback by vm.lastMigrationRollback.collectAsStateWithLifecycle()
    val activeProgress by vm.activeProgress.collectAsStateWithLifecycle()
    var isUploading by remember { mutableStateOf(false) }
    var showCloudConfirm by remember { mutableStateOf<WebDavBackupItem?>(null) }
    var showRollbackConfirm by remember { mutableStateOf(false) }
    val migrationCloudItems by vm.migrationCloudItems.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadMigrationCloudItems() }
    var isExporting by remember { mutableStateOf(false) }
    var isRestoring by remember { mutableStateOf(false) }
    var showImportConfirmDialog by remember { mutableStateOf(false) }
    var pendingPasswordReq by remember { mutableStateOf<PendingPasswordRequest?>(null) }
    var pendingPasswordError by remember { mutableStateOf<String?>(null) }

    // 导入类型：local 为本地备份，chatbox 为 Chatbox 导入，cherry 为 Cherry Studio 导入，migration 为迁移包
    var importType by remember { mutableStateOf("local") }

    // 导出类型：local 为本地备份，migration 为迁移包（跨设备）
    var exportType by remember { mutableStateOf("local") }

    // 创建文件保存的launcher
    val createDocumentLauncher = rememberSafeLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        uri?.let { targetUri ->
            vm.launchLocalTransfer(
                onCancelled = {
                    isExporting = false
                    scope.launch(Dispatchers.IO) {
                        deleteExportTargetSafely(context, targetUri)
                    }
                    toaster.show(
                        resources.getString(R.string.backup_page_operation_cancelled),
                        type = ToastType.Warning,
                    )
                },
            ) { onProgress ->
                withContext(Dispatchers.Main) { isExporting = true }
                runCatching {
                    // 导出文件（迁移包与常规包共用「写到用户选定位置」这一步）
                    onProgress(BackupProgress(BackupProgressStage.PACKAGING))
                    val migrationResult = if (exportType == "migration") vm.exportMigrationPackage() else null
                    val localResult = if (migrationResult == null) vm.exportToFile() else null
                    val exportFile = migrationResult?.file ?: localResult!!.file

                    // Copy to the user-picked location on IO with progress/cancellation; always clean up the temp file.
                    try {
                        withContext(Dispatchers.IO) {
                            val totalBytes = exportFile.length()
                            val outputStream = context.contentResolver.openOutputStream(targetUri)
                                ?: error("Unable to open target output stream")
                            outputStream.use { out ->
                                FileInputStream(exportFile).use { inputStream ->
                                    inputStream.copyToCancellable(
                                        out = out,
                                        stage = BackupProgressStage.UPLOADING,
                                        totalBytes = totalBytes,
                                        onProgress = onProgress,
                                    )
                                }
                            }
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) {
                            if (exportFile.exists()) exportFile.delete()
                        }
                    }

                    val undecryptable = localResult?.stats?.undecryptableCredentials ?: 0
                    val keyboardError = migrationResult?.keyboardSettingsError
                        ?: localResult?.stats?.keyboardSettingsError
                    if (keyboardError != null) {
                        toaster.show(
                            resources.getString(
                                keyboardSettingsBackupErrorRes(keyboardError),
                            ),
                            type = ToastType.Warning,
                        )
                    }
                    toaster.show(
                        when {
                            migrationResult != null -> resources.getString(
                                R.string.backup_page_migration_export_success,
                                migrationResult.credentialCount,
                            )

                            undecryptable > 0 -> resources.getString(
                                R.string.backup_page_backup_success_partial_credentials,
                                undecryptable,
                            )

                            else -> resources.getString(R.string.backup_page_backup_success)
                        },
                        type = if (undecryptable > 0) ToastType.Warning else ToastType.Success,
                    )
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    withContext(Dispatchers.IO) {
                        deleteExportTargetSafely(context, targetUri)
                    }
                    AppLog.e(TAG, "export backup failed", e)
                    toaster.show(
                        if (exportType == "migration" && e is IllegalStateException) {
                            // 含明文密钥的包必须加密后才能导出
                            resources.getString(R.string.backup_page_migration_need_encryption)
                        } else {
                            resources.getString(R.string.backup_page_export_failed, e.message ?: "")
                        },
                        type = ToastType.Error,
                    )
                }
                isExporting = false
            }
        }
    }

    // 创建文件选择的launcher
    val openDocumentLauncher = rememberSafeLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let { sourceUri ->
            scope.launch {
                isRestoring = true
                runCatching {
                    when (importType) {
                        "local" -> {
                            val tempFile =
                                File(context.cacheDir, "temp_restore_${System.currentTimeMillis()}.zip")
                            var keepForPassword = false
                            try {
                                withContext(Dispatchers.IO) {
                                    context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                                        FileOutputStream(tempFile).use { outputStream ->
                                            inputStream.copyTo(outputStream, bufferSize = 1 shl 16)
                                        }
                                    }
                                }
                                val outcome = vm.restoreFromLocalFile(tempFile)
                                if (outcome.isPartial) {
                                    toaster.show(
                                        resources.getString(
                                            R.string.backup_page_restore_partial,
                                            outcome.skippedEntryCount,
                                            outcome.snapshotUndecryptableCredentials,
                                        ),
                                        type = ToastType.Warning,
                                    )
                                }
                            } catch (e: BackupNeedsPasswordException) {
                                keepForPassword = true
                                pendingPasswordReq = PendingPasswordRequest(mode = "local", file = e.encFile ?: tempFile)
                                pendingPasswordError = null
                                throw e
                            } finally {
                                if (!keepForPassword && tempFile.exists()) {
                                    withContext(Dispatchers.IO) { tempFile.delete() }
                                }
                            }
                        }

                        "chatbox" -> {
                            val tempFile =
                                File(context.cacheDir, "temp_chatbox_${System.currentTimeMillis()}.zip")
                            try {
                                withContext(Dispatchers.IO) {
                                    context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                                        FileOutputStream(tempFile).use { outputStream ->
                                            inputStream.copyTo(outputStream, bufferSize = 1 shl 16)
                                        }
                                    }
                                }
                                vm.restoreFromChatBox(tempFile)
                            } finally {
                                withContext(Dispatchers.IO) { tempFile.delete() }
                            }
                        }

                        "cherry" -> {
                            val tempFile =
                                File(context.cacheDir, "temp_cherry_${System.currentTimeMillis()}.zip")
                            try {
                                withContext(Dispatchers.IO) {
                                    context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                                        FileOutputStream(tempFile).use { outputStream ->
                                            inputStream.copyTo(outputStream, bufferSize = 1 shl 16)
                                        }
                                    }
                                }
                                vm.restoreFromCherryStudio(tempFile)
                            } finally {
                                withContext(Dispatchers.IO) { tempFile.delete() }
                            }
                        }

                        "migration" -> {
                            val tempFile =
                                File(context.cacheDir, "temp_migration_${System.currentTimeMillis()}.zip")
                            var keepForPassword = false
                            try {
                                withContext(Dispatchers.IO) {
                                    context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                                        FileOutputStream(tempFile).use { outputStream ->
                                            inputStream.copyTo(outputStream, bufferSize = 1 shl 16)
                                        }
                                    }
                                }
                                val result = vm.importMigrationPackage(tempFile)
                                toaster.show(
                                    resources.getString(
                                        R.string.backup_page_migration_import_success,
                                        result.credentialsImported,
                                        result.credentialsSkipped,
                                    ),
                                    type = ToastType.Success,
                                )
                                toaster.show(
                                    resources.getString(R.string.backup_page_migration_rootfs_hint),
                                    type = ToastType.Info,
                                )
                            } catch (e: BackupNeedsPasswordException) {
                                keepForPassword = true
                                pendingPasswordReq = PendingPasswordRequest(mode = "migration", file = e.encFile ?: tempFile)
                                pendingPasswordError = null
                                throw e
                            } finally {
                                if (!keepForPassword && tempFile.exists()) {
                                    withContext(Dispatchers.IO) { tempFile.delete() }
                                }
                            }
                        }
                    }

                    // 迁移包分支已给出更详细的提示（含覆盖条数），不再重复
                    if (importType != "migration") {
                        toaster.show(
                            resources.getString(R.string.backup_page_restore_success),
                            type = ToastType.Success,
                        )
                    }
                    onShowRestartDialog()
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    if (e !is BackupNeedsPasswordException) {
                        AppLog.e(TAG, "import backup failed", e)
                        toaster.show(
                            resources.getString(R.string.backup_page_restore_failed, restoreFailureMessage(resources, e)),
                            type = ToastType.Error,
                        )
                    }
                }
                isRestoring = false
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = PaddingValues(16.dp),
    ) {
        stickyHeader {
            StickyHeader {
                Text(stringResource(R.string.backup_page_local_backup_export))
            }
        }

        item {
            CardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_page_backup_items)) },
                    supportingContent = {
                        WebDavBackupItemsSelector(
                            allItems = WebDavConfig.BackupItem.entries.toList(),
                            selectedItems = selectedBackupItems,
                            onChange = { vm.updateLocalBackupItems(it) },
                        )
                    },
                )
                item(
                    onClick = if (!isExporting) {
                        {
                            exportType = "local"
                            val timestamp = LocalDateTime.now()
                                .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                            createDocumentLauncher.launch("rikkahub_backup_$timestamp.zip")
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_local_backup_export)) },
                    supportingContent = {
                        Text(
                            if (isExporting) {
                                stringResource(R.string.backup_page_exporting)
                            } else {
                                stringResource(R.string.backup_page_export_desc)
                            }
                        )
                    },
                    leadingContent = {
                        if (isExporting) {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.File01, null)
                        }
                    },
                    trailingContent = if (isExporting || activeProgress != null) {
                        {
                            TextButton(onClick = { vm.cancelActiveBackup() }) {
                                Text(stringResource(R.string.backup_page_cancel_operation))
                            }
                        }
                    } else null,
                )

                item(
                    onClick = if (!isRestoring) {
                        {
                            importType = "local"
                            showImportConfirmDialog = true
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_local_backup_import)) },
                    supportingContent = {
                        Text(
                            if (isRestoring) {
                                stringResource(R.string.backup_page_importing)
                            } else {
                                stringResource(R.string.backup_page_import_desc)
                            }
                        )
                    },
                    leadingContent = {
                        if (isRestoring) {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.FileImport, null)
                        }
                    },
                )
            }
        }

        stickyHeader {
            StickyHeader {
                Text(stringResource(R.string.backup_page_migration_section))
            }
        }

        item {
            CardGroup {
                item(
                    onClick = if (!isExporting) {
                        {
                            exportType = "migration"
                            val timestamp = LocalDateTime.now()
                                .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                            createDocumentLauncher.launch("rikkahub_migration_$timestamp.zip")
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_migration_export)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_migration_export_desc)) },
                    leadingContent = {
                        if (isExporting) {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.File01, null)
                        }
                    },
                )
                item(
                    onClick = if (!isRestoring) {
                        {
                            importType = "migration"
                            showImportConfirmDialog = true
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_migration_import)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_migration_import_desc)) },
                    leadingContent = {
                        if (isRestoring) {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.FileImport, null)
                        }
                    },
                )
                item(
                    onClick = if (!isUploading && !isRestoring) {
                        {
                            isUploading = true
                            scope.launch {
                                runCatching { vm.exportMigrationToWebDav() }
                                    .onSuccess { result ->
                                        result.keyboardSettingsError?.let { keyboardError ->
                                            toaster.show(
                                                resources.getString(
                                                    keyboardSettingsBackupErrorRes(keyboardError),
                                                ),
                                                type = ToastType.Warning,
                                            )
                                        }
                                        toaster.show(
                                            resources.getString(
                                                R.string.backup_page_migration_cloud_uploaded,
                                                result.credentialCount,
                                            ),
                                            type = ToastType.Success,
                                        )
                                        vm.loadMigrationCloudItems()
                                    }
                                    .onFailure { e ->
                                        if (e is CancellationException) throw e
                                        toaster.show(
                                            resources.getString(R.string.backup_page_restore_failed, restoreFailureMessage(resources, e)),
                                            type = ToastType.Error,
                                        )
                                    }
                                isUploading = false
                            }
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_migration_cloud_upload)) },
                    leadingContent = {
                        if (isUploading) {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.File01, null)
                        }
                    },
                )
                // 最近一次迁移导入前的回滚点（导入后重启也能找回）：点进确认后恢复，
                // 右侧删除仅删回滚点本身。没有回滚点时不显示。
                lastRollback?.let { rollbackFile ->
                    item(
                        onClick = if (!isRestoring) {
                            { showRollbackConfirm = true }
                        } else null,
                        headlineContent = { Text(stringResource(R.string.backup_page_migration_rollback)) },
                        supportingContent = {
                            Text("${rollbackFile.name} · ${rollbackFile.length().fileSizeToString()}")
                        },
                        leadingContent = {
                            if (isRestoring) {
                                CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                            } else {
                                Icon(HugeIcons.Refresh01, null)
                            }
                        },
                        trailingContent = {
                            IconButton(onClick = { vm.deleteMigrationRollback() }) {
                                Icon(
                                    HugeIcons.Delete01,
                                    contentDescription = stringResource(R.string.backup_page_migration_rollback_delete),
                                )
                            }
                        },
                    )
                }
            }
        }

        // 云端迁移包（migration_ 前缀，跨机可解形态；上传后云端只保留最新一份）
        if (migrationCloudItems is UiState.Error) {
            item {
                CardGroup {
                    item {
                        Text(
                            (migrationCloudItems as UiState.Error).error.message ?: "error",
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        if (migrationCloudItems is UiState.Success) {
            val cloudList = (migrationCloudItems as UiState.Success<List<WebDavBackupItem>>).data
            if (cloudList.isNotEmpty()) {
                item {
                    CardGroup {
                        cloudList.forEach { cloudItem ->
                            item(
                                onClick = if (!isRestoring) {
                                    { showCloudConfirm = cloudItem }
                                } else null,
                                headlineContent = { Text(cloudItem.displayName) },
                                supportingContent = {
                                    Text("${cloudItem.size.fileSizeToString()} · ${cloudItem.lastModified.toString().take(16)}")
                                },
                            )
                        }
                    }
                }
            }
        }

        stickyHeader {
            StickyHeader {
                Text(stringResource(R.string.backup_page_import_from_other_app))
            }
        }

        item {
            CardGroup {
                item(
                    onClick = if (!isRestoring) {
                        {
                            importType = "chatbox"
                            openDocumentLauncher.launch(arrayOf("application/zip"))
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_import_from_chatbox)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_chatbox_desc)) },
                    leadingContent = {
                        if (isRestoring && importType == "chatbox") {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.FileImport, null)
                        }
                    },
                )

                item(
                    onClick = if (!isRestoring) {
                        {
                            importType = "cherry"
                            openDocumentLauncher.launch(arrayOf("application/zip"))
                        }
                    } else null,
                    headlineContent = { Text(stringResource(R.string.backup_page_import_from_cherry_studio)) },
                    supportingContent = { Text(stringResource(R.string.backup_page_import_cherry_studio_desc)) },
                    leadingContent = {
                        if (isRestoring && importType == "cherry") {
                            CircularWavyProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(HugeIcons.FileImport, null)
                        }
                    },
                )
            }
        }
    }

    if (showImportConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showImportConfirmDialog = false },
            title = {
                Text(
                    stringResource(
                        if (importType == "migration") {
                            R.string.backup_page_migration_import
                        } else {
                            R.string.backup_page_local_backup_import
                        },
                    ),
                )
            },
            text = {
                Text(
                    stringResource(
                        if (importType == "migration") {
                            R.string.backup_page_migration_import_confirm
                        } else {
                            R.string.backup_page_import_overwrite_confirm
                        },
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showImportConfirmDialog = false
                        // 迁移包保留自己的分支；其余入口维持既有行为（local）
                        importType = if (importType == "migration") "migration" else "local"
                        // 兼容 .zip 与 .zip.enc / .enc 加密容器选择
                        openDocumentLauncher.launch(
                            arrayOf("application/zip", "application/octet-stream", "*/*"),
                        )
                    },
                ) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportConfirmDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    showCloudConfirm?.let { cloudItem ->
        AlertDialog(
            onDismissRequest = { showCloudConfirm = null },
            title = { Text(stringResource(R.string.backup_page_migration_import)) },
            text = { Text(stringResource(R.string.backup_page_migration_import_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showCloudConfirm = null
                    isRestoring = true
                    scope.launch {
                        runCatching { vm.importMigrationFromWebDav(cloudItem) }
                            .onSuccess { result ->
                                toaster.show(
                                    resources.getString(
                                        R.string.backup_page_migration_import_success,
                                        result.credentialsImported,
                                        result.credentialsSkipped,
                                    ),
                                    type = ToastType.Success,
                                )
                                // 工作区文件不随包：导入后提醒重装 rootfs
                                toaster.show(
                                    resources.getString(R.string.backup_page_migration_rootfs_hint),
                                    type = ToastType.Info,
                                )
                                onShowRestartDialog()
                            }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                if (e is BackupNeedsPasswordException) {
                                    pendingPasswordReq =
                                        PendingPasswordRequest(
                                            mode = "cloud_migration",
                                            file = e.encFile,
                                            cloudItem = cloudItem,
                                        )
                                    pendingPasswordError = null
                                } else {
                                    toaster.show(
                                        resources.getString(R.string.backup_page_restore_failed, restoreFailureMessage(resources, e)),
                                        type = ToastType.Error,
                                    )
                                }
                            }
                        isRestoring = false
                    }
                }) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showCloudConfirm = null }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    // 恢复回滚点：用迁移导入前的状态覆盖回来，成功后提示重启。
    if (showRollbackConfirm && lastRollback != null) {
        AlertDialog(
            onDismissRequest = { showRollbackConfirm = false },
            title = { Text(stringResource(R.string.backup_page_migration_rollback)) },
            text = { Text(stringResource(R.string.backup_page_migration_rollback_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showRollbackConfirm = false
                    isRestoring = true
                    scope.launch {
                        runCatching { vm.restoreMigrationRollback() }
                            .onSuccess {
                                toaster.show(
                                    resources.getString(R.string.backup_page_migration_rollback_restored),
                                    type = ToastType.Success,
                                )
                                onShowRestartDialog()
                            }
                            .onFailure { e ->
                                if (e is CancellationException) throw e
                                toaster.show(
                                    resources.getString(R.string.backup_page_restore_failed, restoreFailureMessage(resources, e)),
                                    type = ToastType.Error,
                                )
                            }
                        isRestoring = false
                    }
                }) {
                    Text(stringResource(R.string.confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRollbackConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    // 换机/新设备未记住口令或口令不一致时，弹出输口令对话框完成导入
    pendingPasswordReq?.let { req ->
        PasswordPromptDialog(
            onDismiss = {
                val f = req.file
                pendingPasswordReq = null
                pendingPasswordError = null
                scope.launch(Dispatchers.IO) {
                    if (f != null && f.exists()) f.delete()
                }
            },
            onConfirm = { password ->
                pendingPasswordError = null
                isRestoring = true
                scope.launch {
                    runCatching {
                        when (req.mode) {
                            "local" -> {
                                val targetFile = requireNotNull(req.file) { "Missing local backup file" }
                                val outcome = vm.restoreFromLocalFile(targetFile, password = password)
                                if (outcome.isPartial) {
                                    toaster.show(
                                        resources.getString(
                                            R.string.backup_page_restore_partial,
                                            outcome.skippedEntryCount,
                                            outcome.snapshotUndecryptableCredentials,
                                        ),
                                        type = ToastType.Warning,
                                    )
                                }
                                withContext(Dispatchers.IO) { if (targetFile.exists()) targetFile.delete() }
                                toaster.show(
                                    resources.getString(R.string.backup_page_restore_success),
                                    type = ToastType.Success,
                                )
                            }

                            "migration" -> {
                                val targetFile = requireNotNull(req.file) { "Missing migration file" }
                                val result = vm.importMigrationPackage(targetFile, password = password)
                                withContext(Dispatchers.IO) { if (targetFile.exists()) targetFile.delete() }
                                toaster.show(
                                    resources.getString(
                                        R.string.backup_page_migration_import_success,
                                        result.credentialsImported,
                                        result.credentialsSkipped,
                                    ),
                                    type = ToastType.Success,
                                )
                                toaster.show(
                                    resources.getString(R.string.backup_page_migration_rootfs_hint),
                                    type = ToastType.Info,
                                )
                            }

                            "cloud_migration" -> {
                                val item = requireNotNull(req.cloudItem) { "Missing cloud migration item" }
                                val result =
                                    vm.importMigrationFromWebDav(
                                        item = item,
                                        password = password,
                                        cachedEncFile = req.file,
                                    )
                                toaster.show(
                                    resources.getString(
                                        R.string.backup_page_migration_import_success,
                                        result.credentialsImported,
                                        result.credentialsSkipped,
                                    ),
                                    type = ToastType.Success,
                                )
                                toaster.show(
                                    resources.getString(R.string.backup_page_migration_rootfs_hint),
                                    type = ToastType.Info,
                                )
                            }
                        }
                    }.onSuccess {
                        pendingPasswordReq = null
                        pendingPasswordError = null
                        onShowRestartDialog()
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        // 结构损坏不是口令错：不要再报"口令错误"让用户反复试口令，
                        // 走下面的失败提示（restoreFailureMessage 会说明文件已损坏）。
                        if (e is BackupNeedsPasswordException ||
                            (e is IllegalArgumentException && e !is BackupCorruptException)
                        ) {
                            pendingPasswordError =
                                resources.getString(R.string.backup_page_encryption_wrong_password)
                        } else {
                            val f = req.file
                            pendingPasswordReq = null
                            pendingPasswordError = null
                            withContext(Dispatchers.IO) { if (f != null && f.exists()) f.delete() }
                            toaster.show(
                                resources.getString(R.string.backup_page_restore_failed, restoreFailureMessage(resources, e)),
                                type = ToastType.Error,
                            )
                        }
                    }
                    isRestoring = false
                }
            },
            errorMessage = pendingPasswordError,
        )
    }
}

/**
 * 恢复/导入失败文案：迁移包的两类错误用字符串资源本地化
 * （版本不兼容时报出包版本与本机支持范围），其余错误沿用原始异常信息。
 */
private fun restoreFailureMessage(resources: Resources, e: Throwable): String =
    when (e) {
        is BackupCorruptException -> resources.getString(R.string.backup_page_backup_corrupt)
        is MigrationManifestVersionException -> resources.getString(
            R.string.backup_page_migration_version_mismatch,
            e.packageVersion,
            e.minSupportedVersion,
            e.maxSupportedVersion,
        )

        is NotMigrationPackageException -> resources.getString(R.string.backup_page_migration_not_package)
        else -> e.message ?: ""
    }

internal fun deleteExportTargetSafely(
    context: Context,
    targetUri: Uri,
): Boolean = runDeleteExportTarget {
    val deletedByDoc = runCatching {
        DocumentsContract.deleteDocument(context.contentResolver, targetUri)
    }.getOrDefault(false)
    deletedByDoc || context.contentResolver.delete(targetUri, null, null) > 0
}

internal fun runDeleteExportTarget(
    deleteAction: () -> Boolean,
): Boolean = runCatching {
    deleteAction()
}.onFailure { err ->
    AppLog.w(TAG, "failed to clean up empty export target", err)
}.getOrDefault(false)
