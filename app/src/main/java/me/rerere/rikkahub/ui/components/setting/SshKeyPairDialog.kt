package me.rerere.rikkahub.ui.components.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.vault.CredentialNameNormalizer
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultKeyGenerator
import me.rerere.rikkahub.data.vault.VaultKeyType
import me.rerere.rikkahub.data.vault.X509KeyGenerator
import org.koin.compose.koinInject

/**
 * 生成密钥 / 证书并存入凭证库的通用对话框。
 *
 * 用途：需要「生成密钥材料 → 私钥存凭证库 → 拿到公开材料」的页面
 * （后端服务页 / SSH 主机页 / 凭证库页等）。
 *
 * 流程：输入凭证名 → 选择类型（SSH / WireGuard / age / OpenPGP / X.509）→ 生成，
 * 私钥自动存入凭证库（AES-GCM 加密），公开材料显示在对话框内可复制。
 * 生成成功后通过 [onSaved] 回传凭证名，调用方回填 authRef/vaultCredentialRef。
 *
 * @param credentialName 预填的凭证名（如 "ssh-ax3000"）
 * @param defaultGroup 凭证分组（默认 Other）
 * @param onDismiss 关闭对话框
 * @param onSaved 保存成功回调（参数 = 凭证名），调用方回填引用
 */
