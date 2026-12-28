package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.Edit02
import androidx.compose.ui.graphics.Shape
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.TextArea
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.vault.CredentialValueSanitizer
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.SshKeyGenerator
import me.rerere.rikkahub.data.vault.CredentialMeta
import me.rerere.rikkahub.data.vault.isVaultEntryBiometricLocked
import me.rerere.rikkahub.data.vault.vaultEditorNeedsBiometric
import me.rerere.rikkahub.data.vault.CredentialNameNormalizer
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.data.vault.SecretGenerator
import me.rerere.rikkahub.data.vault.VaultFileCredential
import me.rerere.rikkahub.data.vault.VaultMultiField
import me.rerere.rikkahub.data.vault.VaultMultiValue
import me.rerere.rikkahub.data.vault.parseExpiryMs
import me.rerere.rikkahub.data.vault.VAULT_PRESETS
import me.rerere.rikkahub.data.vault.applyPresetMeta
import me.rerere.rikkahub.data.vault.applyPresetMetaFillOnly
import me.rerere.rikkahub.data.vault.presetFieldNamesToAdd
import me.rerere.rikkahub.data.vault.vaultPresetById
import me.rerere.rikkahub.data.vault.VaultFileExportFormat
import me.rerere.rikkahub.ui.components.vault.formatVaultFileSize
import me.rerere.rikkahub.data.vault.VaultBiometric
import me.rerere.rikkahub.data.vault.VaultKeyHealth
import me.rerere.rikkahub.data.vault.VaultPreferences
import me.rerere.rikkahub.ui.components.vault.VaultEntryHeadline
import me.rerere.rikkahub.ui.components.vault.vaultGroupLabel
import me.rerere.rikkahub.ui.components.vault.vaultTypeLabel
import me.rerere.rikkahub.ui.components.vault.vaultIconShape
import me.rerere.rikkahub.ui.components.vault.vaultToneColors
import me.rerere.rikkahub.ui.components.vault.VaultTypeMark
import me.rerere.rikkahub.ui.components.vault.vaultTypeDesign
import me.rerere.rikkahub.ui.components.ui.Select
import org.koin.compose.koinInject
import androidx.compose.foundation.layout.heightIn
import me.rerere.rikkahub.data.vault.decryptStoredValue
import me.rerere.rikkahub.data.vault.logAccess
import me.rerere.rikkahub.data.vault.decryptValue
import me.rerere.rikkahub.ui.theme.UiSpacing

/** 编辑器模式：新建 or 编辑已有 */
sealed class EditorMode {
    data class Create(val initialName: String = "") : EditorMode()
    data class Edit(val entry: VaultCredentialEntity) : EditorMode()
}

