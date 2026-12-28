package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.ui.pages.extensions.skills.SkillEnabledFilter
import me.rerere.rikkahub.ui.pages.extensions.skills.bulkDisableSkills
import me.rerere.rikkahub.ui.pages.extensions.skills.bulkEnableSkills
import me.rerere.rikkahub.ui.pages.extensions.skills.filterSkills
import me.rerere.rikkahub.ui.pages.extensions.skills.filterSkillsByEnabled
import kotlin.uuid.Uuid

@Composable
fun ModeInjectionsContent(
    modeInjections: List<PromptInjection.ModeInjection>,
    selectedIds: Set<Uuid>,
    onToggle: (Uuid, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    colors: ListItemColors = ListItemDefaults.segmentedColors(),
    onManage: (() -> Unit)? = null,
) {
    ExtensionList(
        items = modeInjections,
        modifier = modifier,
        contentPadding = contentPadding,
        onManage = onManage,
        key = { it.id },
    ) { injection, shapes ->
        ExtensionListItem(
            title = injection.name.ifBlank { stringResource(R.string.extension_content_unnamed) },
            checked = selectedIds.contains(injection.id),
            onCheckedChange = { checked -> onToggle(injection.id, checked) },
            shapes = shapes,
            colors = colors,
        )
    }
}

@Composable
fun LorebooksContent(
    lorebooks: List<Lorebook>,
    selectedIds: Set<Uuid>,
    onToggle: (Uuid, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    colors: ListItemColors = ListItemDefaults.segmentedColors(),
    onManage: (() -> Unit)? = null,
) {
    ExtensionList(
        items = lorebooks,
        modifier = modifier,
        contentPadding = contentPadding,
        onManage = onManage,
        key = { it.id },
    ) { lorebook, shapes ->
        ExtensionListItem(
            title = lorebook.name.ifBlank { stringResource(R.string.extension_content_unnamed_lorebook) },
            description = lorebook.description,
            checked = selectedIds.contains(lorebook.id),
            onCheckedChange = { checked -> onToggle(lorebook.id, checked) },
            shapes = shapes,
            colors = colors,
        )
    }
}

/** Pending bulk enable/disable waiting for count confirmation. */
private data class PendingSkillBulk(
    val enable: Boolean,
    val names: Set<String>,
    val autoLoadCount: Int,
)

@Composable
fun SkillsContent(
    skills: List<SkillMetadata>,
    enabledSkills: Set<String>,
    onToggle: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    colors: ListItemColors = ListItemDefaults.segmentedColors(),
    onManage: (() -> Unit)? = null,
    onBulkUpdate: ((Set<String>) -> Unit)? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filterName by rememberSaveable { mutableStateOf(SkillEnabledFilter.ALL.name) }
    val filter = SkillEnabledFilter.entries.firstOrNull { it.name == filterName } ?: SkillEnabledFilter.ALL
    var pendingBulk by remember { mutableStateOf<PendingSkillBulk?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val visibleSkills =
        remember(skills, query, enabledSkills, filter) {
            filterSkillsByEnabled(filterSkills(skills, query), enabledSkills, filter)
        }
    val enabledCount = remember(skills, enabledSkills) { skills.count { it.name in enabledSkills } }
    val doneMessage = stringResource(R.string.skill_selector_bulk_done)
    val undoLabel = stringResource(R.string.history_page_undo)

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(contentPadding),
        ) {
            SkillSelectorHeader(
                query = query,
                onQueryChange = { query = it },
                filter = filter,
                onFilterChange = { filterName = it.name },
                shownCount = visibleSkills.size,
                enabledCount = enabledCount,
                totalCount = skills.size,
                showBulk = onBulkUpdate != null,
                onBulkRequest = { enable, targets ->
                    val names = targets.map { it.name }.toSet()
                    val changed =
                        if (enable) {
                            names - enabledSkills
                        } else {
                            names intersect enabledSkills
                        }
                    if (changed.isNotEmpty()) {
                        pendingBulk =
                            PendingSkillBulk(
                                enable = enable,
                                names = changed,
                                autoLoadCount = targets.count { it.autoLoad && it.name in changed },
                            )
                    }
                },
                visibleSkills = visibleSkills,
                allSkills = skills,
            )
            Spacer(Modifier.height(8.dp))
            if (visibleSkills.isEmpty()) {
                Text(
                    text = stringResource(R.string.skills_page_search_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                ExtensionList(
                    items = visibleSkills,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(0.dp),
                    onManage = onManage,
                    key = { it.skillDir.absolutePath },
                ) { skill, shapes ->
                    ExtensionListItem(
                        title = skill.name,
                        description = skill.description,
                        checked = enabledSkills.contains(skill.name),
                        onCheckedChange = { checked -> onToggle(skill.name, checked) },
                        shapes = shapes,
                        colors = colors,
                    )
                }
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(16.dp),
        )
    }

    pendingBulk?.let { pending ->
        SkillBulkConfirmDialog(
            pending = pending,
            onDismiss = { pendingBulk = null },
            onConfirm = {
                pendingBulk = null
                val previous = enabledSkills
                val updated =
                    if (pending.enable) {
                        bulkEnableSkills(enabledSkills, pending.names)
                    } else {
                        bulkDisableSkills(enabledSkills, pending.names)
                    }
                onBulkUpdate?.invoke(updated)
                scope.launch {
                    val result =
                        snackbarHostState.showSnackbar(
                            message = doneMessage,
                            actionLabel = undoLabel,
                        )
                    if (result == SnackbarResult.ActionPerformed) {
                        onBulkUpdate?.invoke(previous)
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillSelectorHeader(
    query: String,
    onQueryChange: (String) -> Unit,
    filter: SkillEnabledFilter,
    onFilterChange: (SkillEnabledFilter) -> Unit,
    shownCount: Int,
    enabledCount: Int,
    totalCount: Int,
    showBulk: Boolean,
    onBulkRequest: (Boolean, List<SkillMetadata>) -> Unit,
    visibleSkills: List<SkillMetadata>,
    allSkills: List<SkillMetadata>,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.skills_page_search)) },
            leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.cancel),
                        )
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            shape = CircleShape,
            colors =
                TextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceBright,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceBright,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SkillFilterChip(
                label = stringResource(R.string.skill_selector_filter_all),
                selected = filter == SkillEnabledFilter.ALL,
                onClick = { onFilterChange(SkillEnabledFilter.ALL) },
            )
            SkillFilterChip(
                label = stringResource(R.string.skill_selector_filter_enabled),
                selected = filter == SkillEnabledFilter.ENABLED,
                onClick = { onFilterChange(SkillEnabledFilter.ENABLED) },
            )
            SkillFilterChip(
                label = stringResource(R.string.skill_selector_filter_disabled),
                selected = filter == SkillEnabledFilter.DISABLED,
                onClick = { onFilterChange(SkillEnabledFilter.DISABLED) },
            )
        }
        Text(
            text = stringResource(R.string.skill_selector_count, shownCount, enabledCount, totalCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showBulk) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilledTonalButton(onClick = { onBulkRequest(true, visibleSkills) }) {
                    Text(stringResource(R.string.skill_selector_enable_filtered))
                }
                OutlinedButton(onClick = { onBulkRequest(false, visibleSkills) }) {
                    Text(stringResource(R.string.skill_selector_disable_filtered))
                }
                TextButton(onClick = { onBulkRequest(true, allSkills) }) {
                    Text(stringResource(R.string.skill_selector_enable_all))
                }
                TextButton(onClick = { onBulkRequest(false, allSkills) }) {
                    Text(stringResource(R.string.skill_selector_disable_all))
                }
            }
        }
    }
}

@Composable
private fun SkillFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1, softWrap = false) },
    )
}

