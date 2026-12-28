package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
import me.rerere.rikkahub.data.model.TerminalCustomKey
import me.rerere.rikkahub.data.model.TerminalCustomKeyKind
import me.rerere.rikkahub.ui.components.ai.ExtensionEmptyState
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ItemAction
import me.rerere.rikkahub.ui.components.ui.ItemActionMenu
import me.rerere.rikkahub.ui.components.ui.RikkaDeleteConfirmDialog
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import org.koin.compose.koinInject

/**
 * 终端自定义键管理页：增删改、上下排序、开关显示。
 *
 * 与快捷命令管理页同路子（Scaffold + LargeFlexibleTopAppBar + LazyColumn + FAB +
 * 弹窗编辑 + 删除确认），但自定义键是全局一套，不按连接分套，所以没有套切换；
 * 也没有“恢复默认”（没有系统预设可恢复）。每次操作都立即写回设置，不攒“未保存”状态。
 *
 * 显示开关放行内：一键开关比进编辑页再切更快；关掉的键不显示在键栏里，
 * 但仍存在设置里，行内能再打开。
 */
@Composable
fun TerminalCustomKeysPage() {
    val settingsStore: SettingsStore = koinInject()
    val settings = LocalSettings.current
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var showAddDialog by remember { mutableStateOf(false) }
    var editIndex by remember { mutableStateOf<Int?>(null) }
    var deleteIndex by remember { mutableStateOf<Int?>(null) }
    // 编辑会话计数：每次打开新增/编辑弹窗都 +1，弹窗内的草稿以它为 rememberSaveable
    // 的键——重开弹窗一定读到最新的初始值（取消后重开不残留旧草稿），同一次打开内
    // 旋转屏幕仍保留草稿。
    var editSession by remember { mutableIntStateOf(0) }

    val displayList = settings.terminalCustomKeys

    fun saveDisplayList(list: List<TerminalCustomKey>) {
        scope.launch {
            settingsStore.update { current ->
                current.copy(terminalCustomKeys = list)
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
                title = { Text(stringResource(R.string.terminal_custom_keys_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = ::openAddDialog) {
                Icon(
                    HugeIcons.Add01,
                    contentDescription = stringResource(R.string.terminal_custom_keys_add_title),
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
            // 自定义键全局保存，所有终端通用；关掉开关的键不显示在键栏里，但仍保存在这里。
            Text(
                text = stringResource(R.string.terminal_custom_keys_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (displayList.isEmpty()) {
                    item {
                        ExtensionEmptyState(
                            message = stringResource(R.string.terminal_custom_keys_empty_title),
                            description = stringResource(R.string.terminal_custom_keys_empty_hint),
                            icon = HugeIcons.ComputerTerminal01,
                        )
                    }
                }
                // 键用下标：自定义键没有稳定 id（标签可能重复），行内又无
                // 记忆态，上下移动时按下标换位即可，不会串行。
                itemsIndexed(displayList, key = { index, _ -> index }) { index, key ->
                    TerminalCustomKeyCard(
                        key = key,
                        onEdit = { openEditDialog(index) },
                        onDelete = { deleteIndex = index },
                        onToggleVisible = {
                            saveDisplayList(
                                displayList.toMutableList().apply {
                                    set(index, key.copy(enabled = !key.enabled))
                                },
                            )
                        },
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
        EditTerminalCustomKeyDialog(
            editSession = editSession,
            initial = editInitial,
            onDismiss = {
                showAddDialog = false
                editIndex = null
            },
            onConfirm = { newKey ->
                val targetIndex = editIndex
                // 下标失效（列表在弹窗打开后被别处改过）时改追加，不崩溃。
                if (targetIndex == null || displayList.getOrNull(targetIndex) == null) {
                    saveDisplayList(displayList + newKey)
                } else {
                    saveDisplayList(
                        displayList.toMutableList().apply { set(targetIndex, newKey) },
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
            title = stringResource(R.string.terminal_custom_keys_delete_title),
            message = stringResource(
                R.string.terminal_custom_keys_delete_message,
                target?.label ?: "",
            ),
            onConfirm = {
                saveDisplayList(displayList.filterIndexed { i, _ -> i != index })
                deleteIndex = null
            },
            onDismiss = { deleteIndex = null },
        )
    }
}

/** 相邻两项换位（上下排序用），返回新表，原表不动。 */
internal fun <T> List<T>.swapAdjacent(index: Int, other: Int): List<T> {
    if (index !in indices || other !in indices) return this
    return toMutableList().apply {
        val tmp = this[index]
        this[index] = this[other]
        this[other] = tmp
    }
}

@Composable
private fun TerminalCustomKeyCard(
    key: TerminalCustomKey,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleVisible: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
) {
    val visibleDescription = stringResource(R.string.terminal_custom_keys_visible)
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
                    .padding(start = 16.dp, top = 12.dp, bottom = 16.dp, end = 4.dp),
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
                    text = key.label,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = terminalCustomKeyDisplay(key),
                    // 内容行只占一行：长组合名（Ctrl+Alt+Del）在等宽 14sp 下会绕到
                    // 第 2 行，孤字贴着卡片下沿；改 12sp 后放得下，超长的用省略号，
                    // 不再绕行。底部内边距 12dp→16dp，行与卡片下沿之间留够空。
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = JetbrainsMono,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(
                checked = key.enabled,
                onCheckedChange = { onToggleVisible() },
                modifier =
                    Modifier.semantics {
                        contentDescription = visibleDescription
                    },
            )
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditTerminalCustomKeyDialog(
    editSession: Int,
    initial: TerminalCustomKey?,
    onDismiss: () -> Unit,
    onConfirm: (TerminalCustomKey) -> Unit,
) {
    var label by rememberSaveable(editSession) {
        mutableStateOf(initial?.label ?: "")
    }
    var kind by rememberSaveable(editSession) {
        mutableStateOf(initial?.kind ?: TerminalCustomKeyKind.KEY)
    }
    var ctrl by rememberSaveable(editSession) {
        mutableStateOf(initial?.ctrl ?: false)
    }
    var alt by rememberSaveable(editSession) {
        mutableStateOf(initial?.alt ?: false)
    }
    var shift by rememberSaveable(editSession) {
        mutableStateOf(initial?.shift ?: false)
    }
    var mainKey by rememberSaveable(editSession) {
        mutableStateOf(initial?.mainKey ?: "")
    }
    var text by rememberSaveable(editSession) {
        mutableStateOf(initial?.text ?: "")
    }
    var mainKeyExpanded by remember { mutableStateOf(false) }

    // 校验：标签必填；按键组合必须选主键（只选修饰键不选主键发不出东西）；
    // 文本必须非空。确认按钮按校验结果禁用，不靠弹窗后报错。
    val isValid =
        label.isNotBlank() &&
            when (kind) {
                TerminalCustomKeyKind.KEY -> mainKey.isNotBlank()
                TerminalCustomKeyKind.TEXT -> text.isNotBlank()
            }
    val mainKeyDisplay =
        TERMINAL_CUSTOM_MAIN_KEYS.firstOrNull { it.id == mainKey }?.display ?: ""

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (initial == null) {
                        R.string.terminal_custom_keys_add_title
                    } else {
                        R.string.terminal_custom_keys_edit_title
                    },
                ),
            )
        },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.terminal_quick_commands_label)) },
                    singleLine = true,
                )
                // 内容种类：按键组合 / 文本。切换种类不清空另一边的草稿，
                // 切回去还在；保存只按当前种类的字段校验。
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = kind == TerminalCustomKeyKind.KEY,
                        onClick = { kind = TerminalCustomKeyKind.KEY },
                        label = { Text(stringResource(R.string.terminal_custom_keys_kind_key)) },
                    )
                    FilterChip(
                        selected = kind == TerminalCustomKeyKind.TEXT,
                        onClick = { kind = TerminalCustomKeyKind.TEXT },
                        label = { Text(stringResource(R.string.terminal_custom_keys_kind_text)) },
                    )
                }
                if (kind == TerminalCustomKeyKind.KEY) {
                    // 修饰键三个开关：Ctrl/Alt/Shift，可全不选（裸键即主键本身）。
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = ctrl,
                            onClick = { ctrl = !ctrl },
                            label = { Text("CTRL") },
                        )
                        FilterChip(
                            selected = alt,
                            onClick = { alt = !alt },
                            label = { Text("ALT") },
                        )
                        FilterChip(
                            selected = shift,
                            onClick = { shift = !shift },
                            label = { Text("SHIFT") },
                        )
                    }
                    // 主键下拉：40 个主键放 chip 会挤爆弹窗，下拉框更紧凑。
                    ExposedDropdownMenuBox(
                        expanded = mainKeyExpanded,
                        onExpandedChange = { mainKeyExpanded = !mainKeyExpanded },
                    ) {
                        OutlinedTextField(
                            value = mainKeyDisplay,
                            onValueChange = {},
                            readOnly = true,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                            label = { Text(stringResource(R.string.terminal_custom_keys_main_key)) },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = mainKeyExpanded)
                            },
                            singleLine = true,
                        )
                        ExposedDropdownMenu(
                            expanded = mainKeyExpanded,
                            onDismissRequest = { mainKeyExpanded = false },
                            // 菜单限高 320dp：40 个主键全展开会盖住弹窗标题、伸出屏幕外；
                            // 限高后菜单在输入框下方展开，不盖标题，内部滚动找目标。
                            modifier = Modifier.heightIn(max = 320.dp),
                        ) {
                            TERMINAL_CUSTOM_MAIN_KEYS.forEach { def ->
                                TerminalCustomMainKeyMenuItem(
                                    def = def,
                                    selected = def.id == mainKey,
                                    onClick = {
                                        mainKey = def.id
                                        mainKeyExpanded = false
                                    },
                                )
                            }
                        }
                    }
                    if (mainKey.isBlank()) {
                        Text(
                            text = stringResource(R.string.terminal_custom_keys_main_key_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.terminal_custom_keys_text)) },
                        minLines = 2,
                        maxLines = 6,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(
                        TerminalCustomKey(
                            label = label.trim(),
                            kind = kind,
                            ctrl = ctrl,
                            alt = alt,
                            shift = shift,
                            mainKey = mainKey,
                            text = text.trim(),
                            enabled = initial?.enabled ?: true,
                        ),
                    )
                },
                enabled = isValid,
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

/**
 * 主键下拉的一行：紧凑行高 36dp（一行一个主键，40 个找目标不用滑多次）。
 *
 * 不用 DropdownMenuItem：它内部有 48dp 的最小高，只改 contentPadding 缩不下去；
 * 这里直接用 Row + clickable，行高自己定。当前已选的主键用主色标出，
 * 找目标时一眼看到现在选的是哪个。
 */
@Composable
private fun TerminalCustomMainKeyMenuItem(
    def: TerminalCustomMainKeyDef,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(36.dp)
                .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = def.display,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                LocalContentColor.current
            },
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}
