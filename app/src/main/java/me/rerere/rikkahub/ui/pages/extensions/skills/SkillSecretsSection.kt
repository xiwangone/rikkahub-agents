package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.skills.js.SkillSecretInputProblem
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.theme.CustomColors

/**
 * JS secret management on the skill detail page. Only names are listed;
 * values go straight into encrypted storage and are never read back into
 * the UI, so editing always means entering a fresh value.
 */
@Composable
fun SkillSecretsSection(
    secretNames: List<String>,
    ambiguousSecretCount: Int = 0,
    onSave: (name: String, value: String, isNew: Boolean, onResult: (SkillSecretInputProblem, Boolean) -> Unit) -> Unit,
    onRemove: (name: String, onResult: (Boolean) -> Unit) -> Unit,
    showMessage: (String) -> Unit,
) {
    var editingName by remember { mutableStateOf<String?>(null) }
    var showAddDialog by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<String?>(null) }

    val savedMsg = stringResource(R.string.skill_secrets_saved)
    val saveFailedMsg = stringResource(R.string.skill_secrets_save_failed)
    val deletedMsg = stringResource(R.string.skill_secrets_deleted)
    val nameInvalidMsg = stringResource(R.string.skill_secrets_name_invalid)
    val nameTakenMsg = stringResource(R.string.skill_secrets_name_taken)
    val valueRequiredMsg = stringResource(R.string.skill_secrets_value_required)

    fun problemMessage(problem: SkillSecretInputProblem): String = when (problem) {
        SkillSecretInputProblem.NAME_BLANK,
        SkillSecretInputProblem.NAME_INVALID -> nameInvalidMsg
        SkillSecretInputProblem.NAME_TAKEN -> nameTakenMsg
        SkillSecretInputProblem.VALUE_BLANK,
        SkillSecretInputProblem.VALUE_TOO_LONG -> valueRequiredMsg
        SkillSecretInputProblem.OK -> saveFailedMsg
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.skill_secrets_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.skill_secrets_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (ambiguousSecretCount > 0) {
                Text(
                    text = stringResource(
                        R.string.skill_secrets_ambiguous_legacy,
                        ambiguousSecretCount,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (secretNames.isEmpty()) {
                Text(
                    text = stringResource(R.string.skill_secrets_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            secretNames.forEach { name ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { editingName = name }) {
                        Icon(
                            imageVector = HugeIcons.PencilEdit01,
                            contentDescription = stringResource(R.string.edit),
                        )
                    }
                    IconButton(onClick = { deleteTarget = name }) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = stringResource(R.string.delete),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            FilledTonalButton(
                onClick = { showAddDialog = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = HugeIcons.Add01,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.skill_secrets_add),
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }

    if (showAddDialog) {
        SkillSecretDialog(
            initialName = "",
            nameEditable = true,
            onDismiss = { showAddDialog = false },
            onConfirm = { name, value ->
                onSave(name, value, true) { problem, stored ->
                    when {
                        stored -> {
                            showAddDialog = false
                            showMessage(savedMsg)
                        }
                        problem != SkillSecretInputProblem.OK ->
                            showMessage(problemMessage(problem))
                        else -> showMessage(saveFailedMsg)
                    }
                }
            },
        )
    }

    editingName?.let { name ->
        SkillSecretDialog(
            initialName = name,
            nameEditable = false,
            onDismiss = { editingName = null },
            onConfirm = { _, value ->
                onSave(name, value, false) { problem, stored ->
                    when {
                        stored -> {
                            editingName = null
                            showMessage(savedMsg)
                        }
                        problem != SkillSecretInputProblem.OK ->
                            showMessage(problemMessage(problem))
                        else -> showMessage(saveFailedMsg)
                    }
                }
            },
        )
    }

    RikkaConfirmDialog(
        show = deleteTarget != null,
        title = stringResource(R.string.delete),
        confirmText = stringResource(R.string.delete),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            deleteTarget?.let { name ->
                onRemove(name) { removed ->
                    showMessage(if (removed) deletedMsg else saveFailedMsg)
                }
            }
            deleteTarget = null
        },
        onDismiss = { deleteTarget = null },
    ) {
        Text(stringResource(R.string.skill_secrets_delete_confirm, deleteTarget ?: ""))
    }
}

@Composable
private fun SkillSecretDialog(
    initialName: String,
    nameEditable: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (name: String, value: String) -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    var value by remember(initialName) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (nameEditable) R.string.skill_secrets_add else R.string.edit
                )
            )
        },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    enabled = nameEditable,
                    singleLine = true,
                    label = { Text(stringResource(R.string.skill_secrets_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.skill_secrets_value)) },
                    supportingText = {
                        Text(stringResource(R.string.skill_secrets_value_hint))
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name, value) }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