/** 单条凭证行：名称 + 描述 + 脱敏/明文切换 + 编辑/删除 */
@Composable
internal fun CredentialRow(
    entry: VaultCredentialEntity,
    revealed: Boolean,
    onRevealToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    /** 平铺视图下在名称旁显示的组名（按分组视图下不传）。 */
    groupLabel: String? = null,
    shape: Shape = cardGroupItemShape(0, 1),
) {
    val repository: CredentialVaultRepository = koinInject()
    val vaultPreferences: VaultPreferences = koinInject()
    val biometricBuffer: BiometricResultBuffer = koinInject()
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    // 资源取值走 LocalResources（configuration-aware）：直接 LocalContext.current.getString 会被 lint 的
    // LocalContextGetResourceValueCall 判为「配置变化后可能返回过期值」（本项目其余页面同此写法）。
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var plaintext by remember(entry.id) { mutableStateOf<String?>(null) }
    var biometricEnabled by remember { mutableStateOf(true) }
    // 查看明文指纹验证进行中：连点会弹两个指纹窗，通过两次会把明文开关拨两次（显示又藏回去）。
    var authenticating by remember { mutableStateOf(false) }
    // 导出私钥：弹窗确认后由系统文件选择器选定落地位置
    var exportDialog by remember { mutableStateOf(false) }
    // 描述超长时才给展开入口（默认只显示 2 行）；全文在底部卡片里看
    var descOverflow by remember { mutableStateOf(false) }
    var showDescSheet by remember { mutableStateOf(false) }
    var exportContent by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberSafeLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-pem-file")
    ) { uri ->
        val content = exportContent
        exportContent = null
        if (uri != null && content != null) {
            scope.launch {
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(content.toByteArray(Charsets.UTF_8))
                            out.flush()
                        } ?: error("openOutputStream returned null")
                    }
                }
                    .onFailure { if (it is CancellationException) throw it }
                    .isSuccess
                android.widget.Toast.makeText(
                    context,
                    resources.getString(if (ok) R.string.vault_keyexport_done else R.string.vault_keyexport_failed),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // 文件型导出：zip 包（原文件 + 伴随说明 .md），裸文件不丢上下文
    var fileExportBytes by remember { mutableStateOf<ByteArray?>(null) }
    val fileExportLauncher = rememberSafeLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        val bytes = fileExportBytes
        fileExportBytes = null
        if (uri != null && bytes != null) {
            scope.launch {
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(bytes)
                            out.flush()
                        } ?: error("openOutputStream returned null")
                    }
                    repository.logAccess(entry.name, "manual", "file_export")
                }
                    .onFailure { if (it is CancellationException) throw it }
                    .isSuccess
                android.widget.Toast.makeText(
                    context,
                    resources.getString(if (ok) R.string.vault_file_export_done else R.string.vault_file_export_failed),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // 读取指纹开关
    LaunchedEffect(Unit) {
        vaultPreferences.biometricEnabled.collect { biometricEnabled = it }
    }

    // 需要显示明文时才解密（内存，用完即弃）
    if (revealed && plaintext == null) {
        plaintext = repository.decryptValue(entry)
    }

    // 单条生物识别锁独立于整库开关：整库门关掉时，带锁条目查看/导出仍须验证。
    val entryBiometricLocked = isVaultEntryBiometricLocked(entry.metaJson)

    fun authenticateIfNeeded(onVerified: () -> Unit) {
        if (!biometricEnabled && !entryBiometricLocked) {
            onVerified()
            return
        }
        if (authenticating) return
        authenticating = true
        val appContext = context.applicationContext
        scope.launch {
            try {
                val ok = VaultBiometric.authenticate(
                    context = appContext,
                    buffer = biometricBuffer,
                    title = resStr(resources, R.string.vault_biometric_view_title),
                    subtitle = entry.name,
                )
                if (ok) onVerified()
            } finally {
                authenticating = false
            }
        }
    }

    // 展开前弹指纹门禁（整库开关开启或条目带锁时）；验证通过才真正展开
    fun requestReveal() {
        if (revealed) {
            onRevealToggle()
            return
        }
        authenticateIfNeeded {
            plaintext = null // 强制重新解密
            onRevealToggle()
            scope.launch { repository.logAccess(entry.name, "manual", "view") }
        }
    }

    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = shape,
        color = CustomColors.cardColors.containerColor,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onEdit).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.inline),
        ) {
            val typeDesign = vaultTypeDesign(entry.type)
            val (typeToneContainer, typeToneContent) = vaultToneColors(typeDesign.tone)
            CardGroupIcon(
                icon = typeDesign.icon,
                containerColor = typeToneContainer,
                contentColor = typeToneContent,
                modifier = Modifier.size(40.dp),
                iconSize = 20.dp,
                containerShape = vaultIconShape(typeDesign.shape),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(UiSpacing.micro)) {
                VaultEntryHeadline(
                    entry = entry,
                    nameStyle = MaterialTheme.typography.titleMedium,
                    // 分组视图下面已有组标题，不再重复分组徽标
                    showGroup = groupLabel != null,
                    descriptionLines = 1,
                    onDescriptionClick = if (descOverflow) ({ showDescSheet = true }) else null,
                    onDescriptionOverflowChange = { descOverflow = it },
                )
                // SSH 公钥（明文，公开信息，直接展示；可长按复制）
                if (entry.publicKey.isNotBlank()) {
                    Text(
                        entry.publicKey,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .clickable {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(entry.publicKey))
                                android.widget.Toast.makeText(context, resStr(resources, R.string.vault_pubkey_copied), android.widget.Toast.LENGTH_SHORT).show()
                            },
                    )
                    // 体检入参的私钥 = 已解密到内存的明文（仅在点开小眼睛后可用）；
                    // 未点开时传 null，此时只报公钥侧的形态/结构问题。
                    // 类型不是 SSH 的条目即使带了公钥字段也不送私钥——否则会把别的凭据
                    // 值当成"解析不出的私钥"报出来。
                    val privateKeyForHealth = plaintext.takeIf { entry.type == CredentialType.SSH_KEY }
                    val healthIssues = remember(entry.publicKey, privateKeyForHealth) {
                        VaultKeyHealth.check(entry.publicKey, privateKeyForHealth)
                    }
                    VaultKeyHealthNotes(healthIssues)
                }
                Text(
                    text = if (entry.type == CredentialType.FILE) {
                        val meta = CredentialMeta.decode(entry.metaJson)
                        listOfNotNull(
                            meta["file_name"],
                            meta["file_size"]?.toLongOrNull()?.let { formatVaultFileSize(it) },
                            meta["file_not_after"]?.toLongOrNull()?.let { notAfter ->
                                resources.getString(
                                    R.string.vault_file_not_after,
                                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
                                        .withZone(java.time.ZoneId.systemDefault())
                                        .format(java.time.Instant.ofEpochMilli(notAfter)),
                                )
                            },
                        ).joinToString(" · ")
                    } else if (revealed) {
                        plaintext ?: ""
                    } else {
                        if (entry.valueLength == 0) resources.getString(R.string.vault_placeholder) else "•••••• · " + entry.valueLength
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (revealed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ItemActionMenu(
                actions = buildList {
                    if (entry.type == CredentialType.FILE) {
                        add(
                            ItemAction(
                                text = stringResource(R.string.vault_file_export_action),
                                icon = HugeIcons.Download01,
                                onClick = {
                                    authenticateIfNeeded {
                                        val meta = CredentialMeta.decode(entry.metaJson)
                                        val bytes = repository.decryptValue(entry)
                                            ?.let { VaultFileCredential.decodeValue(it) }
                                        if (bytes == null) {
                                            android.widget.Toast.makeText(
                                                context,
                                                resources.getString(R.string.vault_file_export_failed),
                                                android.widget.Toast.LENGTH_SHORT,
                                            ).show()
                                        } else {
                                            val originalName =
                                                VaultFileExportFormat.suggestedFileName(entry.name, meta)
                                            fileExportBytes = VaultFileExportFormat.exportZipBytes(
                                                originalFileName = originalName,
                                                bytes = bytes,
                                                metadataMarkdown = VaultFileExportFormat.metadataMarkdown(
                                                    entryName = entry.name,
                                                    description = entry.description,
                                                    type = entry.type,
                                                    meta = meta,
                                                    exportedAtMs = System.currentTimeMillis(),
                                                ),
                                            )
                                            fileExportLauncher.launch(entry.name.lowercase() + "-credential.zip")
                                    }
                                    }
                                },
                            )
                        )
                    }
                    if (entry.type == CredentialType.SSH_KEY) {
                        add(
                            ItemAction(
                                text = stringResource(R.string.vault_keyexport_action),
                                icon = HugeIcons.Download01,
                                onClick = { authenticateIfNeeded { exportDialog = true } },
                            )
                        )
                    }
                    if (entry.type != CredentialType.FILE) add(
                        ItemAction(
                            text = stringResource(if (revealed) R.string.vault_hide else R.string.vault_show),
                            icon = if (revealed) HugeIcons.ViewOff else HugeIcons.View,
                            onClick = { requestReveal() },
                        )
                    )
                    add(
                        ItemAction(
                            text = stringResource(R.string.vault_editor_value_label),
                            icon = HugeIcons.Edit02,
                            onClick = onEdit,
                        )
                    )
                    add(
                        ItemAction(
                            text = stringResource(R.string.vault_copy_name),
                            icon = HugeIcons.Copy01,
                            onClick = {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(entry.name))
                                android.widget.Toast.makeText(context, resStr(resources, R.string.vault_name_copied), android.widget.Toast.LENGTH_SHORT).show()
                            },
                        )
                    )
                    add(
                        ItemAction(
                            text = stringResource(R.string.vault_delete),
                            icon = HugeIcons.Delete02,
                            destructive = true,
                            onClick = onDelete,
                        )
                    )
                },
            )
        }
    }

    if (exportDialog) {
        VaultKeyExportDialog(
            entryName = entry.name,
            publicKeyLine = entry.publicKey,
            privateKeyPem = repository.decryptValue(entry).orEmpty(),
            onDismiss = { exportDialog = false },
            onExport = { content, fileName ->
                exportContent = content
                exportDialog = false
                exportLauncher.launch(fileName)
            },
        )
    }

    if (showDescSheet) {
        ModalBottomSheet(onDismissRequest = { showDescSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
            ) {
                SelectionContainer {
                    Text(
                        entry.description,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Button(
                    onClick = {
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(entry.description))
                        android.widget.Toast.makeText(context, resStr(resources, R.string.copied), android.widget.Toast.LENGTH_SHORT).show()
                    },
                ) { Text(stringResource(R.string.copy)) }
            }
        }
    }
}

/**
 * [VaultKeyHealth] 结论的展示：ERROR 用 error 色，WARN 用次级色，无问题不渲染。
 *
 * 只按 [VaultKeyHealth.Issue.code] 取资源文案 —— `Issue.detail` 是排查用的自由文本，
 * 不进界面（否则绕过文案资源化）。
 */
@Composable
internal fun VaultKeyHealthNotes(issues: List<VaultKeyHealth.Issue>) {
    if (issues.isEmpty()) return
    // 同一 code 只留一条，取该 code 下最严重的等级：PUBLIC_FORMAT 可能同时给出
    // 「多余填充」(WARN) 与「无法解码」(ERROR)，后者已经涵盖前者。
    val severityByCode = issues.groupBy { it.code }.map { (code, group) ->
        code to if (group.any { it.severity == VaultKeyHealth.Severity.ERROR }) {
            VaultKeyHealth.Severity.ERROR
        } else {
            VaultKeyHealth.Severity.WARN
        }
    }.toMap()
    Column(
        verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
        modifier = Modifier.padding(top = 2.dp),
    ) {
        Text(
            stringResource(R.string.vault_keyhealth_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (code in VaultKeyHealth.Code.entries) {
            val severity = severityByCode[code] ?: continue
            Text(
                stringResource(vaultKeyHealthIssueRes(code)),
                style = MaterialTheme.typography.bodySmall,
                color = if (severity == VaultKeyHealth.Severity.ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

/**
 * 体检结论 -> 资源文案（按 [VaultKeyHealth.Code] 映射，`Issue.detail` 不进界面）。
 * 普通函数返回资源 id：便于在点击回调里先把 code 存进状态，渲染时再取文案。
 */
private fun vaultKeyHealthIssueRes(code: VaultKeyHealth.Code): Int =
    when (code) {
        VaultKeyHealth.Code.PRIVATE_UNPARSEABLE -> R.string.vault_keyhealth_private_unparseable
        VaultKeyHealth.Code.PUBLIC_FORMAT -> R.string.vault_keyhealth_public_format
        VaultKeyHealth.Code.PUBLIC_STRUCTURE -> R.string.vault_keyhealth_public_structure
        VaultKeyHealth.Code.KEY_MISMATCH -> R.string.vault_keyhealth_key_mismatch
    }

/**
 * 聚焦时把字段滚进可视范围（键盘弹出后不被遮挡）。
 */
@Composable
private fun rememberBringIntoViewModifier(): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    return Modifier
        .bringIntoViewRequester(requester)
        .onFocusChanged { state ->
            if (state.isFocused) scope.launch { requester.bringIntoView() }
        }
}

/** One extra-field editor row, in display order. */
internal data class VaultFieldDraft(
    val name: String = "",
    val value: String = "",
    val expiryText: String = "",
    val biometric: Boolean = false,
)

/**
 * Editor entry point. Editing prefills the main value and every extra field
 * in plaintext, so when the global switch is on or the entry/any field is
 * biometric-locked, verification happens here first — before the content
 * composable (which decrypts) is ever composed. This single gate covers
 * every caller (list card, duplicate dialog, secret-reference field).
 */
@Composable
internal fun CredentialEditorDialog(
    mode: EditorMode,
    existingGroups: List<String>,
    onDismiss: () -> Unit,
    onSave: (oldName: String?, name: String, value: String, description: String, group: String, publicKey: String, type: String, metaJson: String) -> Unit,
) {
    val editEntry = (mode as? EditorMode.Edit)?.entry
    if (editEntry == null) {
        CredentialEditorDialogContent(mode, existingGroups, onDismiss, onSave)
        return
    }
    val vaultPreferences: VaultPreferences = koinInject()
    val biometricBuffer: BiometricResultBuffer = koinInject()
    val context = androidx.compose.ui.platform.LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    // Unknown until the preference loads: fail closed (no plaintext yet).
    var globalEnabled by remember(editEntry.id) { mutableStateOf<Boolean?>(null) }
    var verified by remember(editEntry.id) { mutableStateOf(false) }
    var authenticating by remember(editEntry.id) { mutableStateOf(false) }
    LaunchedEffect(editEntry.id) {
        vaultPreferences.biometricEnabled.collect { globalEnabled = it }
    }
    val needsBiometric = globalEnabled?.let { vaultEditorNeedsBiometric(it, editEntry.metaJson) }
    if (needsBiometric == false || verified) {
        CredentialEditorDialogContent(mode, existingGroups, onDismiss, onSave)
        return
    }
    fun authenticate() {
        if (authenticating || verified) return
        authenticating = true
        val appContext = context.applicationContext
        scope.launch {
            try {
                val ok = VaultBiometric.authenticate(
                    context = appContext,
                    buffer = biometricBuffer,
                    title = resStr(resources, R.string.vault_biometric_view_title),
                    subtitle = editEntry.name,
                )
                if (ok) verified = true
            } finally {
                authenticating = false
            }
        }
    }
    // Prompt once as soon as the gate is known to apply; retry stays manual.
    LaunchedEffect(needsBiometric) {
        if (needsBiometric == true) authenticate()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_biometric_view_title)) },
        text = { Text(stringResource(R.string.vault_editor_locked_body, editEntry.name)) },
        confirmButton = {
            TextButton(onClick = { authenticate() }, enabled = needsBiometric == true && !authenticating) {
                Text(stringResource(R.string.vault_editor_locked_verify))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) }
        },
    )
}

/** Editor body: decrypts and prefills plaintext; compose only after the gate. */
@Composable
private fun CredentialEditorDialogContent(
    mode: EditorMode,
    existingGroups: List<String>,
    onDismiss: () -> Unit,
    onSave: (oldName: String?, name: String, value: String, description: String, group: String, publicKey: String, type: String, metaJson: String) -> Unit,
) {
    val repository: CredentialVaultRepository = koinInject()
    var name by remember { mutableStateOf((mode as? EditorMode.Edit)?.entry?.name ?: (mode as? EditorMode.Create)?.initialName ?: "") }
    // 值与公钥是多行文本（私钥几十行、公钥一行但很长），用 TextFieldState + TextArea：有界高度＋字段内滚动＋全屏编辑＋文件导入。
    // 旧版单行 String 状态配无上限 OutlinedTextField，粘贴一段就把弹窗撑爆、键盘还遮住底部。
    // Stored form may carry extra fields; the main box shows the main value
    // and each extra field gets its own box below, in stored order.
    val initialStored = remember {
        (mode as? EditorMode.Edit)?.entry?.let { repository.decryptStoredValue(it) } ?: ""
    }
    val initialParsed = remember { VaultMultiValue.parseOrNull(initialStored) }
    val initialMain = initialParsed?.main ?: ""
    val valueState = rememberTextFieldState(initialText = initialMain)
    var fieldDrafts by remember {
        mutableStateOf(
            run {
                val entry = (mode as? EditorMode.Edit)?.entry
                val drafts = when {
                    entry?.type == CredentialType.MULTI ->
                        runCatching { VaultMultiField.parseFields(initialMain) }
                            .getOrDefault(emptyMap())
                            .map { (name, value) -> VaultFieldDraft(name, value) }
                    else -> initialParsed?.fields.orEmpty().map { field ->
                        VaultFieldDraft(
                            name = field.name,
                            value = field.value,
                            expiryText = field.expiresAtMs?.let {
                                java.time.Instant.ofEpochMilli(it)
                                    .atZone(java.time.ZoneId.systemDefault())
                                    .toLocalDate().toString()
                            } ?: "",
                            biometric = field.biometric,
                        )
                    }
                }
                drafts
            },
        )
    }
    var fieldsError by remember { mutableStateOf(false) }
    val descriptionState = rememberTextFieldState(
        initialText = (mode as? EditorMode.Edit)?.entry?.description ?: "",
    )
    val publicKeyState = rememberTextFieldState(
        initialText = (mode as? EditorMode.Edit)?.entry?.publicKey ?: "",
    )
    var group by remember { mutableStateOf((mode as? EditorMode.Edit)?.entry?.grp ?: "Other") }
    var type by remember { mutableStateOf((mode as? EditorMode.Edit)?.entry?.type ?: "") }
    // 非敏感元数据（明文，键白名单见 CredentialMeta）：编辑时回填，按类型显示对应字段
    var meta by remember {
        mutableStateOf(CredentialMeta.decode((mode as? EditorMode.Edit)?.entry?.metaJson ?: ""))
    }
    var showGroupInput by remember { mutableStateOf(false) }
    var nameError by remember { mutableStateOf(false) }
    var valueError by remember { mutableStateOf(false) }
    // 公钥不合格时记住拦截原因（存 code，文案在渲染处取，避免在点击回调里读资源）
    var publicKeyError by remember { mutableStateOf<VaultKeyHealth.Code?>(null) }
    // 编辑后清除保存时立起的错误标记（TextFieldState 没有 onValueChange，用 snapshotFlow 跟踪文本变化）
    LaunchedEffect(valueState) {
        snapshotFlow { valueState.text }.drop(1).distinctUntilChanged().collect { valueError = false }
    }
    LaunchedEffect(publicKeyState) {
        snapshotFlow { publicKeyState.text }.drop(1).distinctUntilChanged().collect { publicKeyError = null }
    }

    val isEdit = mode is EditorMode.Edit

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) stringResource(R.string.vault_editor_value_edit_label) else stringResource(R.string.vault_new)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .imePadding()
                    .verticalScroll(rememberScrollState()),
            ) {
                SettingTextField(
                    value = name,
                    onValueChange = {
                        // 边输边规范化：中文转拼音再折大写蛇形（与 quickImport 同一套规则）
                        name = CredentialNameNormalizer.foldNameChars(it)
                        nameError = false
                    },
                    label = { Text(stringResource(R.string.vault_editor_name_label)) },
                    singleLine = true,
                    isError = nameError,
                    modifier = Modifier.fillMaxWidth(),
                )
                // Preset: choosing one fills endpoint/templates/field names
                // and the type/group defaults; filled values are kept.
                val presetNoneLabel = stringResource(R.string.vault_preset_none)
                Select(
                    options = listOf("") + VAULT_PRESETS.map { it.id },
                    selectedOption = meta["preset_id"] ?: "",
                    onOptionSelected = { selected ->
                        val preset = vaultPresetById(selected)
                        if (preset != null) {
                            type = preset.type
                            if (group.isBlank() || group == "Other") group = preset.group
                            meta = applyPresetMetaFillOnly(meta, preset)
                            val toAdd = presetFieldNamesToAdd(
                                fieldDrafts.map { it.name }, preset,
                            )
                            if (toAdd.isNotEmpty()) {
                                val kept = fieldDrafts.filter {
                                    it.name.isNotBlank() || it.value.isNotBlank()
                                }
                                fieldDrafts = kept + toAdd.map { VaultFieldDraft(name = it) }
                            }
                        } else {
                            meta = meta - "preset_id" - "preset_version"
                        }
                    },
                    optionToString = { id ->
                        if (id.isEmpty()) {
                            presetNoneLabel
                        } else {
                            vaultPresetById(id)?.let { "${it.id} · ${it.summary}" } ?: id
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                vaultPresetById(meta["preset_id"].orEmpty())?.let { preset ->
                    TextButton(onClick = {
                        type = preset.type
                        group = preset.group
                        meta = applyPresetMeta(meta, preset)
                        fieldDrafts = presetFieldNamesToAdd(emptyList(), preset)
                            .map { VaultFieldDraft(name = it) }
                    }) { Text(stringResource(R.string.vault_preset_restore)) }
                }
                Text(
                    stringResource(R.string.vault_preset_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 凭据类型：放在输入项之前 —— 后面的字段按类型收口（值提示 / 随机初值 / 公钥框 / 元数据字段集）
                // 存储值是与通用交换格式对齐的英文标识，显示层本地化（值不变）；auto = 保存时按名称与结构自动判断
                Select(
                    // 文件型只能经文件导入创建；已有文件条目编辑时保留该选项
                    options = listOf("auto") + CredentialType.KNOWN
                        .filter { it != CredentialType.FILE || type == CredentialType.FILE }
                        .toList(),
                    selectedOption = type.ifEmpty { "auto" },
                    onOptionSelected = {
                        type = if (it == "auto") "" else it
                        if (type == CredentialType.MULTI && fieldDrafts.isEmpty()) {
                            fieldDrafts = listOf(
                                VaultFieldDraft(), VaultFieldDraft(), VaultFieldDraft(),
                            )
                        }
                    },
                    optionToString = {
                        val typeCtx = androidx.compose.ui.platform.LocalContext.current
                        if (it == "auto") stringResource(R.string.vault_type_auto) else vaultTypeLabel(typeCtx, it)
                    },
                    leading = { VaultTypeMark(type, size = 28.dp) },
                    optionLeading = { VaultTypeMark(if (it == "auto") "" else it, size = 28.dp) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(R.string.vault_section_secret),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error,
                )
                if (type == CredentialType.FILE) {
                    Text(
                        stringResource(R.string.vault_file_editor_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    TextArea(
                        state = valueState,
                        label = if (isEdit) stringResource(R.string.vault_editor_value_edit_label) else stringResource(R.string.vault_editor_value_label),
                        minLines = 3,
                        maxLines = 6,
                        isError = valueError,
                        modifier = Modifier.then(rememberBringIntoViewModifier()),
                    )
                }
                if (type != CredentialType.FILE) {
                    // Typed forms explain their value shape next to the field,
                    // so a multi-field/PEM/cookie/assertion value is not a guess.
                    val typedHintRes = when (type) {
                        CredentialType.MULTI -> R.string.vault_editor_hint_multi
                        CredentialType.MTLS -> R.string.vault_editor_hint_mtls
                        CredentialType.SSH_CERT -> R.string.vault_editor_hint_ssh_certificate
                        CredentialType.COOKIE -> R.string.vault_editor_hint_cookie
                        CredentialType.SAML -> R.string.vault_editor_hint_saml
                        else -> null
                    }
                    if (typedHintRes != null) {
                        Text(
                            stringResource(typedHintRes),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                // Extra fields: one box per field, numbered in order (1, 2, 3).
                // Multi-fields credentials are made of these boxes alone;
                // every other type keeps its main value plus optional fields.
                var datePickerIndex by remember { mutableStateOf<Int?>(null) }
                var metaExpiryPicker by remember { mutableStateOf(false) }
                Text(
                    stringResource(
                        R.string.vault_fields_section,
                        fieldDrafts.count { it.name.isNotBlank() || it.value.isNotBlank() },
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                fieldDrafts.forEachIndexed { index, draft ->
                    Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap)) {
                        SettingTextField(
                            value = draft.name,
                            onValueChange = { v ->
                                fieldsError = false
                                fieldDrafts = fieldDrafts.mapIndexed { i, d ->
                                    if (i == index) d.copy(name = v.trim()) else d
                                }
                            },
                            label = {
                                Text(stringResource(R.string.vault_field_name, index + 1))
                            },
                            singleLine = true,
                            isError = fieldsError,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SettingTextField(
                            value = draft.value,
                            onValueChange = { v ->
                                fieldsError = false
                                fieldDrafts = fieldDrafts.mapIndexed { i, d ->
                                    if (i == index) d.copy(value = v) else d
                                }
                            },
                            label = {
                                Text(stringResource(R.string.vault_field_value, index + 1))
                            },
                            singleLine = false,
                            isError = fieldsError,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = {
                                    if (index > 0) {
                                        fieldDrafts = fieldDrafts.toMutableList().apply {
                                            val item = removeAt(index); add(index - 1, item)
                                        }
                                    }
                                },
                                enabled = index > 0,
                            ) {
                                Icon(
                                    HugeIcons.ArrowUp01,
                                    stringResource(R.string.vault_field_move_up),
                                )
                            }
                            IconButton(
                                onClick = {
                                    if (index < fieldDrafts.lastIndex) {
                                        fieldDrafts = fieldDrafts.toMutableList().apply {
                                            val item = removeAt(index); add(index + 1, item)
                                        }
                                    }
                                },
                                enabled = index < fieldDrafts.lastIndex,
                            ) {
                                Icon(
                                    HugeIcons.ArrowDown01,
                                    stringResource(R.string.vault_field_move_down),
                                )
                            }
                            IconButton(onClick = {
                                fieldDrafts = fieldDrafts.filterIndexed { i, _ -> i != index }
                            }) {
                                Icon(
                                    HugeIcons.Delete02,
                                    stringResource(R.string.vault_delete),
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                    if (type != CredentialType.MULTI) {
                        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                            ) {
                                SettingTextField(
                                    value = draft.expiryText,
                                    onValueChange = { v ->
                                        fieldsError = false
                                        fieldDrafts = fieldDrafts.mapIndexed { i, d ->
                                            if (i == index) d.copy(expiryText = v.trim()) else d
                                        }
                                    },
                                    label = { Text(stringResource(R.string.vault_field_expiry)) },
                                    singleLine = true,
                                    isError = fieldsError,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { datePickerIndex = index }) {
                                    Text(stringResource(R.string.vault_field_pick_date))
                                }
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                            ) {
                                Text(
                                    stringResource(R.string.vault_field_biometric),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = draft.biometric,
                                    onCheckedChange = { checked ->
                                        fieldDrafts = fieldDrafts.mapIndexed { i, d ->
                                            if (i == index) d.copy(biometric = checked) else d
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                TextButton(onClick = { fieldDrafts = fieldDrafts + VaultFieldDraft() }) {
                    Text(stringResource(R.string.vault_field_add))
                }
                datePickerIndex?.let { pickerIndex ->
                    @OptIn(ExperimentalMaterial3Api::class)
                    val pickerState = rememberDatePickerState(
                        initialSelectedDateMillis = fieldDrafts.getOrNull(pickerIndex)?.expiryText
                            ?.let { parseExpiryMs(it) },
                    )
                    @OptIn(ExperimentalMaterial3Api::class)
                    DatePickerDialog(
                        onDismissRequest = { datePickerIndex = null },
                        confirmButton = {
                            TextButton(
                                enabled = pickerState.selectedDateMillis != null,
                                onClick = {
                                pickerState.selectedDateMillis?.let { millis ->
                                    val date = java.time.Instant.ofEpochMilli(millis)
                                        .atZone(java.time.ZoneOffset.UTC).toLocalDate()
                                    fieldDrafts = fieldDrafts.mapIndexed { i, d ->
                                        if (i == pickerIndex) d.copy(expiryText = date.toString()) else d
                                    }
                                }
                                datePickerIndex = null
                                },
                            ) { Text(stringResource(R.string.vault_save)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { datePickerIndex = null }) {
                                Text(stringResource(R.string.vault_cancel))
                            }
                        },
                    ) {
                        @OptIn(ExperimentalMaterial3Api::class)
                        DatePicker(state = pickerState)
                    }
                }
                if (fieldDrafts.any { it.value != it.value.trim() } ||
                    valueState.text.toString() != valueState.text.toString().trim()
                ) {
                    Text(
                        stringResource(R.string.vault_trim_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    stringResource(R.string.vault_fields_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (fieldsError) {
                    Text(
                        stringResource(R.string.vault_field_invalid),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // 随机初值：按类型给（未定类型两个都给；TOTP 种子 / SSH 私钥 / 云 SK 不给随机——随机值对它们没意义）。
                // 生成后直接在输入框可见、可复制，只以密文入库；已有凭证也可重生（轮换）。
                val showTokenGen =
                    type.isEmpty() || type == CredentialType.API_KEY || type == CredentialType.CUSTOM
                val showPasswordGen = type.isEmpty() || type == CredentialType.BASIC_AUTH
                if (showTokenGen || showPasswordGen) {
                    Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight)) {
                        if (showTokenGen) {
                            OutlinedButton(
                                onClick = { valueState.setTextAndPlaceCursorAtEnd(SecretGenerator.token()); valueError = false },
                            ) { Text(stringResource(R.string.vault_generate_token)) }
                        }
                        if (showPasswordGen) {
                            OutlinedButton(
                                onClick = { valueState.setTextAndPlaceCursorAtEnd(SecretGenerator.password()); valueError = false },
                            ) { Text(stringResource(R.string.vault_generate_password)) }
                        }
                    }
                }
                Text(
                    stringResource(R.string.vault_section_plaintext),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // 描述多行输入（照值字段的 TextArea：有界高度＋字段内滚动）
                TextArea(
                    state = descriptionState,
                    label = stringResource(R.string.vault_editor_desc_label),
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.then(rememberBringIntoViewModifier()),
                )
                // SSH 公钥：只对 ssh-key 类型显示（以前无条件渲染 → 每种类型都冒一个公钥框，容易填错）
                if (type == CredentialType.SSH_KEY || type == CredentialType.SSH_CERT) {
                    val publicKeyErrorCode = publicKeyError
                    TextArea(
                        state = publicKeyState,
                        label = stringResource(R.string.vault_ssh_pubkey_label),
                        minLines = 2,
                        maxLines = 6,
                        isError = publicKeyErrorCode != null,
                        modifier = Modifier.then(rememberBringIntoViewModifier()),
                    )
                    if (publicKeyErrorCode != null) {
                        Text(
                            stringResource(
                                R.string.vault_keyhealth_save_error,
                                stringResource(vaultKeyHealthIssueRes(publicKeyErrorCode)),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                // 元数据字段：按类型推荐字段集 + **默认折叠**（表单别一屏全是输入框）。
                // 折叠标题带「已填 N 项」；展开后除推荐键外，还把「已有但不在推荐集」的键一并列出 —— 不隐藏存量值。
                // custom.* 备注（平台形态 / 控制台 / 主机…）也在这里增删改：任何类型都可编辑（原来只有 custom-fields 才有）
                val metaCtx = androidx.compose.ui.platform.LocalContext.current
                val recommendedKeys =
                    when (type) {
                        CredentialType.API_KEY -> listOf("account", "endpoint", "header", "prefix", "query_param", "path")
                        // endpoint 是目的地绑定的载体——SSH 密钥/口令凭证也要能填
                        // （vault_ssh_exec 只允许连绑定的 host），否则绑定在 UI 里设不出来。
                        CredentialType.SSH_KEY -> listOf("account", "endpoint")
                        CredentialType.BASIC_AUTH -> listOf("account", "username", "endpoint", "path")
                        CredentialType.TOTP -> listOf("algorithm", "digits", "period")
                        CredentialType.CLOUD_AK -> listOf("account", "access_key_id", "region", "service", "sign_profile", "endpoint", "api_base_url", "project_id")
                        // OAuth2 两类凭证共用连接元数据；密文值分别是 client_secret（CC）与
                        // refresh_token(+client_secret)（refresh），不进 meta 推荐字段集。
                        CredentialType.OAUTH2_CC, CredentialType.OAUTH2_REFRESH ->
                            listOf("client_id", "token_url", "api_base_url", "scope")
                        CredentialType.MULTI ->
                            listOf("account", "endpoint", "field_names", "body_template", "header", "header_template")
                        CredentialType.MTLS ->
                            listOf("account", "endpoint", "mtls_format", "cert_subject", "cert_issuer", "cert_not_after")
                        CredentialType.SSH_CERT ->
                            listOf("account", "endpoint", "ssh_cert_principals", "ssh_cert_key_id", "ssh_cert_not_after")
                        CredentialType.COOKIE ->
                            listOf("account", "endpoint", "cookie_names")
                        CredentialType.SAML ->
                            listOf("account", "endpoint", "saml_audience", "saml_field", "relay_state", "saml_name_id", "saml_not_after")
                        else -> listOf("account")
                    } + listOf("expires_at", "biometric_lock")
                val tailKeys = listOf("expires_at", "expiry_remind_days", "expiry_block", "biometric_lock")
                val extraKeys = meta.keys.filterNot {
                    it.startsWith(CredentialMeta.CUSTOM_PREFIX) || it.startsWith("file_") ||
                        it in recommendedKeys || it in tailKeys
                }.sortedBy { META_KEY_ORDER.indexOf(it).takeIf { i -> i >= 0 } ?: Int.MAX_VALUE }
                val fixedKeys = (recommendedKeys - tailKeys.toSet() + extraKeys + tailKeys).distinct()
                val customKeys = meta.keys.filter { it.startsWith(CredentialMeta.CUSTOM_PREFIX) }.sorted()
                var metaExpanded by remember { mutableStateOf(false) }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable { metaExpanded = !metaExpanded }
                            .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text =
                            stringResource(
                                R.string.vault_meta_section,
                                fixedKeys.count { !meta[it].isNullOrBlank() } + customKeys.size,
                            ),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (metaExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (metaExpanded) {
                    fixedKeys.forEach { key ->
                        when {
                            key == "expiry_block" || key == "biometric_lock" -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                                ) {
                                    Text(
                                        stringResource(
                                            if (key == "expiry_block") R.string.vault_meta_expiry_block
                                            else R.string.vault_meta_biometric_lock,
                                        ),
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Switch(
                                        checked = meta[key]?.lowercase() in setOf("true", "1", "yes"),
                                        onCheckedChange = { checked ->
                                            meta = if (checked) meta + (key to "true") else meta - key
                                        },
                                    )
                                }
                            }
                            key == "expires_at" -> {
                                val cur = meta[key].orEmpty().trim()
                                val shown = remember(cur) {
                                    if (cur.isEmpty()) ""
                                    else parseExpiryMs(cur)?.let {
                                        java.time.Instant.ofEpochMilli(it)
                                            .atZone(java.time.ZoneId.systemDefault())
                                            .toLocalDate().toString()
                                    } ?: cur
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                                ) {
                                    Text(
                                        stringResource(R.string.vault_meta_expires_at),
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { metaExpiryPicker = true }) {
                                        Text(shown.ifEmpty { stringResource(R.string.vault_field_pick_date) })
                                    }
                                    if (cur.isNotEmpty()) {
                                        TextButton(onClick = { meta = meta - key }) {
                                            Text(stringResource(R.string.vault_clear))
                                        }
                                    }
                                }
                            }
                            key.endsWith("_not_after") -> {
                                // 系统写入的到期事实：只读展示格式化日期，不给手改入口
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                                ) {
                                    Text(
                                        vaultMetaLabel(metaCtx, key),
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        parseExpiryMs(meta[key])?.let {
                                            java.time.Instant.ofEpochMilli(it)
                                                .atZone(java.time.ZoneId.systemDefault())
                                                .toLocalDate().toString()
                                        } ?: meta[key].orEmpty(),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            else -> SettingTextField(
                                value = meta[key].orEmpty(),
                                onValueChange = { v -> meta = if (v.isBlank()) meta - key else meta + (key to v) },
                                label = { Text(vaultMetaLabel(metaCtx, key)) },
                                singleLine = true,
                                isError = key == "expiry_remind_days" &&
                                    meta[key].orEmpty().isNotEmpty() &&
                                    meta[key].orEmpty().toIntOrNull() == null,
                                keyboardOptions = if (key == "expiry_remind_days") {
                                    KeyboardOptions(keyboardType = KeyboardType.Number)
                                } else {
                                    KeyboardOptions.Default
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    // 自定义备注（custom.*）：多组 k=v，键走 custom. 前缀白名单放行；值为明文备注
                    customKeys.forEach { fullKey ->
                        val label = fullKey.removePrefix(CredentialMeta.CUSTOM_PREFIX)
                        Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                            ) {
                                SettingTextField(
                                    value = label,
                                    onValueChange = { newLabel ->
                                        val newFull = CredentialMeta.CUSTOM_PREFIX + newLabel
                                        // 保行位重建键（直接删加会把行挪到末尾，输入时会跳动）
                                        meta = buildMap {
                                            meta.forEach { (k, v) -> if (k == fullKey) put(newFull, v) else put(k, v) }
                                        }
                                    },
                                    label = { Text(stringResource(R.string.vault_meta_custom_key)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(onClick = { meta = meta - fullKey }) {
                                    Icon(HugeIcons.Delete02, stringResource(R.string.vault_delete), tint = MaterialTheme.colorScheme.error)
                                }
                            }
                            SettingTextField(
                                value = meta[fullKey].orEmpty(),
                                onValueChange = { v -> meta = if (v.isBlank()) meta - fullKey else meta + (fullKey to v) },
                                label = { Text(stringResource(R.string.vault_meta_custom_value)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    TextButton(onClick = {
                        var i = customKeys.size + 1
                        var k = CredentialMeta.CUSTOM_PREFIX + "key$i"
                        while (k in meta) { i++; k = CredentialMeta.CUSTOM_PREFIX + "key$i" }
                        meta = meta + (k to "")
                    }) { Text(stringResource(R.string.vault_editor_custom_add)) }
                    Text(
                        stringResource(R.string.vault_editor_custom_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (metaExpiryPicker) {
                    @OptIn(ExperimentalMaterial3Api::class)
                    val metaPickerState = rememberDatePickerState(
                        initialSelectedDateMillis = parseExpiryMs(meta["expires_at"]),
                    )
                    @OptIn(ExperimentalMaterial3Api::class)
                    DatePickerDialog(
                        onDismissRequest = { metaExpiryPicker = false },
                        confirmButton = {
                            TextButton(
                                enabled = metaPickerState.selectedDateMillis != null,
                                onClick = {
                                metaPickerState.selectedDateMillis?.let { millis ->
                                    val date = java.time.Instant.ofEpochMilli(millis)
                                        .atZone(java.time.ZoneOffset.UTC).toLocalDate()
                                    meta = meta + ("expires_at" to date.toString())
                                }
                                metaExpiryPicker = false
                                },
                            ) { Text(stringResource(R.string.vault_save)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { metaExpiryPicker = false }) {
                                Text(stringResource(R.string.vault_cancel))
                            }
                        },
                    ) {
                        @OptIn(ExperimentalMaterial3Api::class)
                        DatePicker(state = metaPickerState)
                    }
                }
                if (showGroupInput) {
                    SettingTextField(
                        value = group,
                        onValueChange = { group = it },
                        label = { Text(stringResource(R.string.vault_editor_new_group_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    // 下拉选择已有分组 + 「新建分组…」入口
                    val newGroupOption = stringResource(R.string.vault_new_group_option)
                    Select(
                        options = existingGroups + newGroupOption,
                        selectedOption = group,
                        onOptionSelected = {
                            if (it == newGroupOption) {
                                showGroupInput = true
                                group = ""
                            } else {
                                group = it
                            }
                        },
                        optionToString = {
                            if (it == newGroupOption) it
                            else vaultGroupLabel(androidx.compose.ui.platform.LocalContext.current, it)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
        onClick = {
            val mainValue = valueState.text.toString()
            val publicKey = publicKeyState.text.toString()
            val description = descriptionState.text.toString()
            if (name.isBlank()) { nameError = true; return@Button }
            // Field boxes: blank rows drop out; the rest must be valid and
            // uniquely named, with parseable expiry dates.
            val keptDrafts = fieldDrafts.filter {
                it.name.isNotBlank() || it.value.isNotBlank()
            }
            if (keptDrafts.any { it.name.isBlank() || it.value.isBlank() }) {
                fieldsError = true; return@Button
            }
            val fields = keptDrafts.map { draft ->
                VaultMultiValue.Field(
                    name = draft.name.trim(),
                    value = draft.value,
                    expiresAtMs = draft.expiryText.takeIf { it.isNotBlank() }
                        ?.let { parseExpiryMs(it) },
                    biometric = draft.biometric,
                )
            }
            val expiryInvalid = keptDrafts.any {
                it.expiryText.isNotBlank() && parseExpiryMs(it.expiryText) == null
            }
            if (expiryInvalid || runCatching { VaultMultiValue.validate(fields) }.isFailure) {
                fieldsError = true; return@Button
            }
            val value = when {
                type == CredentialType.MULTI -> {
                    if (fields.isNotEmpty()) {
                        if (fields.any { it.value.isBlank() }) {
                            fieldsError = true; return@Button
                        }
                        VaultMultiField.encodeFields(
                            linkedMapOf<String, String>().apply {
                                fields.forEach { put(it.name, it.value) }
                            },
                        )
                    } else if (mainValue.isNotBlank()) {
                        // 主值框直接贴 JSON 的旧用法：按字段对象校验后再存。
                        if (runCatching { VaultMultiField.parseFields(mainValue) }.getOrNull() == null) {
                            fieldsError = true; return@Button
                        }
                        mainValue
                    } else {
                        fieldsError = true; return@Button
                    }
                }
                fields.isNotEmpty() || initialParsed?.fields.orEmpty().isNotEmpty() ->
                    VaultMultiValue.encode(
                        mainValue.ifBlank { initialMain },
                        fields,
                        forceEnvelope = true,
                    )
                else -> mainValue
            }
            if (!isEdit && value.isBlank()) { valueError = true; return@Button }
            // 只含不可见字符的值等于空密钥：与 save/importEntries 同语义，前置拦截
            if (value.isNotBlank() && CredentialValueSanitizer.sanitize(value).isEmpty()) {
                valueError = true; return@Button
            }
            // SSH 公钥前置校验：ERROR 拦住保存，WARN（写法非标准但仍可解析）放行。
            // 公钥为空 = 没有公钥可校验，跳过（允许保存不带公钥的条目）。
            // 编辑模式下 value 留空表示保留原值，对体检而言等同「没有私钥可比」→ 当 null 传，
            // 否则会把「留空」误判成坏私钥（PRIVATE_UNPARSEABLE）。
            if (type == CredentialType.SSH_KEY && publicKey.isNotBlank()) {
                val blocking = VaultKeyHealth
                    .check(publicKey, mainValue.ifBlank { null })
                    .firstOrNull { it.severity == VaultKeyHealth.Severity.ERROR }
                publicKeyError = blocking?.code
                if (blocking != null) return@Button
            } else {
                publicKeyError = null
            }
            // 编辑模式：value 留空 = 保留原值（在 onSave 里处理）；改名传旧名
            val oldName = (mode as? EditorMode.Edit)?.entry?.name
            // 新建/改名走命名规范化（与 SshKeyPairDialog 同语义，自动转大写蛇形）；名字未改则保留存量原名
            if (oldName != name) {
                name = CredentialVaultRepository.normalizeName(name)
            }
            onSave(oldName, name, value, description, group, publicKey, type, CredentialMeta.encode(meta))
        },
            ) { Text(stringResource(R.string.vault_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) } },
    )
}

/** 类型显示名（与交换格式对齐的英文标识）→ 本地化标签：见 VaultLabels.kt 的 vaultTypeLabel。 */

/** 固定元数据键 → 本地化标签。 */
private val FIXED_META_LABELS: Map<String, Int> =
    mapOf(
        "endpoint" to R.string.vault_meta_endpoint,
        "path" to R.string.vault_meta_path,
        "header" to R.string.vault_meta_header,
        "prefix" to R.string.vault_meta_prefix,
        "username" to R.string.vault_meta_username,
        "account" to R.string.vault_meta_account,
        "access_key_id" to R.string.vault_meta_access_key_id,
        "user_id" to R.string.vault_meta_user_id,
        "domain_id" to R.string.vault_meta_domain_id,
        "project_id" to R.string.vault_meta_project_id,
        "region" to R.string.vault_meta_region,
        "algorithm" to R.string.vault_meta_algorithm,
        "digits" to R.string.vault_meta_digits,
        "period" to R.string.vault_meta_period,
        "field_names" to R.string.vault_meta_field_names,
        "body_template" to R.string.vault_meta_body_template,
        "header_template" to R.string.vault_meta_header_template,
        "mtls_format" to R.string.vault_meta_mtls_format,
        "cert_subject" to R.string.vault_meta_cert_subject,
        "cert_not_after" to R.string.vault_meta_cert_not_after,
        "ssh_cert_principals" to R.string.vault_meta_ssh_cert_principals,
        "ssh_cert_not_after" to R.string.vault_meta_ssh_cert_not_after,
        "cookie_names" to R.string.vault_meta_cookie_names,
        "saml_audience" to R.string.vault_meta_saml_audience,
        "saml_field" to R.string.vault_meta_saml_field,
        "relay_state" to R.string.vault_meta_relay_state,
        "query_param" to R.string.vault_meta_query_param,
        "expires_at" to R.string.vault_meta_expires_at,
        "biometric_lock" to R.string.vault_meta_biometric_lock,
        "sign_profile" to R.string.vault_meta_sign_profile,
        "service" to R.string.vault_meta_service,
        "api_base_url" to R.string.vault_meta_api_base_url,
        "client_id" to R.string.vault_meta_client_id,
        "token_url" to R.string.vault_meta_token_url,
        "scope" to R.string.vault_meta_scope,
        "preset_id" to R.string.vault_meta_preset_id,
        "preset_version" to R.string.vault_meta_preset_version,
        "posture_name" to R.string.vault_meta_posture_name,
        "posture_mode" to R.string.vault_meta_posture_mode,
        "posture_version" to R.string.vault_meta_posture_version,
        "field_expiries" to R.string.vault_meta_field_expiries,
        "field_biometric" to R.string.vault_meta_field_biometric,
        "cert_issuer" to R.string.vault_meta_cert_issuer,
        "ssh_cert_key_id" to R.string.vault_meta_ssh_cert_key_id,
        "saml_name_id" to R.string.vault_meta_saml_name_id,
        "saml_not_after" to R.string.vault_meta_saml_not_after,
        "file_name" to R.string.vault_meta_file_name,
        "file_kind" to R.string.vault_meta_file_kind,
        "file_size" to R.string.vault_meta_file_size,
        "file_not_after" to R.string.vault_meta_file_not_after,
        "trashed_at" to R.string.vault_meta_trashed_at,
        "value_fp" to R.string.vault_meta_value_fp,
        "expiry_remind_days" to R.string.vault_meta_expiry_remind_days,
        "expiry_block" to R.string.vault_meta_expiry_block,
    )


/** Canonical display order for metadata keys outside a type's recommended set. */
private val META_KEY_ORDER: List<String> = listOf(
    "account", "username", "access_key_id", "client_id", "user_id", "domain_id",
    "region", "service", "sign_profile", "endpoint", "api_base_url", "token_url",
    "path", "header", "prefix", "query_param", "scope", "project_id",
    "algorithm", "digits", "period", "field_names", "body_template", "header_template",
    "preset_id", "preset_version", "posture_name", "posture_mode", "posture_version",
)

/** `custom.<标签>` 的本地化标签；不认识的回退「去掉前缀的键名」。 */
private val CUSTOM_META_LABELS: Map<String, Int> =
    mapOf(
        "kind" to R.string.vault_meta_custom_kind,
        "console" to R.string.vault_meta_custom_console,
        "docs" to R.string.vault_meta_custom_docs,
        "note" to R.string.vault_meta_custom_note,
        "host" to R.string.vault_meta_custom_host,
        "app_id" to R.string.vault_meta_custom_app_id,
        "account_id" to R.string.vault_meta_custom_account_id,
        "purpose" to R.string.vault_meta_custom_purpose,
        "alias" to R.string.vault_meta_custom_alias,
        "keystore_path" to R.string.vault_meta_custom_keystore_path,
        "dup_hint" to R.string.vault_meta_custom_dup_hint,
        "pub_archive" to R.string.vault_meta_custom_pub_archive,
    )

/** 元数据字段的显示名：键名保持英文（与工具/落库一致），界面显示本地化标签；未知键回退原值。 */
private fun vaultMetaLabel(context: android.content.Context, key: String): String =
    when {
        FIXED_META_LABELS.containsKey(key) -> context.getString(FIXED_META_LABELS.getValue(key))
        // custom.* 备注键：认识的给本地化名，不认识的回退「去掉前缀的键名」（别露出 custom. 前缀）
        key.startsWith(CredentialMeta.CUSTOM_PREFIX) -> {
            val inner = key.removePrefix(CredentialMeta.CUSTOM_PREFIX)
            CUSTOM_META_LABELS[inner]?.let { context.getString(it) } ?: inner
        }
        else -> key
    }

/**
 * 导出私钥对话框：说明明文风险 → 选容器格式 → 交给系统文件选择器落地。
 *
 * 「转换后」只在目标格式能生成时才可选（PKCS#8 ↔ OpenSSH 的支持范围见 SshKeyGenerator）。
 */
@Composable
internal fun VaultKeyExportDialog(
    entryName: String,
    publicKeyLine: String,
    privateKeyPem: String,
    onDismiss: () -> Unit,
    onExport: (content: String, suggestedFileName: String) -> Unit,
) {
    val sourceFormat = SshKeyGenerator.privateKeyFormat(privateKeyPem)
    val targetFormat = if (sourceFormat == SshKeyGenerator.PrivateKeyFormat.OPENSSH) {
        SshKeyGenerator.PrivateKeyFormat.PKCS8
    } else {
        SshKeyGenerator.PrivateKeyFormat.OPENSSH
    }
    var convert by remember { mutableStateOf(false) }
    var encrypt by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var passphraseConfirm by remember { mutableStateOf("") }
    val passphraseReady = passphrase.isNotEmpty() && passphrase == passphraseConfirm
    val plainContent = remember(privateKeyPem, convert) {
        when {
            !convert -> privateKeyPem
            targetFormat == SshKeyGenerator.PrivateKeyFormat.OPENSSH ->
                SshKeyGenerator.toOpenSshPrivateKey(privateKeyPem)
            else -> SshKeyGenerator.toPkcs8PrivateKey(privateKeyPem)
        }
    }
    // Encryption always writes the PKCS#8 encrypted container, whatever the
    // stored/converted format above; computed only once the passphrase is
    // confirmed so a half-typed passphrase never produces export content.
    val encryptedContent = remember(privateKeyPem, passphrase, passphraseReady) {
        if (passphraseReady) {
            SshKeyGenerator.encryptPrivateKey(privateKeyPem, passphrase.toCharArray())
        } else {
            null
        }
    }
    val content = if (encrypt) encryptedContent else plainContent

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_keyexport_warning_title)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
                if (!encrypt) {
                    Text(
                        stringResource(R.string.vault_keyexport_warning_text),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    entryName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = !convert, onClick = { convert = false })
                    Text(stringResource(R.string.vault_keyexport_format_original, sourceFormat.label))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = convert, onClick = { convert = true })
                    Text(stringResource(R.string.vault_keyexport_format_converted, targetFormat.label))
                }
                if (convert && plainContent == null) {
                    Text(
                        stringResource(R.string.vault_keyexport_unsupported),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.vault_keyexport_encrypt),
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = encrypt, onCheckedChange = { encrypt = it })
                }
                if (encrypt) {
                    Text(
                        stringResource(R.string.vault_keyexport_encrypt_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SettingTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = { Text(stringResource(R.string.vault_keyexport_passphrase)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SettingTextField(
                        value = passphraseConfirm,
                        onValueChange = { passphraseConfirm = it },
                        label = { Text(stringResource(R.string.vault_keyexport_passphrase_confirm)) },
                        singleLine = true,
                        isError = passphraseConfirm.isNotEmpty() && passphrase != passphraseConfirm,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (passphraseConfirm.isNotEmpty() && passphrase != passphraseConfirm) {
                        Text(
                            stringResource(R.string.vault_keyexport_passphrase_mismatch),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (passphraseReady && content == null) {
                        Text(
                            stringResource(R.string.vault_keyexport_unsupported),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Text(
                    stringResource(R.string.vault_keyexport_chmod_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            val exportContent = content
            TextButton(
                onClick = { onExport(exportContent!!, suggestedPrivateKeyFileName(publicKeyLine)) },
                enabled = !exportContent.isNullOrBlank(),
            ) { Text(stringResource(R.string.vault_keyexport_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) }
        },
    )
}

/** 按公钥类型给出符合惯例的默认文件名（用户可在系统选择器里改）。 */
private fun suggestedPrivateKeyFileName(publicKeyLine: String): String = when {
    publicKeyLine.startsWith("ssh-rsa") -> "id_rsa"
    publicKeyLine.startsWith("ssh-ed25519") -> "id_ed25519"
    publicKeyLine.startsWith("ecdsa-sha2-") -> "id_ecdsa"
    else -> "id_key"
}

private fun resStr(res: android.content.res.Resources, id: Int): String = res.getString(id)
