package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.skills.isBindableSkillSourceUrl
import me.rerere.rikkahub.skills.SkillOriginMeta
import me.rerere.rikkahub.skills.SkillOriginType
import me.rerere.rikkahub.skills.SkillUpdateCheck
import me.rerere.rikkahub.ui.theme.CustomColors

/**
 * Small "update available" chip shown on the skill list card and the detail origin
 * card when the persisted check state says the remote package differs. Visual
 * parameters match the store status badge (CircleShape, hairline border, 8x3dp).
 */
@Composable
fun SkillUpdateBadge(modifier: Modifier = Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = colorScheme.primaryContainer,
        contentColor = colorScheme.onPrimaryContainer,
        border = BorderStroke(1.dp, colorScheme.onPrimaryContainer.copy(alpha = 0.12f)),
    ) {
        Text(
            text = stringResource(R.string.skill_update_badge),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

/**
 * Origin card on the skill detail page: where the skill came from, whether the local
 * copy was modified, which tools it references, and — for remote origins only — the
 * manual update check with diff preview, rollback, and the auto-check switch.
 * Local origins show an explicit no-remote note instead of a dead update button.
 * A DERIVED skill additionally names its source skill and warns that source updates
 * never sync into the derived copy automatically.
 */
@Composable
fun SkillOriginSection(
    skillName: String,
    origin: SkillOriginMeta,
    localModified: Boolean,
    hasBackup: Boolean,
    declaredTools: List<String>,
    enabledToolNames: Set<String> = emptySet(),
    checkingUpdate: Boolean,
    updateCheck: SkillUpdateCheck?,
    onCheckUpdate: () -> Unit,
    onDismissUpdateCheck: () -> Unit,
    onApplyUpdate: () -> Unit,
    onRollback: () -> Unit,
    onBindSource: (String) -> Unit,
    onUnbindSource: () -> Unit = {},
    onMarkLocalCreated: () -> Unit,
    onSetAutoUpdate: (Boolean) -> Unit,
    derivedSourceHasUpdate: Boolean = false,
    derivedSourceMissing: Boolean = false,
) {
    var showBindDialog by remember { mutableStateOf(false) }
    var showUnbindDialog by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.skill_origin_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (origin.hasUpdateBadge) {
                    SkillUpdateBadge()
                }
            }
            Text(
                text = originLabel(origin),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (origin.type == SkillOriginType.DERIVED) {
                val derivedId = origin.derivedFromId
                if (!derivedId.isNullOrBlank() && derivedId != origin.derivedFromName) {
                    Text(
                        text = stringResource(R.string.skill_origin_derived_id, derivedId),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = stringResource(R.string.skill_origin_derived_fork_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
                if (derivedSourceHasUpdate) {
                    Text(
                        text = stringResource(
                            R.string.skill_origin_derived_source_update,
                            origin.derivedFromName ?: origin.derivedFromId.orEmpty(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (derivedSourceMissing) {
                    Text(
                        text = stringResource(
                            R.string.skill_origin_derived_source_missing,
                            origin.derivedFromName ?: origin.derivedFromId.orEmpty(),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            // DERIVED already names its source in the label (and id line) above.
            if (origin.type != SkillOriginType.DERIVED) {
                origin.displayAddress?.let { address ->
                    Text(
                        text = address,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Renamed local copy: name the identity the remote package still
            // declares, so update checks against that name are not a surprise.
            origin.remoteDeclaredName
                ?.takeIf { it.isNotBlank() && !it.equals(skillName, ignoreCase = true) }
                ?.let { remoteName ->
                    Text(
                        text = stringResource(R.string.skill_update_remote_declared_name_format, remoteName),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            if (localModified && origin.type != SkillOriginType.BUILTIN) {
                Text(
                    text = stringResource(R.string.skill_origin_local_modified),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (origin.lastEditor.isNotBlank()) {
                Text(
                    text = stringResource(R.string.skill_origin_last_editor, origin.lastEditor),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (declaredTools.isNotEmpty()) {
                val enabledLabel = stringResource(R.string.skill_origin_tool_enabled)
                val disabledLabel = stringResource(R.string.skill_origin_tool_disabled)
                Text(
                    text = stringResource(
                        R.string.skill_origin_declared_tools,
                        declaredTools.joinToString(", ") { tool ->
                            "$tool (${if (tool in enabledToolNames) enabledLabel else disabledLabel})"
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (origin.isRemote) {
                // 按钮可换行：大字体/窄屏下编辑与解除入口不被裁掉（#35）
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onCheckUpdate,
                        enabled = !checkingUpdate,
                    ) {
                        Text(
                            stringResource(
                                if (checkingUpdate) {
                                    R.string.skill_update_checking
                                } else {
                                    R.string.skill_update_check
                                },
                            ),
                        )
                    }
                    OutlinedButton(onClick = { showBindDialog = true }) {
                        Text(stringResource(R.string.skill_origin_edit_source))
                    }
                    OutlinedButton(onClick = { showUnbindDialog = true }) {
                        Text(stringResource(R.string.skill_origin_unbind_source))
                    }
                    if (hasBackup) {
                        OutlinedButton(onClick = onRollback) {
                            Text(stringResource(R.string.skill_update_rollback))
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.skill_update_auto),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = stringResource(R.string.skill_update_auto_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = origin.autoUpdate,
                        onCheckedChange = onSetAutoUpdate,
                    )
                }
            } else if (origin.type != SkillOriginType.BUILTIN) {
                Text(
                    text = stringResource(R.string.skill_origin_no_remote),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { showBindDialog = true }) {
                        Text(stringResource(R.string.skill_origin_bind_source))
                    }
                    if (origin.type == SkillOriginType.UNKNOWN) {
                        OutlinedButton(onClick = onMarkLocalCreated) {
                            Text(stringResource(R.string.skill_origin_mark_local))
                        }
                    }
                    if (hasBackup) {
                        OutlinedButton(onClick = onRollback) {
                            Text(stringResource(R.string.skill_update_rollback))
                        }
                    }
                }
            }
        }
    }

    if (showBindDialog) {
        BindSourceDialog(
            skillName = skillName,
            // 已绑远程源时预填当前地址，同一对话框兼作编辑入口（#35）
            initialUrl = if (origin.isRemote) origin.sourceUrl.orEmpty() else "",
            editing = origin.isRemote,
            onDismiss = { showBindDialog = false },
            onConfirm = { url ->
                showBindDialog = false
                onBindSource(url)
            },
        )
    }

    if (showUnbindDialog) {
        AlertDialog(
            onDismissRequest = { showUnbindDialog = false },
            title = { Text(stringResource(R.string.skill_origin_unbind_source)) },
            text = {
                Text(
                    stringResource(
                        R.string.skill_origin_unbind_confirm,
                        origin.displayAddress.orEmpty(),
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnbindDialog = false
                        onUnbindSource()
                    },
                ) {
                    Text(stringResource(R.string.skill_origin_unbind_source))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnbindDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    when (val check = updateCheck) {
        is SkillUpdateCheck.Available -> UpdatePreviewDialog(
            check = check,
            onDismiss = onDismissUpdateCheck,
            onApply = onApplyUpdate,
        )
        SkillUpdateCheck.UpToDate -> AlertDialog(
            onDismissRequest = onDismissUpdateCheck,
            title = { Text(stringResource(R.string.skill_update_check)) },
            text = { Text(stringResource(R.string.skill_update_up_to_date)) },
            confirmButton = {
                TextButton(onClick = onDismissUpdateCheck) {
                    Text(stringResource(R.string.skill_update_keep))
                }
            },
        )
        is SkillUpdateCheck.Failed -> AlertDialog(
            onDismissRequest = onDismissUpdateCheck,
            title = { Text(stringResource(R.string.skill_update_check)) },
            text = {
                Text(
                    if (check.code == "source_gone") {
                        stringResource(R.string.skill_update_source_gone, check.detail)
                    } else if (check.code == "rate_limited") {
                        stringResource(R.string.skill_update_rate_limited, check.detail)
                    } else {
                        stringResource(R.string.skill_update_failed, check.detail)
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = onDismissUpdateCheck) {
                    Text(stringResource(R.string.skill_update_keep))
                }
            },
        )
        SkillUpdateCheck.NotRemote, null -> Unit
    }
}

@Composable
private fun originLabel(origin: SkillOriginMeta): String = when (origin.type) {
    SkillOriginType.BUILTIN -> stringResource(R.string.skill_origin_builtin)
    SkillOriginType.ASSISTANT_CREATED -> stringResource(
        R.string.skill_origin_assistant_created,
        origin.assistantName ?: origin.assistantId.orEmpty(),
    )
    SkillOriginType.LOCAL_CREATED -> stringResource(R.string.skill_origin_local_created)
    SkillOriginType.LOCAL_FILE -> stringResource(
        R.string.skill_origin_local_file,
        origin.fileName.orEmpty(),
    )
    SkillOriginType.WORKSPACE_COPY -> stringResource(
        R.string.skill_origin_workspace_copy,
        origin.fileName.orEmpty(),
    )
    SkillOriginType.BACKUP_RESTORE -> stringResource(R.string.skill_origin_backup_restore)
    SkillOriginType.DERIVED -> stringResource(
        R.string.skill_origin_derived,
        origin.derivedFromName ?: origin.derivedFromId.orEmpty(),
    )
    SkillOriginType.REMOTE_URL -> stringResource(R.string.skill_origin_remote_url)
    SkillOriginType.REMOTE_GITHUB -> stringResource(R.string.skill_origin_remote_github)
    SkillOriginType.UNKNOWN -> stringResource(R.string.skill_origin_unknown)
}

@Composable
private fun BindSourceDialog(
    skillName: String,
    initialUrl: String = "",
    editing: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var url by remember { mutableStateOf(initialUrl) }
    var confirming by remember { mutableStateOf(false) }
    val titleRes = if (editing) R.string.skill_origin_edit_source else R.string.skill_origin_bind_source
    // 与写入侧同一校验：非法地址当场明示，不等保存失败才知道（#35）
    val urlValid = isBindableSkillSourceUrl(url)
    if (!confirming) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(titleRes)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text(stringResource(R.string.skill_origin_bind_hint)) },
                        singleLine = true,
                        isError = url.isNotBlank() && !urlValid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (url.isNotBlank() && !urlValid) {
                        Text(
                            text = stringResource(R.string.skill_origin_bind_invalid),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirming = true },
                    enabled = urlValid,
                ) {
                    Text(stringResource(titleRes))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            },
        )
    } else {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(titleRes)) },
            text = {
                Text(stringResource(R.string.skill_origin_bind_confirm, skillName, url.trim()))
            },
            confirmButton = {
                TextButton(onClick = { onConfirm(url.trim()) }) {
                    Text(stringResource(titleRes))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun UpdatePreviewDialog(
    check: SkillUpdateCheck.Available,
    onDismiss: () -> Unit,
    onApply: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.skill_update_available)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        R.string.skill_update_files,
                        check.diff.added.joinToString(", ").ifBlank { "-" },
                        check.diff.removed.joinToString(", ").ifBlank { "-" },
                        check.diff.changed.joinToString(", ").ifBlank { "-" },
                    ),
                )
                Text(
                    stringResource(
                        R.string.skill_update_lines,
                        check.skillMdAddedLines,
                        check.skillMdRemovedLines,
                    ),
                )
                check.remoteDeclaredName?.let { remoteName ->
                    Text(
                        text = stringResource(R.string.skill_update_remote_declared_name_format, remoteName),
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                if (check.newTools.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.skill_update_new_tools,
                            check.newTools.joinToString(", "),
                        ),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (check.localModified) {
                    Text(
                        text = stringResource(R.string.skill_update_local_modified_warning),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onApply) {
                Text(stringResource(R.string.skill_update_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.skill_update_keep))
            }
        },
    )
}