@Composable
fun SshKeyPairDialog(
    credentialName: String,
    defaultGroup: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val repository: CredentialVaultRepository = koinInject()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboardManager.current

    var name by remember { mutableStateOf(CredentialNameNormalizer.foldNameChars(credentialName).ifBlank { "SSH_KEY_${System.currentTimeMillis() % 100000}" }) }
    var group by remember { mutableStateOf(defaultGroup.ifBlank { "SSH" }) }
    // 默认 Ed25519：比 RSA 小/快，且不与 OpenSSH 8.8+ 默认禁用的 ssh-rsa(SHA-1) 协商相干；
    // 早前默认 RSA2048，在部分新服务端上表现为“部署成功但登录 Auth fail”。
    var keyType by remember { mutableStateOf(VaultKeyType.ED25519) }
    // 描述预填随类型走；用户改过描述后不再覆盖
    val descriptionTemplate = stringResource(R.string.vault_gen_desc_with_type)
    var description by remember { mutableStateOf(String.format(descriptionTemplate, vaultGenTypeLabel(keyType))) }
    var descriptionTouched by remember { mutableStateOf(false) }
    // OpenPGP 的 UID / X.509 的 Subject；留空时由生成器按类型取默认值
    var uid by remember { mutableStateOf("") }
    var subjectAlternativeNames by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var publicKey by remember { mutableStateOf<String?>(null) }
    var savedName by remember { mutableStateOf<String?>(null) }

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
                        onValueChange = { name = CredentialNameNormalizer.foldNameChars(it) },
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
                        onValueChange = { description = it; descriptionTouched = true },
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
                                onClick = {
                                    keyType = t
                                    if (!descriptionTouched) {
                                        description = String.format(descriptionTemplate, vaultGenTypeLabel(t))
                                    }
                                },
                                enabled = !generating,
                                border = androidx.compose.foundation.BorderStroke(
                                    if (keyType == t) 2.dp else 0.dp,
                                    if (keyType == t) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                ),
                            ) {
                                // 枚举只带技术名；推荐项的本地化提示在 UI 层补，分类徽标区分用途
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                ) {
                                    Text(
                                        if (t == VaultKeyType.ED25519) {
                                            stringResource(R.string.vault_key_type_ed25519_recommended)
                                        } else {
                                            t.label
                                        }
                                    )
                                    Surface(
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                        shape = RoundedCornerShape(4.dp),
                                    ) {
                                        Text(
                                            stringResource(
                                                when (t) {
                                                    VaultKeyType.WIREGUARD -> R.string.vault_gen_cat_tunnel
                                                    VaultKeyType.AGE -> R.string.vault_gen_cat_crypto
                                                    VaultKeyType.OPENPGP -> R.string.vault_gen_cat_sign
                                                    VaultKeyType.X509_CERT, VaultKeyType.X509_CSR -> R.string.vault_gen_cat_cert
                                                    else -> R.string.vault_gen_cat_ssh
                                                }
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                        )
                                    }
                                }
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
                    if (keyType == VaultKeyType.X509_CERT || keyType == VaultKeyType.X509_CSR) {
                        OutlinedTextField(
                            value = subjectAlternativeNames,
                            onValueChange = { subjectAlternativeNames = it },
                            label = { Text(stringResource(R.string.vault_x509_san_label)) },
                            minLines = 1,
                            maxLines = 3,
                            modifier = Modifier.fillMaxWidth().bringIntoViewOnFocus(),
                        )
                        Text(
                            stringResource(R.string.vault_x509_san_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (error != null) {
                        Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        stringResource(
                            when (keyType) {
                                VaultKeyType.WIREGUARD -> R.string.vault_gen_hint_wireguard
                                VaultKeyType.AGE -> R.string.vault_gen_hint_age
                                VaultKeyType.OPENPGP -> R.string.vault_gen_hint_openpgp
                                VaultKeyType.X509_CERT -> R.string.vault_gen_hint_x509_cert
                                VaultKeyType.X509_CSR -> R.string.vault_gen_hint_x509_csr
                                else -> R.string.vault_gen_hint_ssh
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    // 第二步：显示公钥（可复制/可选中）
                    Text(
                        stringResource(
                            if (keyType.isSsh) R.string.ssh_key_saved_instruction else R.string.vault_gen_saved_instruction,
                            savedName ?: "",
                        ),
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
                        stringResource(if (keyType.isSsh) R.string.ssh_key_after_copy_hint else R.string.vault_gen_saved_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
                                runCatching {
                                    VaultKeyGenerator.generate(
                                        keyType,
                                        uid = uid,
                                        subjectAlternativeNames = subjectAlternativeNames,
                                    )
                                }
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
                                    // 只新建：预检后同名被占也拒绝，不覆盖已有私钥
                                    val isX509Certificate = keyType == VaultKeyType.X509_CERT
                                    repository.insertNew(
                                        name = finalName,
                                        value = if (isX509Certificate) {
                                            "${pair.publicText.trim()}\n${pair.privateText.trim()}"
                                        } else {
                                            pair.privateText
                                        },
                                        description = description.trim().ifBlank { resources.getString(R.string.vault_gen_desc_with_type, vaultGenTypeLabel(keyType)) },
                                        group = group.trim().ifBlank { "SSH" },
                                        publicKey = if (isX509Certificate) "" else pair.publicText,
                                        type = if (isX509Certificate) CredentialType.MTLS else "",
                                    )
                                    publicKey = pair.publicText
                                    savedName = finalName
                                } catch (ce: kotlinx.coroutines.CancellationException) {
                                    throw ce
                                } catch (e: IllegalStateException) {
                                    AppLog.w("SshKeyPairDialog", "key generation refused for existing name", e)
                                    error = String.format(nameTakenTemplate, CredentialVaultRepository.normalizeName(name))
                                } catch (e: Throwable) {
                                    error = resources.getString(R.string.ssh_key_save_failed, e.message)
                                }
                            }.onFailure { e ->
                                error = when (e) {
                                    is X509KeyGenerator.InvalidSubjectAlternativeNameException ->
                                        resources.getString(R.string.vault_x509_san_invalid)
                                    is java.security.NoSuchAlgorithmException ->
                                        resources.getString(R.string.ssh_key_unsupported_type, keyType.label)
                                    else -> resources.getString(R.string.ssh_key_generate_failed, e.message)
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

/** SSH 类密钥（公钥进 authorized_keys）；其余类型的公开材料用途不同，文案分开。 */
private val VaultKeyType.isSsh: Boolean
    get() = when (this) {
        VaultKeyType.WIREGUARD, VaultKeyType.AGE, VaultKeyType.OPENPGP,
        VaultKeyType.X509_CERT, VaultKeyType.X509_CSR -> false
        else -> true
    }

/** 描述预填用的类型名：SSH 类带 SSH 前缀，证书类写明自签 / CSR。 */
private fun vaultGenTypeLabel(type: VaultKeyType): String = when (type) {
    VaultKeyType.X509_CERT -> "X.509 self-signed certificate"
    VaultKeyType.X509_CSR -> "PKCS#10 CSR"
    else -> if (type.isSsh) "SSH ${type.label}" else type.label
}
