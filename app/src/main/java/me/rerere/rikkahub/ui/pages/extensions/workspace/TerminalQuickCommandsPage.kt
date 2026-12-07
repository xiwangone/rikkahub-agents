package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.TerminalQuickCommand
import me.rerere.rikkahub.ui.components.ai.ExtensionEmptyState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.RikkaConfirmDialog
import me.rerere.rikkahub.ui.components.ui.RikkaDeleteConfirmDialog
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import org.koin.compose.koinInject

/** 管理页正在编辑哪一套：当前连接的专属套 / 全局默认套。 */
private enum class TerminalQuickCommandsScope {
    CURRENT,
    GLOBAL,
}

/**
 * 终端快捷命令管理页：增删改、上下排序、当前连接 / 全局默认两套切换。
 *
 * 每次操作都立即写回设置，不攒“未保存”状态：当前连接套写进
 * terminalQuickCommandsByWorkspace[workspaceId]，全局默认套写进
 * terminalQuickCommandsDefault。当前连接尚未自定义时，列表显示的是生效套
 * （全局默认或系统预设），第一次保存即落成该连接的专属套；恢复默认则删掉
 * 专属套（或把全局默认置回 null），重新回落到下一级。
 */
@Composable
fun TerminalQuickCommandsPage(
    workspaceId: String,
    isWindows: Boolean?,
) {
    val settingsStore: SettingsStore = koinInject()
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var scopeMode by remember { mutableStateOf(TerminalQuickCommandsScope.CURRENT) }
    var showAddDialog by remember { mutableStateOf(false) }
    var editIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    var showResetConfirm by remember { mutableStateOf(false) }
    // 编辑会话计数：每次打开新增/编辑弹窗都 +1，弹窗内的草稿以它为 rememberSaveable
    // 的键——重开弹窗一定读到最新的初始值（取消后重开不残留旧草稿），同一次打开内
    // 旋转屏幕仍保留草稿。
    var editSession by remember { mutableIntStateOf(0) }

    val byWorkspace = settings.terminalQuickCommandsByWorkspace
    val globalDefault = settings.terminalQuickCommandsDefault
    val displayList = when (scopeMode) {
        TerminalQuickCommandsScope.CURRENT ->
            effectiveTerminalQuickCommands(workspaceId, byWorkspace, globalDefault, isWindows)
        // 全局默认从未设置时编辑起点固定 POSIX 预设，不随当前连接平台变（见 globalTerminalQuickCommandsEditBase）。
        TerminalQuickCommandsScope.GLOBAL -> globalTerminalQuickCommandsEditBase(globalDefault)
    }
    val canReset = when (scopeMode) {
        TerminalQuickCommandsScope.CURRENT -> byWorkspace.containsKey(workspaceId)
        TerminalQuickCommandsScope.GLOBAL -> globalDefault != null
    }

    fun saveDisplayList(list: List<TerminalQuickCommand>) {
        scope.launch {
            settingsStore.update { current ->
                if (scopeMode == TerminalQuickCommandsScope.CURRENT) {
                    current.copy(
                        terminalQuickCommandsByWorkspace =
                            current.terminalQuickCommandsByWorkspace + (workspaceId to list),
                    )
                } else {
                    current.copy(terminalQuickCommandsDefault = list)
                }
            }
        }
    }

    fun resetDisplayList() {
        scope.launch {
            settingsStore.update { current ->
                if (scopeMode == TerminalQuickCommandsScope.CURRENT) {
                    current.copy(
                        terminalQuickCommandsByWorkspace =
                            current.terminalQuickCommandsByWorkspace - workspaceId,
                    )
                } else {
                    current.copy(terminalQuickCommandsDefault = null)
                }
            }
        }
    }

    fun openAddDialog() {
        editSession++
        editIndex = null
        showAddDialog = true
    }

    fun openEditDialog(index: Int) {
        editSession++
        editIndex = index
        showAddDialog = false
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.terminal_quick_commands_title)) },
                navigationIcon = { BackButton() },
                actions = {
                    if (canReset) {
                        TextButton(onClick = { showResetConfirm = true }) {
                            Text(stringResource(R.string.terminal_quick_commands_reset))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = ::openAddDialog) {
                Icon(
                    HugeIcons.Add01,
                    contentDescription = stringResource(R.string.terminal_quick_commands_add_title),
                )
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
        ) {
            // 套切换：当前连接 / 全局默认。
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = scopeMode == TerminalQuickCommandsScope.CURRENT,
                    onClick = { scopeMode = TerminalQuickCommandsScope.CURRENT },
                    label = { Text(stringResource(R.string.terminal_quick_commands_current)) },
                )
                FilterChip(
                    selected = scopeMode == TerminalQuickCommandsScope.GLOBAL,
                    onClick = { scopeMode = TerminalQuickCommandsScope.GLOBAL },
                    label = { Text(stringResource(R.string.terminal_quick_commands_global)) },
                )
            }
            // 当前连接尚未自定义时，编辑即落成专属套（之后改全局默认不再影响它）；
            // 全局默认则用于所有未自定义的工作区——先说清，再让用户改。
            if (scopeMode == TerminalQuickCommandsScope.CURRENT &&
                !byWorkspace.containsKey(workspaceId)
            ) {
                Text(
                    text = stringResource(R.string.terminal_quick_commands_current_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            if (scopeMode == TerminalQuickCommandsScope.GLOBAL) {
                Text(
                    text = stringResource(R.string.terminal_quick_commands_global_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (displayList.isEmpty()) {
                    item {
                        ExtensionEmptyState(
                            message = stringResource(R.string.terminal_quick_commands_empty_title),
                            description = stringResource(R.string.terminal_quick_commands_empty_hint),
                            icon = HugeIcons.ComputerTerminal01,
                        )
                    }
                }
                // 键用下标：命令本身没有稳定 id（label+command 可能重复），行内又无
                // 记忆态，上下移动时按下标换位即可，不会串行。
                itemsIndexed(displayList, key = { index, _ -> index }) { index, command ->
                    TerminalQuickCommandCard(
                        command = command,
                        onEdit = { openEditDialog(index) },
                        onDelete = { deleteIndex = index },
                        onMoveUp = {
                            if (index > 0) {
                                saveDisplayList(displayList.swapAdjacent(index, index - 1))
                            }
                        },
                        onMoveDown = {
                            if (index < displayList.lastIndex) {
                                saveDisplayList(displayList.swapAdjacent(index, index + 1))
                            }
                        },
                        canMoveUp = index > 0,
                        canMoveDown = index < displayList.lastIndex,
                    )
                }
            }
        }
    }

    val editInitial = editIndex?.let { displayList.getOrNull(it) }
    if (showAddDialog || editIndex != null) {
        EditTerminalQuickCommandDialog(
            editSession = editSession,
            initial = editInitial,
            onDismiss = {
                showAddDialog = false
                editIndex = null
            },
            onConfirm = { label, command ->
                val newCommand = TerminalQuickCommand(label = label, command = command)
                val targetIndex = editIndex
                // 下标失效（列表在弹窗打开后被别处改过）时改追加，不崩溃。
                if (targetIndex == null || displayList.getOrNull(targetIndex) == null) {
                    saveDisplayList(displayList + newCommand)
                } else {
                    saveDisplayList(
                        displayList.toMutableList().apply { set(targetIndex, newCommand) },
                    )
                }
                showAddDialog = false
                editIndex = null
            },
        )
    }

    deleteIndex?.let { index ->
        val target = displayList.getOrNull(index)
        RikkaDeleteConfirmDialog(
            show = target != null,
            title = stringResource(R.string.terminal_quick_commands_delete_title),
            message = stringResource(
                R.string.terminal_quick_commands_delete_message,
                target?.label ?: "",
            ),
            onConfirm = {
                saveDisplayList(displayList.filterIndexed { i, _ -> i != index })
                deleteIndex = null
            },
            onDismiss = { deleteIndex = null },
        )
    }

    RikkaConfirmDialog(
        show = showResetConfirm,
        title = stringResource(R.string.terminal_quick_commands_reset),
        confirmText = stringResource(R.string.terminal_quick_commands_reset),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            resetDisplayList()
            showResetConfirm = false
        },
        onDismiss = { showResetConfirm = false },
    ) {
        Text(stringResource(R.string.terminal_quick_commands_reset_message))
    }
}

/**
 * 相邻两项换位（上下排序用）在 TerminalCustomKeysPage.kt 里，泛型实现，
 * 快捷命令与自定义键共用。
 */

@Composable
private fun TerminalQuickCommandCard(
    command: TerminalQuickCommand,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
) {
    Surface(
        onClick = onEdit,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CardGroupIcon(HugeIcons.ComputerTerminal01)
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = command.label,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = command.command,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = JetbrainsMono,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onMoveUp,
                enabled = canMoveUp,
            ) {
                Icon(
                    HugeIcons.ArrowUp01,
                    contentDescription = stringResource(R.string.terminal_quick_commands_move_up),
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(
                onClick = onMoveDown,
                enabled = canMoveDown,
            ) {
                Icon(
                    HugeIcons.ArrowDown01,
                    contentDescription = stringResource(R.string.terminal_quick_commands_move_down),
                    modifier = Modifier.size(20.dp),
                )
            }
            ItemActionMenu(
                actions =
                    listOf(
                        ItemAction(
                            text = stringResource(R.string.edit),
                            icon = HugeIcons.Edit01,
                            onClick = onEdit,
                        ),
                        ItemAction(
                            text = stringResource(R.string.delete),
                            icon = HugeIcons.Delete01,
                            destructive = true,
                            onClick = onDelete,
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun EditTerminalQuickCommandDialog(
    editSession: Int,
    initial: TerminalQuickCommand?,
    onDismiss: () -> Unit,
    onConfirm: (label: String, command: String) -> Unit,
) {
    var label by rememberSaveable(editSession) {
        mutableStateOf(initial?.label ?: "")
    }
    var command by rememberSaveable(editSession) {
        mutableStateOf(initial?.command ?: "")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initial == null) {
                        R.string.terminal_quick_commands_add_title
                    } else {
                        R.string.terminal_quick_commands_edit_title
                    },
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.terminal_quick_commands_label)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = command,
                    onValueChange = { command = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.terminal_quick_commands_command)) },
                    minLines = 4,
                    maxLines = 8,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    // 名称留空时用命令本身当栏上短名；命令为空不让保存。
                    onConfirm(label.trim().ifBlank { command.trim() }, command.trim())
                },
                enabled = command.isNotBlank(),
            ) {
                Text(stringResource(R.string.assistant_page_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
