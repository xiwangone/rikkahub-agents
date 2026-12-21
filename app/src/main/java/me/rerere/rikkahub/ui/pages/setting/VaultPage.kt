package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import android.provider.OpenableColumns
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.LockKey
import me.rerere.hugeicons.stroke.Shield01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.db.entity.VaultAuditDefaults
import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity
import me.rerere.rikkahub.data.vault.AuditAnomalyDetector
import me.rerere.rikkahub.data.vault.AuditExporter
import me.rerere.rikkahub.data.vault.CredentialPurpose
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultAppLock
import me.rerere.rikkahub.data.vault.VaultBiometric
import me.rerere.rikkahub.data.vault.VaultExporter
import me.rerere.rikkahub.data.vault.countVaultReferences
import me.rerere.rikkahub.data.vault.toQuad
import me.rerere.rikkahub.data.vault.vaultEntryHasBiometricLock
import me.rerere.rikkahub.data.vault.VaultFormats
import me.rerere.rikkahub.data.vault.VaultImportOutcome
import me.rerere.rikkahub.data.vault.VaultPreferences
import me.rerere.rikkahub.data.vault.VaultSessionManager
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.CountState
import me.rerere.rikkahub.ui.components.setting.toCountState
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject
import java.io.BufferedReader
import java.io.InputStreamReader
import androidx.compose.material3.TopAppBar
import me.rerere.rikkahub.data.vault.decryptStoredValue
import me.rerere.rikkahub.data.vault.logAccess
import me.rerere.rikkahub.data.vault.recentAudit
import me.rerere.rikkahub.data.vault.clearAudit
import me.rerere.rikkahub.ui.theme.UiSpacing

