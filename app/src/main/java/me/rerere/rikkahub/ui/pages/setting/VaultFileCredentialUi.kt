package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.vault.CredentialMeta
import me.rerere.rikkahub.data.vault.CredentialNameNormalizer
import me.rerere.rikkahub.data.vault.CredentialType
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultFileCredential
import me.rerere.rikkahub.data.vault.VaultMultiValue
import me.rerere.rikkahub.data.vault.logAccess
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.components.vault.formatVaultFileSize
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 文件型凭证导入：选文件 → 识别类型 → 格式校验 → 命名确认 → 加密存入。
 *
 * 校验在 [VaultFileCredential.parse]（PEM 解析/证书到期、kubeconfig YAML、
 * 云凭证 JSON、PKCS#12，上限 1MB）；校验不过明确报错，不存坏文件。
 */
@Composable
internal fun VaultFileImportDialog(
    onDismiss: () -> Unit,
    onImported: () -> Unit,
) {
    val repository: CredentialVaultRepository = koinInject()
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var parsed by remember { mutableStateOf<VaultFileCredential.ParsedFile?>(null) }
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    // 附属字段（多值）：文件主值保持 vault-file 标记，有字段时包一层 VaultMultiValue 信封。
    var fieldDrafts by remember { mutableStateOf(listOf<VaultFieldDraft>()) }
    var fieldsError by remember { mutableStateOf(false) }

    fun showSaveFailure(e: Throwable) {
        android.widget.Toast.makeText(
            context,
            resources.getString(R.string.vault_file_import_failed, e.message.orEmpty()),
            android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    fun rejectText(code: VaultFileCredential.RejectCode): String = resources.getString(
        when (code) {
            VaultFileCredential.RejectCode.EMPTY -> R.string.vault_file_reject_empty
            VaultFileCredential.RejectCode.TOO_LARGE -> R.string.vault_file_reject_too_large
            VaultFileCredential.RejectCode.UNRECOGNIZED -> R.string.vault_file_reject_unrecognized
            VaultFileCredential.RejectCode.MALFORMED -> R.string.vault_file_reject_malformed
        },
    )

    val pickLauncher = rememberSafeLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberSafeLauncherForActivityResult
        scope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    val displayName = context.contentResolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    } ?: "credential-file"
                    // 最多读上限 + 1 字节：超限文件不整份进内存，校验层据此报 TOO_LARGE
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(VaultFileCredential.MAX_FILE_BYTES + 1)
                        var offset = 0
                        while (offset < buffer.size) {
                            val read = input.read(buffer, offset, buffer.size - offset)
                            if (read < 0) break
                            offset += read
                        }
                        buffer.copyOf(offset)
                    } ?: error("openInputStream returned null")
                    VaultFileCredential.parse(displayName, bytes)
                }
            }.onFailure { if (it is CancellationException) throw it }
            when (val result = outcome.getOrNull()) {
                is VaultFileCredential.ParseOutcome.Ok -> {
                    parsed = result.file
                    name = CredentialNameNormalizer.normalizeName(
                        result.file.fileName.substringBeforeLast('.'),
                    )
                    description = result.file.fileName
                }
                is VaultFileCredential.ParseOutcome.Rejected -> {
                    android.widget.Toast.makeText(
                        context,
                        resources.getString(R.string.vault_file_import_failed, rejectText(result.code)),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
                null -> {
                    android.widget.Toast.makeText(
                        context,
                        resources.getString(
                            R.string.vault_file_import_failed,
                            outcome.exceptionOrNull()?.message.orEmpty(),
                        ),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.vault_file_import)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                Text(
                    stringResource(R.string.vault_file_import_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = { pickLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.vault_file_import_pick)) }
                parsed?.let { file ->
                    Text(
                        text = file.fileName + " · " + file.kind.id + " · " +
                            formatVaultFileSize(file.sizeBytes.toLong()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    file.notAfterMs?.let { notAfter ->
                        Text(
                            text = stringResource(
                                R.string.vault_file_not_after,
                                DateTimeFormatter.ofPattern("yyyy-MM-dd")
                                    .withZone(ZoneId.systemDefault())
                                    .format(Instant.ofEpochMilli(notAfter)),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (notAfter < System.currentTimeMillis()) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    SettingTextField(
                        value = name,
                        onValueChange = { name = CredentialNameNormalizer.foldNameChars(it) },
                        label = { Text(stringResource(R.string.vault_editor_name_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SettingTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text(stringResource(R.string.vault_editor_desc_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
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
                                label = { Text(stringResource(R.string.vault_field_name, index + 1)) },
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
                                label = { Text(stringResource(R.string.vault_field_value, index + 1)) },
                                singleLine = false,
                                isError = fieldsError,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(onClick = {
                                    fieldDrafts = fieldDrafts.filterIndexed { i, _ -> i != index }
                                }) { Text(stringResource(R.string.vault_delete)) }
                            }
                        }
                    }
                    TextButton(onClick = { fieldDrafts = fieldDrafts + VaultFieldDraft() }) {
                        Text(stringResource(R.string.vault_field_add))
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
                }
            }
        },
        confirmButton = {
            Button(
                enabled = parsed != null && name.isNotBlank() && !saving,
                onClick = {
                    val file = parsed ?: return@Button
                    saving = true
                    scope.launch {
                        try {
                            val finalName = CredentialVaultRepository.normalizeName(name)
                            if (repository.getByName(finalName) != null) {
                                android.widget.Toast.makeText(
                                    context,
                                    resources.getString(R.string.vault_credential_name_taken, finalName),
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                return@launch
                            }
                            val keptDrafts = fieldDrafts.filter {
                                it.name.isNotBlank() || it.value.isNotBlank()
                            }
                            if (keptDrafts.any { it.name.isBlank() || it.value.isBlank() }) {
                                fieldsError = true
                                return@launch
                            }
                            val fields = keptDrafts.map { draft ->
                                VaultMultiValue.Field(name = draft.name.trim(), value = draft.value.trim())
                            }
                            if (runCatching { VaultMultiValue.validate(fields) }.isFailure) {
                                fieldsError = true
                                return@launch
                            }
                            val baseValue = file.suggestedValue ?: file.encodeValue()
                            val storedValue =
                                if (fields.isEmpty()) {
                                    baseValue
                                } else {
                                    VaultMultiValue.encode(baseValue, fields, forceEnvelope = true)
                                }
                            repository.save(
                                name = finalName,
                                value = storedValue,
                                description = description,
                                group = "Other",
                                type = file.suggestedType ?: CredentialType.FILE,
                                metaJson = CredentialMeta.encode(file.meta()),
                            )
                            repository.logAccess(finalName, "manual", "file_import")
                            android.widget.Toast.makeText(
                                context,
                                resources.getString(
                                    R.string.vault_file_import_done,
                                    finalName,
                                    file.kind.id,
                                ),
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                            onImported()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: java.io.IOException) {
                            showSaveFailure(e)
                        } catch (e: java.security.GeneralSecurityException) {
                            showSaveFailure(e)
                        } catch (e: IllegalArgumentException) {
                            showSaveFailure(e)
                        } catch (e: IllegalStateException) {
                            showSaveFailure(e)
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.vault_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.vault_cancel)) }
        },
    )
}
