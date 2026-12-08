package me.rerere.rikkahub.ui.components.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultKeyGenerator
import me.rerere.rikkahub.data.vault.VaultKeyType
import org.koin.compose.koinInject

/**
 * 生成 SSH 密钥对并存入凭证库的通用对话框。
 *
 * 用途：需要「生成密钥对 → 私钥存凭证库 → 拿到公钥装到服务器」的所有页面
 * （后端服务页 / SSH 主机页 / 凭证库页等）。
 *
 * 流程：输入凭证名 → 选择类型（SSH 类或 WireGuard/age）→ 生成，
 * 私钥自动存入凭证库（AES-GCM 加密），公钥显示在对话框内可复制。
 * 生成成功后通过 [onSaved] 回传凭证名，调用方回填 authRef/vaultCredentialRef。
 *
 * @param credentialName 预填的凭证名（如 "ssh-ax3000"）
 * @param defaultGroup 凭证分组（默认 Other）
 * @param onDismiss 关闭对话框
 * @param onSaved 保存成功回调（参数 = 凭证名），调用方回填引用
 * @param onDeploy 可选：生成成功后提供「立即部署到本主机」入口（参数 = 凭证名 / 公钥行；
 *   返回值 null = 部署成功，非 null = 可直接展示的失败原因）
 */