/**
 * 安全凭证库（二级设置页，Material 3 Expressive 分组卡片样式）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultPage() {
    val navController = LocalNavController.current
    val repository: CredentialVaultRepository = koinInject()
    val vaultPreferences: VaultPreferences = koinInject()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：Composable 作用域内用 context.getString 会被 lint 判为配置变化后取到过期值。
    val resources = LocalResources.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val passwordRequiredStr = stringResource(R.string.vault_export_password_required)

    // null 表示首次加载中：先显示“计算中…”，而不是先闪一个假的 0。
    var credentialCount by remember { mutableStateOf<Int?>(null) }
    var importResult by remember { mutableStateOf<String?>(null) }
    var importPassword by remember { mutableStateOf("") }
    var showClearDialog by remember { mutableStateOf(false) }
    // 清空确认框的引用计数：null = 还没查到/查不到（如实显示未知，不假装 0 处）
    var clearRefCount by remember { mutableStateOf<Int?>(null) }
    var exportPassword by remember { mutableStateOf("") }
    var exportResult by remember { mutableStateOf<String?>(null) }
    var exportFormat by remember { mutableStateOf(VaultFormats.FORMAT_VAULT) }
    var backupPassword by remember { mutableStateOf("") }
    var backupResult by remember { mutableStateOf<String?>(null) }
    var auditLogs by remember { mutableStateOf<List<VaultAuditLogEntity>>(emptyList()) }
    var auditFilter by remember { mutableStateOf<String?>(null) }
    var auditActionFilter by remember { mutableStateOf<String?>(null) }
    var auditTimeDays by remember { mutableStateOf(0) }
    val shownAudit =
        remember(auditLogs, auditFilter, auditActionFilter, auditTimeDays) {
            val now = System.currentTimeMillis()
            auditLogs.filter { log ->
                (auditFilter == null || log.credentialName == auditFilter) &&
                    (auditActionFilter == null || log.action == auditActionFilter) &&
                    (auditTimeDays == 0 || log.tsMs >= now - auditTimeDays * 86_400_000L)
            }
        }
    val auditGroups: List<List<VaultAuditLogEntity>> =
        remember(shownAudit) {
            val groups = mutableListOf<MutableList<VaultAuditLogEntity>>()
            shownAudit.forEach { log ->
                val last = groups.lastOrNull()?.lastOrNull()
                if (last != null && last.credentialName == log.credentialName && last.tsMs - log.tsMs < 1500) {
                    groups.last().add(log)
                } else {
                    groups.add(mutableListOf(log))
                }
            }
            groups
        }

    val auditAnomalies = remember(shownAudit) { AuditAnomalyDetector.detect(shownAudit) }

    fun actionNeedsAuth(action: String): Boolean =
        CredentialPurpose.values().any { it.action == action && it.requiresAuthorization }

    var auditExportFormat by remember { mutableStateOf("json") }
    var auditResult by remember { mutableStateOf<String?>(null) }
    val auditExportLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            if (uri != null) {
                val successStr = resources.getString(R.string.vault_audit_export_success)
                val failedStr = resources.getString(R.string.vault_audit_export_failed)
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val text = if (auditExportFormat == "csv") AuditExporter.toCsv(shownAudit) else AuditExporter.toJson(shownAudit)
                            val out = context.contentResolver.openOutputStream(uri)
                                ?: error("Could not open output stream for audit export")
                            out.use { it.write(text.toByteArray()) }
                        }
                        auditResult = formatAuditExportResult(shownAudit.size, null, successStr, failedStr)
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        auditResult = formatAuditExportResult(shownAudit.size, e, successStr, failedStr)
                    }
                }
            }
        }
    var auditRetentionDays by remember { mutableStateOf(VaultAuditDefaults.RETENTION_DAYS.toInt()) }
    var auditCap by remember { mutableStateOf(VaultAuditDefaults.CAP) }
    var auditRollupMinutes by remember { mutableStateOf(VaultAuditDefaults.ROLLUP_MINUTES) }
    LaunchedEffect(Unit) { vaultPreferences.auditRetentionDays.collect { auditRetentionDays = it } }
    LaunchedEffect(Unit) { vaultPreferences.auditCap.collect { auditCap = it } }
    LaunchedEffect(Unit) { vaultPreferences.auditRollupMinutes.collect { auditRollupMinutes = it } }
    var sessionToken by remember { mutableStateOf<String?>(null) }
    var sessionResult by remember { mutableStateOf<String?>(null) }
    val vaultSessionManager: VaultSessionManager = koinInject()
    val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore = koinInject()
    val sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository = koinInject()
    val telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences = koinInject()
    val biometricEnabled by vaultPreferences.biometricEnabled.collectAsState(initial = true)

    val biometricBuffer: BiometricResultBuffer = koinInject()
    var unlocked by remember { mutableStateOf(!biometricEnabled) }
    // 指纹验证进行中：连点会弹两个指纹窗，后完成的那个会覆盖先完成的解锁结果。
    var authenticating by remember { mutableStateOf(false) }
    LaunchedEffect(biometricEnabled) {
        if (biometricEnabled && !unlocked) {
            val ok =
                VaultBiometric.authenticate(
                    context = context,
                    buffer = biometricBuffer,
                    title = context.getString(R.string.vault_biometric_open_title),
                )
            unlocked = ok
        }
    }

    var sessionListState by remember { mutableStateOf<List<me.rerere.rikkahub.data.vault.VaultSessionInfo>>(emptyList()) }

    fun refreshSessionList() {
        scope.launch { sessionListState = vaultSessionManager.listSessions() }
    }

    fun refreshCount() {
        scope.launch { credentialCount = repository.count() }
    }

    fun refreshAudit() {
        scope.launch { auditLogs = repository.recentAudit(100) }
    }

    val timeFmt = remember { java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm", java.util.Locale.getDefault()) }
    fun formatTime(tsMs: Long): String =
        timeFmt.format(java.time.Instant.ofEpochMilli(tsMs).atZone(java.time.ZoneId.systemDefault()))
    // 只在进入页面时查一次：直接写在组合函数体里会在每次重组时都重新发起查询。
    LaunchedEffect(Unit) {
        refreshCount()
        refreshAudit()
    }

    val backupExportLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null && backupPassword.isNotBlank()) {
                val titleStr = context.getString(R.string.vault_biometric_export_title)
                val cancelledStr = context.getString(R.string.vault_export_cancelled)
                val successStr = context.getString(R.string.vault_backup_success)
                val partialStr = resources.getString(R.string.vault_backup_partial)
                val failedStr = context.getString(R.string.vault_export_failed)
                scope.launch {
                    runCatching {
                        val entries = repository.getAll()
                        // Whole-vault backup carries locked entries too: verify
                        // when the global switch is on or any entry/field is locked.
                        if (biometricEnabled || entries.any { vaultEntryHasBiometricLock(it.metaJson) }) {
                            val ok = VaultBiometric.authenticate(context, biometricBuffer, titleStr)
                            if (!ok) {
                                backupResult = cancelledStr
                                return@launch
                            }
                        }
                        val plaintexts =
                            entries.mapNotNull { e ->
                                repository.decryptStoredValue(e)?.let { e.toQuad(it) }
                            }
                        withContext(Dispatchers.IO) {
                            val vaultJson = VaultExporter.exportWithGroups(backupPassword, plaintexts)
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(vaultJson.encodeToByteArray())
                            }
                        }
                        plaintexts.forEach { q ->
                            repository.logAccess(q.name, "backup", "backup")
                        }
                        backupResult =
                            formatVaultBackupResult(
                                plaintexts.size,
                                entries.size - plaintexts.size,
                                successStr,
                                partialStr,
                            )
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        backupResult = failedStr.format(e.message ?: "")
                    }
                }
            }
        }

    val backupRestoreLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null && backupPassword.isNotBlank()) {
                val restoreSuccessStr = context.getString(R.string.vault_backup_restore_success)
                val restorePartialStr = resources.getString(R.string.vault_backup_restore_partial)
                val restoreFailedStr = context.getString(R.string.vault_backup_restore_failed)
                scope.launch {
                    runCatching {
                        val restored =
                            withContext(Dispatchers.IO) {
                                val content =
                                    context.contentResolver.openInputStream(uri)?.use { input ->
                                        BufferedReader(InputStreamReader(input)).use { it.readText() }
                                    } ?: ""
                                VaultExporter.import(content, backupPassword)
                            }
                        var succeeded = 0
                        val failedNames = mutableListOf<String>()
                        restored.forEach { q ->
                            runCatching {
                                repository.save(
                                    CredentialVaultRepository.normalizeName(q.name),
                                    q.plaintext,
                                    q.description,
                                    q.group.ifEmpty { "Other" },
                                    q.publicKey,
                                    type = q.type,
                                    metaJson = q.metaJson,
                                )
                            }.onSuccess { succeeded++ }
                                .onFailure {
                                    if (it is CancellationException) throw it
                                    failedNames += q.name
                                }
                        }
                        backupResult =
                            formatVaultRestoreResult(
                                VaultRestoreOutcome(succeeded, failedNames),
                                restoreSuccessStr,
                                restorePartialStr,
                            )
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        backupResult = restoreFailedStr.format(e.message ?: "")
                    }
                    refreshCount()
                }
            }
        }

    val exportLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
            if (uri != null) {
                val titleStr = context.getString(R.string.vault_biometric_export_title)
                val cancelledStr = context.getString(R.string.vault_export_cancelled)
                val successStr = context.getString(R.string.vault_export_success)
                val partialStr = resources.getString(R.string.vault_export_partial)
                val failedStr = context.getString(R.string.vault_export_failed)
                scope.launch {
                    runCatching {
                        if (exportFormat == VaultFormats.FORMAT_VAULT && exportPassword.isBlank()) {
                            exportResult = passwordRequiredStr
                            return@launch
                        }
                        val entries = repository.getAll()
                        // Every format carries the same plaintext, so the gate
                        // is format-independent: global switch or any lock.
                        if (biometricEnabled || entries.any { vaultEntryHasBiometricLock(it.metaJson) }) {
                            val ok = VaultBiometric.authenticate(context, biometricBuffer, titleStr)
                            if (!ok) {
                                exportResult = cancelledStr
                                return@launch
                            }
                        }
                        val plaintexts =
                            entries.mapNotNull { e ->
                                repository.decryptStoredValue(e)?.let { e.toQuad(it) }
                            }
                        withContext(Dispatchers.IO) {
                            val output =
                                when (exportFormat) {
                                    VaultFormats.FORMAT_CSV -> VaultFormats.toCsv(plaintexts)
                                    VaultFormats.FORMAT_BITWARDEN -> VaultFormats.toBitwarden(plaintexts)
                                    VaultFormats.FORMAT_LOADCREDS -> VaultExporter.toLoadCreds(plaintexts)
                                    else -> VaultExporter.exportWithGroups(exportPassword, plaintexts)
                                }
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(output.encodeToByteArray())
                            }
                        }
                        plaintexts.forEach { q ->
                            repository.logAccess(q.name, "export", "export-$exportFormat")
                        }
                        exportResult =
                            formatVaultExportResult(
                                plaintexts.size,
                                exportFormat,
                                entries.size - plaintexts.size,
                                successStr,
                                partialStr,
                            )
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        exportResult = failedStr.format(e.message ?: "")
                    }
                }
            }
        }

    val importLauncher =
        rememberSafeLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                scope.launch {
                    runCatching {
                        val content =
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    BufferedReader(InputStreamReader(input)).use { it.readText() }
                                } ?: ""
                            }
                        val displayName =
                            runCatching {
                                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                                    if (cursor.moveToFirst()) {
                                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                        if (nameIndex >= 0) cursor.getString(nameIndex) else null
                                    } else {
                                        null
                                    }
                                }
                            }.getOrNull() ?: uri.lastPathSegment
                        when (val outcome = repository.importFromContent(content, displayName, importPassword)) {
                            is VaultImportOutcome.Success -> {
                                val result = outcome.result
                                importResult =
                                    resources.getString(R.string.vault_import_success, result.imported, result.parsed) +
                                        if (result.overwrittenDifferentValue.isNotEmpty()) {
                                            "\n" + resources.getString(
                                                R.string.vault_import_overwritten,
                                                result.overwrittenDifferentValue.size,
                                            )
                                        } else {
                                            ""
                                        }
                            }

                            VaultImportOutcome.Unrecognized ->
                                importResult = resources.getString(R.string.vault_import_unrecognized)

                            VaultImportOutcome.PasswordRequired ->
                                importResult = resources.getString(R.string.vault_export_password_required)

                            VaultImportOutcome.WrongPasswordOrCorrupt ->
                                importResult = resources.getString(R.string.vault_import_wrong_password)
                        }
                    }.onFailure { e ->
                        if (e is CancellationException) throw e
                        importResult = resources.getString(R.string.vault_import_failed, e.message ?: "")
                    }
                    refreshCount()
                }
            }
        }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.setting_vault_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        if (unlocked) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().imePadding(),
                contentPadding = padding + PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
            ) {
                item {
                    CardGroup {
                        item(
                            onClick = { navController.navigate(Screen.VaultCredentials) },
                            leadingContent = {
                                CardGroupIcon(
                                    icon = HugeIcons.Key01,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            },
                            headlineContent = {
                                when (val countState = credentialCount.toCountState()) {
                                    CountState.Loading -> Text(stringResource(R.string.calculating))
                                    is CountState.Ready -> Text(
                                        stringResource(R.string.vault_credential_count, countState.count),
                                    )
                                }
                            },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.inline)) {
                                    Text(stringResource(R.string.vault_page_intro))
                                    Button(onClick = { navController.navigate(Screen.VaultCredentials) }) {
                                        Text(stringResource(R.string.vault_manage_credentials))
                                    }
                                }
                            },
                        )
                    }
                }

                item {
                    var hasAppPin by remember { mutableStateOf<Boolean?>(null) }
                    var pinDialogShown by remember { mutableStateOf(false) }
                    var clearDialogShown by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) { hasAppPin = VaultAppLock.hasPin(context) }

                    CardGroup(
                        title = { Text(stringResource(R.string.vault_fingerprint_title)) },
                    ) {
                        switchItem(
                            checked = biometricEnabled,
                            onCheckedChange = { scope.launch { vaultPreferences.setBiometricEnabled(it) } },
                            leadingContent = { CardGroupIcon(HugeIcons.Shield01) },
                            headlineContent = { Text(stringResource(R.string.vault_fingerprint_desc)) },
                            supportingContent = { Text(stringResource(R.string.vault_fingerprint_plan)) },
                        )
                        item(
                            leadingContent = { CardGroupIcon(HugeIcons.LockKey) },
                            headlineContent = { Text(stringResource(R.string.vault_applock_title)) },
                            supportingContent = { Text(stringResource(R.string.vault_applock_desc)) },
                            trailingContent = {
                                Row {
                                    when (hasAppPin) {
                                        false ->
                                            TextButton(onClick = { pinDialogShown = true }) {
                                                Text(stringResource(R.string.vault_applock_set))
                                            }
                                        true -> {
                                            TextButton(onClick = { pinDialogShown = true }) {
                                                Text(stringResource(R.string.vault_applock_change))
                                            }
                                            TextButton(onClick = { clearDialogShown = true }) {
                                                Text(stringResource(R.string.vault_applock_clear))
                                            }
                                        }
                                        else -> {}
                                    }
                                }
                            },
                        )
                    }

                    if (pinDialogShown) {
                        var pinInput by remember { mutableStateOf("") }
                        var pinInput2 by remember { mutableStateOf("") }
                        val ok = pinInput.length >= 4 && pinInput == pinInput2
                        AlertDialog(
                            onDismissRequest = { pinDialogShown = false },
                            title = { Text(stringResource(R.string.vault_pin_setup_title)) },
                            text = {
                                ScrollableDialogContent {
                                    SettingTextField(
                                        value = pinInput,
                                        onValueChange = { pinInput = it },
                                        label = { Text(stringResource(R.string.vault_pin_hint)) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
                                    )
                                    if (pinInput.isNotEmpty() && pinInput.length < 4) {
                                        Text(
                                            stringResource(R.string.vault_pin_too_short),
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    SettingTextField(
                                        value = pinInput2,
                                        onValueChange = { pinInput2 = it },
                                        label = { Text(stringResource(R.string.vault_pin_confirm_hint)) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
                                    )
                                    if (pinInput2.isNotEmpty() && pinInput2 != pinInput) {
                                        Text(
                                            stringResource(R.string.vault_pin_mismatch),
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    enabled = ok,
                                    onClick = {
                                        scope.launch {
                                            VaultAppLock.setPin(context, pinInput)
                                            hasAppPin = true
                                            pinDialogShown = false
                                        }
                                    },
                                ) { Text(stringResource(R.string.vault_pin_confirm)) }
                            },
                            dismissButton = {
                                TextButton(onClick = { pinDialogShown = false }) {
                                    Text(stringResource(R.string.vault_pin_cancel))
                                }
                            },
                        )
                    }
                    if (clearDialogShown) {
                        AlertDialog(
                            onDismissRequest = { clearDialogShown = false },
                            title = { Text(stringResource(R.string.vault_applock_clear)) },
                            text = { Text(stringResource(R.string.vault_applock_clear_confirm)) },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            VaultAppLock.clearPin(context)
                                            hasAppPin = false
                                            clearDialogShown = false
                                        }
                                    },
                                ) { Text(stringResource(R.string.vault_applock_clear)) }
                            },
                            dismissButton = {
                                TextButton(onClick = { clearDialogShown = false }) {
                                    Text(stringResource(R.string.vault_pin_cancel))
                                }
                            },
                        )
                    }
                }

                item {
                    VaultSessionSection(
                        vaultSessionManager = vaultSessionManager,
                        biometricEnabled = biometricEnabled,
                        biometricBuffer = biometricBuffer,
                        sessionToken = sessionToken,
                        onSessionTokenChange = { sessionToken = it },
                        sessionResult = sessionResult,
                        onSessionResultChange = { sessionResult = it },
                        sessionListState = sessionListState,
                        onRefreshSessionList = ::refreshSessionList,
                    )
                }

                item {
                    VaultAuditAndBackupSection(
                        shownAudit = shownAudit,
                        auditGroups = auditGroups,
                        auditAnomalies = auditAnomalies,
                        auditFilter = auditFilter,
                        onAuditFilterChange = { auditFilter = it },
                        auditActionFilter = auditActionFilter,
                        onAuditActionFilterChange = { auditActionFilter = it },
                        auditTimeDays = auditTimeDays,
                        onAuditTimeDaysChange = { auditTimeDays = it },
                        auditRetentionDays = auditRetentionDays,
                        auditCap = auditCap,
                        auditRollupMinutes = auditRollupMinutes,
                        auditResult = auditResult,
                        onExportAudit = { fmt ->
                            auditExportFormat = fmt
                            auditExportLauncher.launch("vault-audit-${System.currentTimeMillis()}.$fmt")
                        },
                        onClearAuditConfirmed = {
                            repository.clearAudit()
                            refreshAudit()
                        },
                        importPassword = importPassword,
                        onImportPasswordChange = { importPassword = it },
                        onLaunchImport = {
                            importLauncher.launch(arrayOf("text/plain", "application/octet-stream", "*/*"))
                        },
                        importResult = importResult,
                        exportFormat = exportFormat,
                        onExportFormatSelect = { fmt ->
                            exportFormat = fmt
                            exportResult = null
                        },
                        exportPassword = exportPassword,
                        onExportPasswordChange = { exportPassword = it },
                        onLaunchExport = {
                            if (exportFormat == VaultFormats.FORMAT_VAULT && exportPassword.isBlank()) {
                                exportResult = passwordRequiredStr
                            } else {
                                val suffix =
                                    when (exportFormat) {
                                        VaultFormats.FORMAT_CSV -> ".csv"
                                        VaultFormats.FORMAT_BITWARDEN -> ".json"
                                        VaultFormats.FORMAT_LOADCREDS -> ".sh"
                                        else -> ".vault"
                                    }
                                exportLauncher.launch("RikkaHub-Agents-Vault-${System.currentTimeMillis()}$suffix")
                            }
                        },
                        exportResult = exportResult,
                        backupPassword = backupPassword,
                        onBackupPasswordChange = { backupPassword = it },
                        onLaunchBackupExport = { msg ->
                            if (backupPassword.isBlank()) {
                                backupResult = msg
                            } else {
                                backupExportLauncher.launch("RikkaHub-Agents-Vault-Backup-${System.currentTimeMillis()}.vault")
                            }
                        },
                        onLaunchBackupRestore = {
                            backupRestoreLauncher.launch(arrayOf("application/json", "*/*"))
                        },
                        backupResult = backupResult,
                        onShowClearDialog = {
                            showClearDialog = true
                            clearRefCount = null
                            scope.launch {
                                clearRefCount = runCatching {
                                    countVaultReferences(
                                        names = repository.getAll().map { it.name }.toSet(),
                                        settingsStore = settingsStore,
                                        sshHostRepository = sshHostRepository,
                                        telegramBotPreferences = telegramBotPreferences,
                                    )
                                }.getOrNull()
                            }
                        },
                        actionNeedsAuth = ::actionNeedsAuth,
                        formatTime = ::formatTime,
                    )
                }
            }
        } else {
            Column(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CardGroupIcon(
                    icon = HugeIcons.LockKey,
                    containerSize = 56.dp,
                    iconSize = 28.dp,
                )
                Text(
                    text = stringResource(R.string.vault_biometric_locked_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
                val biometricOpenTitle = stringResource(R.string.vault_biometric_open_title)
                Button(
                    enabled = !authenticating,
                    onClick = {
                        if (authenticating) return@Button
                        authenticating = true
                        scope.launch {
                            try {
                                val ok =
                                    VaultBiometric.authenticate(
                                        context = context,
                                        buffer = biometricBuffer,
                                        title = biometricOpenTitle,
                                    )
                                unlocked = ok
                            } finally {
                                authenticating = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.vault_biometric_unlock)) }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.vault_clear_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                    Text(stringResource(R.string.vault_clear_confirm_text))
                    val refCount = clearRefCount
                    Text(
                        if (refCount != null) {
                            stringResource(R.string.vault_clear_ref_count, refCount)
                        } else {
                            stringResource(R.string.vault_clear_ref_unknown)
                        },
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        scope.launch {
                            repository.clearAll()
                            refreshCount()
                            refreshAudit()
                        }
                    },
                ) { Text(stringResource(R.string.vault_clear), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(stringResource(R.string.vault_cancel))
                }
            },
        )
    }
}

internal fun auditCountSuffix(count: Int): String = if (count > 1) " ×$count" else ""

/** 凭证库备份恢复逐条保存的结果：成功数与失败条目名。 */
internal data class VaultRestoreOutcome(
    val succeeded: Int,
    val failedNames: List<String>,
) {
    val total: Int get() = succeeded + failedNames.size
    val hasFailures: Boolean get() = failedNames.isNotEmpty()
}

/**
 * 恢复结果文案：全部成功沿用成功文案；有失败时报"恢复了 N 条，M 条失败"，并在下一行附
 * 失败条目名（最多 [maxFailedNames] 个，超出以省略号收尾）。
 */
internal fun formatVaultRestoreResult(
    outcome: VaultRestoreOutcome,
    successTemplate: String,
    partialTemplate: String,
    maxFailedNames: Int = 5,
): String {
    if (!outcome.hasFailures) return successTemplate.format(outcome.total)
    val shown = outcome.failedNames.take(maxFailedNames)
    val names = shown.joinToString(", ") + if (outcome.failedNames.size > maxFailedNames) "…" else ""
    return partialTemplate.format(outcome.succeeded, outcome.failedNames.size) + "\n" + names
}

/**
 * 备份导出结果文案：全部可解密沿用成功文案；有条目无法解密时报"备份了 N 条，M 条无法解密已跳过"。
 */
internal fun formatVaultBackupResult(
    exported: Int,
    skipped: Int,
    successTemplate: String,
    partialTemplate: String,
): String =
    if (skipped == 0) successTemplate.format(exported) else partialTemplate.format(exported, skipped)

/**
 * 通用导出结果文案：与 [formatVaultBackupResult] 同口径，成功文案多一个格式参数。
 */
internal fun formatVaultExportResult(
    exported: Int,
    format: String,
    skipped: Int,
    successTemplate: String,
    partialTemplate: String,
): String =
    if (skipped == 0) successTemplate.format(exported, format) else partialTemplate.format(exported, format, skipped)

/**
 * 审计导出结果文案：写盘成功报条数；失败报原因（与备份导出同口径，失败也必须有说法）。
 */
internal fun formatAuditExportResult(
    entryCount: Int,
    error: Throwable?,
    successTemplate: String,
    failedTemplate: String,
): String =
    if (error == null) successTemplate.format(entryCount)
    else failedTemplate.format(error.message ?: "")