@Composable
private fun SkillBulkConfirmDialog(
    pending: PendingSkillBulk,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (pending.enable) {
                        R.string.skill_selector_bulk_enable_title
                    } else {
                        R.string.skill_selector_bulk_disable_title
                    },
                    pending.names.size,
                ),
            )
        },
        text = {
            Text(
                if (pending.enable) {
                    stringResource(
                        R.string.skill_selector_bulk_enable_message,
                        pending.names.size,
                        pending.autoLoadCount,
                    )
                } else {
                    stringResource(R.string.skill_selector_bulk_disable_message, pending.names.size)
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
fun QuickMessagesContent(
    quickMessages: List<QuickMessage>,
    selectedIds: Set<Uuid>,
    onToggle: (Uuid, Boolean) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    colors: ListItemColors = ListItemDefaults.segmentedColors(),
    onManage: (() -> Unit)? = null,
) {
    ExtensionList(
        items = quickMessages,
        modifier = modifier,
        contentPadding = contentPadding,
        onManage = onManage,
        key = { it.id },
    ) { quickMessage, shapes ->
        ExtensionListItem(
            title = quickMessage.title.ifBlank { stringResource(R.string.extension_content_unnamed) },
            description = quickMessage.content,
            descriptionMaxLines = 2,
            checked = selectedIds.contains(quickMessage.id),
            onCheckedChange = { checked -> onToggle(quickMessage.id, checked) },
            shapes = shapes,
            colors = colors,
        )
    }
}

@Composable
private fun <T> ExtensionList(
    items: List<T>,
    modifier: Modifier,
    contentPadding: PaddingValues,
    onManage: (() -> Unit)?,
    key: ((T) -> Any)? = null,
    itemContent: @Composable (item: T, shapes: ListItemShapes) -> Unit,
) {
    val itemKey: ((Int, T) -> Any)? = key?.let { keyOf -> { _, item -> keyOf(item) } }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
    ) {
        itemsIndexed(items = items, key = itemKey) { index, item ->
            itemContent(item, ListItemDefaults.segmentedShapes(index = index, count = items.size))
        }
        if (onManage != null) {
            item {
                ManageButton(onClick = onManage)
            }
        }
    }
}

@Composable
private fun ExtensionListItem(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shapes: ListItemShapes,
    colors: ListItemColors,
    description: String = "",
    descriptionMaxLines: Int = 3,
) {
    SegmentedListItem(
        checked = checked,
        onCheckedChange = onCheckedChange,
        shapes = shapes,
        colors = colors,
        supportingContent =
            if (description.isNotBlank()) {
                {
                    Text(
                        text = description,
                        maxLines = descriptionMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                null
            },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = null)
        },
    ) {
        Text(title)
    }
}

@Composable
private fun ManageButton(onClick: () -> Unit) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        FilledTonalButton(onClick = onClick) {
            Icon(
                imageVector = HugeIcons.Settings03,
                contentDescription = null,
                modifier = Modifier.size(ButtonDefaults.IconSize),
            )
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(R.string.extension_content_manage))
        }
    }
}

@Composable
fun ExtensionEmptyState(
    message: String,
    description: String? = null,
    buttonText: String? = null,
    onAction: (() -> Unit)? = null,
    icon: ImageVector = HugeIcons.Package,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier =
                Modifier
                    .size(72.dp)
                    .background(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialShapes.Cookie9Sided.toShape(),
                    ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (description != null) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        if (buttonText != null && onAction != null) {
            FilledTonalButton(onClick = onAction) {
                Icon(
                    imageVector = HugeIcons.Link01,
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(buttonText)
            }
        }
    }
}
