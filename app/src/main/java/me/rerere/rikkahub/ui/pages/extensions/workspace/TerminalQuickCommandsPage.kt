package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.utils.readBytesBounded
import me.rerere.rikkahub.utils.readUtf8Bounded
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.exportPackage
import me.rerere.rikkahub.data.files.importPackage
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
    var deleteScript by remember {
        mutableStateOf<me.rerere.rikkahub.data.files.QuickScriptMeta?>(null)
    }
    var scriptMetas by remember {
        mutableStateOf<List<me.rerere.rikkahub.data.files.QuickScriptMeta>>(emptyList())
    }
    var scriptsRefresh by remember { mutableIntStateOf(0) }
    var showResetConfirm by remember { mutableStateOf(false) }
    // 编辑会话计数：每次打开新增/编辑弹窗都 +1，弹窗内的草稿以它为 rememberSaveable
    // 的键——重开弹窗一定读到最新的初始值（取消后重开不残留旧草稿），同一次打开内
    // 旋转屏幕仍保留草稿。
    var editSession by remember { mutableIntStateOf(0) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var sortMode by rememberSaveable { mutableIntStateOf(0) } // 0 手动 1 名称 2 分组
    var groupFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    // 资源经 LocalResources 取（Composable 内 context.getString 会在配置变化后拿到过期值）
    val resources = LocalResources.current
    var historyEntries by remember { mutableStateOf<List<me.rerere.rikkahub.data.files.QuickCommandHistoryEntry>>(emptyList()) }
    LaunchedEffect(scriptsRefresh) {
        scriptMetas = withContext(Dispatchers.IO) {
            me.rerere.rikkahub.data.files.QuickScriptStore(
                java.io.File(context.filesDir, "quick-scripts"),
            ).list()
        }
    }
    LaunchedEffect(Unit) {
        historyEntries = withContext(Dispatchers.IO) {
            me.rerere.rikkahub.data.files.QuickCommandHistoryStore(
                java.io.File(context.filesDir, "quick-scripts"),
            ).list().takeLast(20).reversed()
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val store = me.rerere.rikkahub.data.files.QuickScriptStore(
                            java.io.File(context.filesDir, "quick-scripts"),
                        )
                        val bytes = store.exportPackage(
                            settings.terminalQuickCommandsDefault
                                ?: TERMINAL_QUICK_COMMANDS_POSIX,
                        )
                        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            ?: error("no output stream")
                    }.isSuccess
                }
                Toast.makeText(
                    context,
                    if (ok) R.string.terminal_quick_commands_package_done
                    else R.string.terminal_quick_commands_import_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }
    val importPackageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = context.contentResolver.openInputStream(uri)
                            ?.use { it.readBytesBounded(MAX_QUICK_SCRIPT_PACKAGE_BYTES, "script package") }
                            ?: error("no input stream")
                        val store = me.rerere.rikkahub.data.files.QuickScriptStore(
                            java.io.File(context.filesDir, "quick-scripts"),
                        )
                        store.importPackage(bytes)
                    }.getOrNull()
                }
                if (result == null) {
                    Toast.makeText(context, R.string.terminal_quick_commands_import_failed, Toast.LENGTH_SHORT).show()
                } else {
                    val (_, commands) = result
                    if (commands.isNotEmpty()) {
                        settingsStore.update { current ->
                            val base = current.terminalQuickCommandsDefault
                                ?: TERMINAL_QUICK_COMMANDS_POSIX
                            val merged = base + commands.filter { c ->
                                base.none { it.label == c.label && it.command == c.command }
                            }
                            current.copy(terminalQuickCommandsDefault = merged)
                        }
                    }
                    Toast.makeText(context, R.string.terminal_quick_commands_package_done, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val byWorkspace = settings.terminalQuickCommandsByWorkspace
    val globalDefault = settings.terminalQuickCommandsDefault
    val displayList = when (scopeMode) {
        TerminalQuickCommandsScope.CURRENT ->
            effectiveTerminalQuickCommands(workspaceId, byWorkspace, globalDefault, isWindows)
        // 全局默认从未设置时编辑起点固定 POSIX 预设，不随当前连接平台变（见 globalTerminalQuickCommandsEditBase）。
        TerminalQuickCommandsScope.GLOBAL -> globalTerminalQuickCommandsEditBase(globalDefault)
    }
    val groups = displayList.map { it.group }.filter { it.isNotBlank() }.distinct().sorted()
    val viewList = displayList.withIndex()
        .filter { (_, c) ->
            (groupFilter == null || c.group == groupFilter) &&
                (searchQuery.isBlank() || c.label.contains(searchQuery, true) ||
                    c.command.contains(searchQuery, true) || c.group.contains(searchQuery, true))
        }
        .let { list ->
            when (sortMode) {
                1 -> list.sortedBy { it.value.label.lowercase() }
                2 -> list.sortedWith(compareBy({ it.value.group.lowercase() }, { it.value.label.lowercase() }))
                else -> list
            }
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

    // 删除脚本本体并清掉两套快捷命令里引用它的条目（与助手工具删除同口径）；
    // 删除前自动备份当前版。失败明示，不静默。
    fun deleteScriptAndReferences(scriptId: String, label: String) {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    me.rerere.rikkahub.data.files.QuickScriptStore(
                        java.io.File(context.filesDir, "quick-scripts"),
                    ).delete(scriptId)
                }.getOrDefault(false)
            }
            settingsStore.update { current ->
                current.copy(
                    terminalQuickCommandsDefault = current.terminalQuickCommandsDefault?.let {
                        withoutScriptReferences(it, scriptId)
                    },
                    terminalQuickCommandsByWorkspace =
                        current.terminalQuickCommandsByWorkspace.mapValues { (_, v) ->
                            withoutScriptReferences(v, scriptId)
                        },
                )
            }
            scriptsRefresh++
            Toast.makeText(
                context,
                if (ok) {
                    resources.getString(R.string.terminal_quick_commands_deleted, label)
                } else {
                    resources.getString(R.string.terminal_quick_commands_import_failed)
                },
                Toast.LENGTH_SHORT,
            ).show()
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
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.weight(1f),
                    label = { Text(stringResource(R.string.terminal_quick_commands_search)) },
                    singleLine = true,
                )
                TextButton(onClick = { showImportDialog = true }) {
                    Text(stringResource(R.string.terminal_quick_commands_import_script))
                }
                TextButton(onClick = { exportLauncher.launch("quick-scripts.zip") }) {
                    Text(stringResource(R.string.terminal_quick_commands_export_package))
                }
                TextButton(onClick = { importPackageLauncher.launch(arrayOf("application/zip", "*/*")) }) {
                    Text(stringResource(R.string.terminal_quick_commands_import_package))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    R.string.terminal_quick_commands_sort_manual,
                    R.string.terminal_quick_commands_sort_name,
                    R.string.terminal_quick_commands_sort_group,
                ).forEachIndexed { i, res ->
                    FilterChip(
                        selected = sortMode == i,
                        onClick = { sortMode = i },
                        label = { Text(stringResource(res)) },
                    )
                }
                groups.forEach { g ->
                    FilterChip(
                        selected = groupFilter == g,
                        onClick = { groupFilter = if (groupFilter == g) null else g },
                        label = { Text(g, maxLines = 1, softWrap = false) },
                    )
                }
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
                itemsIndexed(viewList, key = { _, iv -> iv.index }) { _, iv ->
                    val index = iv.index
                    val command = iv.value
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
                        canMoveUp = sortMode == 0 && searchQuery.isBlank() && index > 0,
                        canMoveDown = sortMode == 0 && searchQuery.isBlank() && index < displayList.lastIndex,
                    )
                }
                if (scriptMetas.isNotEmpty()) {
                    item {
                        Text(
                            text = stringResource(R.string.terminal_quick_commands_scripts),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    itemsIndexed(scriptMetas, key = { _, meta -> "script-" + meta.id }) { _, meta ->
                        TerminalQuickScriptCard(
                            meta = meta,
                            onDelete = { deleteScript = meta },
                        )
                    }
                }
                item {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.terminal_quick_commands_history),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (historyEntries.isEmpty()) {
                            Text(
                                text = stringResource(R.string.terminal_quick_commands_history_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        historyEntries.forEach { e ->
                            Text(
                                text = "${quickHistoryTimeFormat.format(java.time.Instant.ofEpochMilli(e.time).atZone(java.time.ZoneId.systemDefault()))} · ${e.host} · ${e.label} · ${e.result}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontFamily = JetbrainsMono,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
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
            onConfirm = { label, command, group ->
                val newCommand = TerminalQuickCommand(label = label, command = command, group = group)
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

    if (showImportDialog) {
        ImportQuickScriptDialog(
            onDismiss = { showImportDialog = false },
            onImported = { name, content, source ->
                scope.launch {
                    val meta = withContext(Dispatchers.IO) {
                        runCatching {
                            me.rerere.rikkahub.data.files.QuickScriptStore(
                                java.io.File(context.filesDir, "quick-scripts"),
                            ).save(null, name, content, source)
                        }.getOrNull()
                    }
                    if (meta == null) {
                        Toast.makeText(context, R.string.terminal_quick_commands_import_failed, Toast.LENGTH_SHORT).show()
                    } else {
                        saveDisplayList(displayList + TerminalQuickCommand(meta.name, QUICK_SCRIPT_PREFIX + meta.id))
                        showImportDialog = false
                    }
                }
            },
        )
    }

    deleteIndex?.let { index ->
        val target = displayList.getOrNull(index)
        val targetScriptId = target?.let { quickScriptId(it.command) }
        RikkaDeleteConfirmDialog(
            show = target != null,
            title = stringResource(
                if (targetScriptId != null) {
                    R.string.terminal_quick_commands_delete_script_title
                } else {
                    R.string.terminal_quick_commands_delete_title
                },
            ),
            message = stringResource(
                if (targetScriptId != null) {
                    R.string.terminal_quick_commands_delete_script_message
                } else {
                    R.string.terminal_quick_commands_delete_message
                },
                target?.label ?: "",
            ),
            onConfirm = {
                if (targetScriptId != null && target != null) {
                    // 引用脚本的条目删除即删脚本本体并清全部引用，不留孤儿脚本。
                    deleteScriptAndReferences(targetScriptId, target.label)
                } else {
                    saveDisplayList(displayList.filterIndexed { i, _ -> i != index })
                }
                deleteIndex = null
            },
            onDismiss = { deleteIndex = null },
        )
    }

    deleteScript?.let { meta ->
        RikkaDeleteConfirmDialog(
            show = true,
            title = stringResource(R.string.terminal_quick_commands_delete_script_title),
            message = stringResource(
                R.string.terminal_quick_commands_delete_script_message,
                meta.name,
            ),
            onConfirm = {
                deleteScriptAndReferences(meta.id, meta.name)
                deleteScript = null
            },
            onDismiss = { deleteScript = null },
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

@OptIn(ExperimentalFoundationApi::class)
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
        modifier = Modifier
            .fillMaxWidth()
            // 长按直接进删除二次确认，与菜单删除同一入口。
            .combinedClickable(onClick = onEdit, onLongClick = onDelete),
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TerminalQuickScriptCard(
    meta: me.rerere.rikkahub.data.files.QuickScriptMeta,
    onDelete: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = {}, onLongClick = onDelete),
        shape = RoundedCornerShape(20.dp),
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CardGroupIcon(HugeIcons.ComputerTerminal01)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = meta.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = meta.source + " · v" + meta.version + " · " + meta.sizeBytes + " B",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = JetbrainsMono,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ItemActionMenu(
                actions = listOf(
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
    onConfirm: (label: String, command: String, group: String) -> Unit,
) {
    var label by rememberSaveable(editSession) {
        mutableStateOf(initial?.label ?: "")
    }
    var command by rememberSaveable(editSession) {
        mutableStateOf(initial?.command ?: "")
    }
    var group by rememberSaveable(editSession) {
        mutableStateOf(initial?.group ?: "")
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
                    value = group,
                    onValueChange = { group = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.terminal_quick_commands_group)) },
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
                    onConfirm(label.trim().ifBlank { command.trim() }, command.trim(), group.trim())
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


/**
 * 导入脚本：粘贴 / 文件 / URL 三路，内容存 App 私有目录，列表里以 @script 引用。
 * URL 导入先展示风险提示，下载后只落盘不执行，点按 chip 才在主机上跑。
 */
@Composable
private fun ImportQuickScriptDialog(
    onDismiss: () -> Unit,
    onImported: (name: String, content: String, source: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by rememberSaveable { mutableIntStateOf(0) } // 0 粘贴 1 文件 2 URL
    var name by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val text = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)
                            ?.use {
                                it.readUtf8Bounded(
                                    me.rerere.rikkahub.data.files.QuickScriptStore.MAX_BYTES.toLong(),
                                    "script file",
                                )
                            }
                    }.getOrNull()
                }
                if (text.isNullOrBlank()) {
                    Toast.makeText(context, R.string.terminal_quick_commands_import_failed, Toast.LENGTH_SHORT).show()
                } else {
                    content = text
                    if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/')?.removeSuffix(".sh").orEmpty()
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.terminal_quick_commands_import_script)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        R.string.terminal_quick_commands_import_paste,
                        R.string.terminal_quick_commands_import_file,
                        R.string.terminal_quick_commands_import_url,
                    ).forEachIndexed { i, res ->
                        FilterChip(
                            selected = mode == i,
                            onClick = { mode = i },
                            label = { Text(stringResource(res)) },
                        )
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.terminal_quick_commands_script_name)) },
                    singleLine = true,
                )
                when (mode) {
                    1 -> TextButton(onClick = { fileLauncher.launch(arrayOf("*/*")) }) {
                        Text(stringResource(R.string.terminal_quick_commands_import_file))
                    }
                    2 -> {
                        Text(
                            text = stringResource(R.string.terminal_quick_commands_import_url_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        OutlinedTextField(
                            value = url,
                            onValueChange = { url = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("URL") },
                            singleLine = true,
                        )
                    }
                }
                if (mode != 2) {
                    OutlinedTextField(
                        value = content,
                        onValueChange = { content = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.terminal_quick_commands_script_content)) },
                        minLines = 6,
                        maxLines = 12,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && name.isNotBlank() &&
                    (if (mode == 2) url.startsWith("http") else content.isNotBlank()),
                onClick = {
                    if (mode == 2) {
                        busy = true
                        scope.launch {
                            val text = withContext(Dispatchers.IO) {
                                runCatching {
                                    val conn = java.net.URL(url.trim()).openConnection() as java.net.HttpURLConnection
                                    conn.connectTimeout = 10_000
                                    conn.readTimeout = 15_000
                                    conn.inputStream.use {
                                        it.readUtf8Bounded(
                                            me.rerere.rikkahub.data.files.QuickScriptStore.MAX_BYTES.toLong(),
                                            "script URL",
                                        )
                                    }
                                }.getOrNull()
                            }
                            busy = false
                            if (text.isNullOrBlank() || text.toByteArray().size > 256 * 1024) {
                                Toast.makeText(context, R.string.terminal_quick_commands_import_failed, Toast.LENGTH_SHORT).show()
                            } else {
                                onImported(name.trim(), text, url.trim())
                            }
                        }
                    } else {
                        onImported(name.trim(), content, if (mode == 1) "file" else "paste")
                    }
                },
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

// DateTimeFormatter 线程安全，历史行时间格式一处定义复用。
private val quickHistoryTimeFormat: java.time.format.DateTimeFormatter =
    java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm", java.util.Locale.getDefault())

private const val MAX_QUICK_SCRIPT_PACKAGE_BYTES = 4L * 1024 * 1024