@Composable
fun SshKeyPairDialog(
    credentialName: String,
    defaultGroup: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
    onDeploy: (suspend (String, String) -> String?)? = null,
) {
    val repository: CredentialVaultRepository = koinInject()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var name by remember { mutableStateOf(credentialName.ifBlank { "SSH_KEY_${System.currentTimeMillis() % 100000}" }) }
    var group by remember { mutableStateOf(defaultGroup.ifBlank { "SSH" }) }
    val defaultDescription = stringResource(R.string.ssh_key_default_desc)
    var description by remember { mutableStateOf(defaultDescription) }
    // 默认 Ed25519：比 RSA 小/快，且不与 OpenSSH 8.8+ 默认禁用的 ssh-rsa(SHA-1) 协商相干；
    // 早前默认 RSA2048，在部分新服务端上表现为“部署成功但登录 Auth fail”。
    var keyType by remember { mutableStateOf(VaultKeyType.ED25519) }
    // OpenPGP 的 UID / X.509 的 Subject；留空时由生成器按类型取默认值
    var uid by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var publicKey by remember { mutableStateOf<String?>(null) }
    var savedName by remember { mutableStateOf<String?>(null) }
    // 部署过程与结果就地显示：调用方表单里的状态行被本对话框盖住，用户看不到反馈
    var deploying by remember { mutableStateOf(false) }
    var deployDone by remember { mutableStateOf(false) }
    var deployError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!generating) onDismiss() },
        title = { Text(if (savedName == null) stringResource(R.string.ssh_key_dialog_generate_title) else stringResource(R.string.ssh_key_dialog_saved_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .imePadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (savedName == null) {
                    // 第一步：输入凭证名 → 选择算法 → 生成
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.ssh_key_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().bringIntoViewOnFocus(),
                    )
                    OutlinedTextField(
                        value = group,
                        onValueChange = { group = it },
                        label = { Text(stringResource(R.string.ssh_key_group_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().bringIntoViewOnFocus(),
                    )
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text(stringResource(R.string.ssh_key_desc_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().bringIntoViewOnFocus(),
                    )
                    // 算法选择（三选一，FlowRow 换行防止按钮溢出屏幕）
                    Text(stringResource(R.string.ssh_key_type_label), style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        VaultKeyType.entries.forEach { t ->
                            OutlinedButton(
                                onClick = { keyType = t },
                                enabled = !generating,
                                border = androidx.compose.foundation.BorderStroke(
                                    if (keyType == t) 2.dp else 0.dp,
                                    if (keyType == t) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                ),
                            ) {
                                // 枚举只带技术名；推荐项的本地化提示在 UI 层补
                                Text(
                                    if (t == VaultKeyType.ED25519) {
                                        stringResource(R.string.vault_key_type_ed25519_recommended)
                                    } else {
                                        t.label
                                    }
                                )
                            }
                        }
                    }
                    // 只有需要身份的密钥类型才显示该输入：OpenPGP 用 UID，X.509 用 Subject（CN）
                    val identityLabel = when (keyType) {
                        VaultKeyType.OPENPGP -> R.string.vault_openpgp_uid_label
                        VaultKeyType.X509_CERT, VaultKeyType.X509_CSR -> R.string.vault_x509_subject_label
                        else -> null
                    }
                    if (identityLabel != null) {
                        OutlinedTextField(
                            value = uid,
                            onValueChange = { uid = it },
                            label = { Text(stringResource(identityLabel)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().bringIntoViewOnFocus(),
                        )
                    }
                    if (error != null) {
                        Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        stringResource(R.string.ssh_key_desc_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    // 第二步：显示公钥（可复制/可选中）
                    Text(
                        stringResource(R.string.ssh_key_saved_instruction, savedName ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(
                            publicKey ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(publicKey ?: ""))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.ssh_key_copy_public)) }
                    Text(
                        stringResource(R.string.ssh_key_after_copy_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (onDeploy != null) {
                        OutlinedButton(
                            onClick = {
                                val name = savedName ?: return@OutlinedButton
                                // 标志必须在 onClick 里同步置位再起协程：放 launch 里时，两次点击可能都赶在置位前进入，
                                // 同一把密钥会部署两次。
                                if (deploying) return@OutlinedButton
                                deploying = true
                                deployDone = false
                                deployError = null
                                scope.launch {
                                    val err = onDeploy(name, publicKey.orEmpty())
                                    deploying = false
                                    if (err == null) {
                                        deployDone = true
                                    } else {
                                        deployError = err
                                    }
                                }
                            },
                            enabled = !deploying,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(
                                    if (deploying) {
                                        R.string.setting_ssh_deploy_running
                                    } else {
                                        R.string.ssh_key_deploy_now
                                    }
                                )
                            )
                        }
                        if (deployDone) {
                            Text(
                                stringResource(R.string.setting_ssh_deploy_ok),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        deployError?.let { message ->
                            Text(
                                message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            // 模板在组合期取出，回调里只做格式化——协程里不能调 stringResource
            val nameTakenTemplate = stringResource(R.string.vault_credential_name_taken)
            if (savedName == null) {
                TextButton(
                    enabled = !generating && name.isNotBlank(),
                    onClick = {
                        generating = true
                        error = null
                        scope.launch {
                            val result = withContext(Dispatchers.Default) {
                                runCatching { VaultKeyGenerator.generate(keyType, uid = uid) }
                            }
                            result.onSuccess { pair ->
                                try {
                                    // 统一走命名规范化：用户输入小写/空格/连字符也能存进去
                                    val finalName = CredentialVaultRepository.normalizeName(name)
                                    // 同名会被 save 的 upsert 覆盖成新私钥（旧私钥直接丢失）→ 写入前拦下，也不白生成密钥
                                    if (repository.getByName(finalName) != null) {
                                        error = String.format(nameTakenTemplate, finalName)
                                        generating = false
                                        return@launch
                                    }
                                    repository.save(
                                        name = finalName,
                                        value = pair.privateText,
                                        description = description.trim().ifBlank { context.getString(R.string.ssh_key_default_desc_with_type, keyType) },
                                        group = group.trim().ifBlank { "SSH" },
                                        publicKey = pair.publicText,
                                    )
                                    publicKey = pair.publicText
                                    savedName = finalName
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (e: Throwable) {
                                    error = context.getString(R.string.ssh_key_save_failed, e.message)
                                }
                            }.onFailure { e ->
                                error = if (e is java.security.NoSuchAlgorithmException) {
                                    context.getString(R.string.ssh_key_unsupported_type, keyType.label)
                                } else {
                                    context.getString(R.string.ssh_key_generate_failed, e.message)
                                }
                            }
                            generating = false
                        }
                    },
                ) { Text(if (generating) stringResource(R.string.ssh_key_generating) else stringResource(R.string.ssh_key_generate_save)) }
            } else {
                TextButton(onClick = { onSaved(savedName!!) }) { Text(stringResource(R.string.ssh_key_done)) }
            }
        },
        dismissButton = {
            TextButton(onClick = { if (!generating) onDismiss() }) { Text(stringResource(R.string.cancel)) }
        },
    )
}
