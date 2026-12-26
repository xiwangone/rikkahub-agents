package me.rerere.rikkahub.ui.pages.backup.components

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Lock
import me.rerere.hugeicons.stroke.LockKey
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.pages.backup.BackupVM

/**
 * 备份加密全局设置区：一行状态条（🔒 已开启/未开启），点击弹出设置对话框。
 * 位于备份页 TabRow 下方，所有通道（本地/WebDAV/S3）共用同一开关与口令。
 */
@Composable
fun BackupEncryptionSection(
    vm: BackupVM,
    modifier: Modifier = Modifier,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val enabled = settings.backupEncryptionEnabled
    // 以「口令可解」为准：密文还在但解不开时显示未记住，与备份前置校验一致。
    val hasPassword = vm.hasUsableBackupEncryptionPassword
    var showDialog by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp)
            .clickable { showDialog = true },
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.small,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (enabled) HugeIcons.Lock else HugeIcons.LockKey,
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = stringResource(R.string.backup_page_encryption_title),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text =
                        when {
                            enabled && hasPassword -> stringResource(R.string.backup_page_encryption_locked)
                            enabled -> stringResource(R.string.backup_page_encryption_not_remembered)
                            else -> stringResource(R.string.backup_page_encryption_unlocked)
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 口径提醒：备份包整体是口令加密，但包内“密钥库 / 模型密钥”是本机加密的（同一设备才能解）——
            // 不写清楚，用户会默认“有备份就能换机恢复”，而实际上那两块会变成死数据。
            Text(
                text = stringResource(R.string.backup_page_encryption_scope_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }

    if (showDialog) {
        BackupEncryptionDialog(
            vm = vm,
            onDismiss = { showDialog = false },
        )
    }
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

@Composable
internal fun BackupEncryptionDialog(
    vm: BackupVM,
    onDismiss: () -> Unit,
    // 口令保存成功时回调：调用方（备份页）据此在口令落盘后自动重试备份。
    // 与 onDismiss 区分开——用户点取消/点空白处关闭时不触发，不会误重试。
    onPasswordSaved: (() -> Unit)? = null,
    // 备份因未开启加密被拒后弹框时为 true：顶部先说清被拒原因。
    showRequiredHint: Boolean = false,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val enabled = settings.backupEncryptionEnabled
    // 以「口令可解」为准：密文还在但解不开时显示未记住，与备份前置校验一致。
    val hasPassword = vm.hasUsableBackupEncryptionPassword
    var pwd by remember { mutableStateOf("") }
    var pwdConfirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val msgTooShort = stringResource(R.string.backup_page_encryption_password_short)
    val msgMismatch = stringResource(R.string.backup_page_encryption_password_mismatch)

    fun save() {
        error = null
        if (pwd.length < 6) {
            error = msgTooShort
            return
        }
        if (pwd != pwdConfirm) {
            error = msgMismatch
            return
        }
        vm.setBackupEncryptionPassword(pwd)
        onPasswordSaved?.invoke()
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_page_encryption_title)) },
        text = {
            ScrollableDialogContent {
                if (!enabled && showRequiredHint) {
                    // 备份被拒后弹到这里时先说清原因：含明文密钥的包必须先开启
                    // 加密并设口令，否则用户只看到一个关着的开关，不知为何被弹框。
                    Text(
                        text = stringResource(R.string.backup_encryption_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Switch(
                        checked = enabled,
                        onCheckedChange = { vm.setBackupEncryptionEnabled(it) },
                    )
                    Column {
                        Text(stringResource(R.string.backup_page_encryption_enabled))
                        Text(
                            text =
                                if (hasPassword) {
                                    stringResource(R.string.backup_page_encryption_remembered)
                                } else {
                                    stringResource(R.string.backup_page_encryption_not_remembered)
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (enabled) {
                    Text(
                        text = stringResource(R.string.backup_page_encryption_enabled_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pwd,
                        onValueChange = { pwd = it },
                        label = { Text(stringResource(R.string.backup_page_encryption_password_label)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().then(rememberBringIntoViewModifier()),
                    )
                    OutlinedTextField(
                        value = pwdConfirm,
                        onValueChange = { pwdConfirm = it },
                        label = { Text(stringResource(R.string.backup_page_encryption_password_confirm)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().then(rememberBringIntoViewModifier()),
                    )
                    error?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (enabled) save() else {
                        vm.clearBackupEncryption()
                        onDismiss()
                    }
                },
            ) {
                Text(
                    stringResource(
                        if (enabled) {
                            R.string.backup_page_encryption_password_set
                        } else {
                            R.string.backup_page_encryption_password_clear
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}
