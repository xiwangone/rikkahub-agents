package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.setting.SettingTextField
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.input.nestedscroll.nestedScroll
import me.rerere.rikkahub.ui.theme.CustomColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AddCircle
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.CappedLazyColumn
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import androidx.compose.ui.platform.LocalResources
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.vault.CredentialMeta
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.VaultOrganizeEntry
import me.rerere.rikkahub.data.vault.VaultOrganizeFinding
import me.rerere.rikkahub.data.vault.applyPresetMeta
import me.rerere.rikkahub.data.vault.planVaultOrganize
import me.rerere.rikkahub.data.vault.presetUpdateAvailable
import me.rerere.rikkahub.data.vault.suggestVaultGroup
import me.rerere.rikkahub.data.vault.VaultReferenceSync
import me.rerere.rikkahub.data.vault.logAccess
import me.rerere.rikkahub.data.vault.recentAudit
import me.rerere.rikkahub.data.vault.decryptValue
import me.rerere.rikkahub.data.vault.fingerprint
import me.rerere.rikkahub.data.vault.deleteTrashedIfUnchanged
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.setting.SshKeyPairDialog
import me.rerere.rikkahub.ui.components.vault.vaultGroupLabel
import me.rerere.rikkahub.ui.components.vault.sortVaultEntries
import me.rerere.rikkahub.ui.components.vault.VaultTypeMark
import me.rerere.rikkahub.ui.components.vault.vaultTypeLabelText
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.compose.koinInject
import androidx.compose.material3.TopAppBar
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** 按排序键给凭证列表排序（"created" 最近添加、"name" 名称、默认 "updated" 最近更新）。 */

/**
 * 密钥列表（三级页）：分组展示 + 小眼睛显隐 + 新增/编辑/删除。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultCredentialsPage() {
    val repository: CredentialVaultRepository = koinInject()
    // 改名需要同步配置引用（与工具路径行为一致），因此拿到这两处依赖
    val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore = koinInject()
    val sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository = koinInject()
    val telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences = koinInject()
    val scope = rememberCoroutineScope()

    var entries by remember { mutableStateOf<List<VaultCredentialEntity>>(emptyList()) }
    var revealedNames by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showEditor by remember { mutableStateOf<EditorMode?>(null) }
    var deleteTarget by remember { mutableStateOf<VaultCredentialEntity?>(null) }
    var showKeyGen by remember { mutableStateOf(false) }
    var showFileImport by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var typeFilter by remember { mutableStateOf("") }
    // 视图：默认「平铺」（全库按排序连排，条目多时好找）；可切「按分组」分块浏览
    var groupedView by remember { mutableStateOf(false) }
    // 「按分组」视图下被收起的分组（只影响展示，不持久化）
    var collapsedGroups by remember { mutableStateOf(emptySet<String>()) }
    // 排序：默认「最近更新」（凭证多时按时间比按名称常找）；可切「最近添加 / 名称」
    var sortOrder by remember { mutableStateOf("used") }
    // 重复检测（按值指纹精确判定；只在需要时查，避免每次进页面都全库解密）
    var duplicateGroups by remember { mutableStateOf<List<List<String>>?>(null) }
    var lastUsedByName by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }

    suspend fun refresh() {
        lastUsedByName = runCatching { repository.recentAudit(500) }.getOrDefault(emptyList()).groupBy { it.credentialName }.mapValues { (_, v) -> v.maxOf { it.tsMs } }
        entries = repository.getAll().filter { !me.rerere.rikkahub.data.vault.CredentialMeta.decode(it.metaJson).containsKey("trashed_at") }
    }

    // 一键整理预览（null = 未打开）；只看元数据，不读值
    var organizeFindings by remember { mutableStateOf<List<VaultOrganizeFinding>?>(null) }
    var organizeTotal by remember { mutableStateOf(0) }
    // 回收站列表（null = 未打开）；永久删除只在回收站内
    var trashEntries by remember { mutableStateOf<List<VaultCredentialEntity>?>(null) }
    var permanentTarget by remember { mutableStateOf<VaultCredentialEntity?>(null) }

    suspend fun moveToTrash(entry: VaultCredentialEntity) {
        if (repository.setTrashed(entry.name, trashed = true)) {
            repository.logAccess(entry.name, "manual", "trash")
        }
    }

    suspend fun loadTrash() {
        trashEntries = repository.getAll()
            .filter { CredentialMeta.decode(it.metaJson).containsKey("trashed_at") }
            .sortedBy { it.name }
    }

    LaunchedEffect(Unit) { refresh() }

    fun toggleReveal(entry: VaultCredentialEntity) {
        val name = entry.name
        revealedNames =
            if (name in revealedNames) revealedNames - name
            else revealedNames + name
    }

    var dupeDeleteGroup by remember { mutableStateOf<List<String>?>(null) }
    duplicateGroups?.let { groups ->
        AlertDialog(
            onDismissRequest = { duplicateGroups = null },
            title = { Text(stringResource(R.string.vault_dupes_title)) },
            text = {
                if (groups.isEmpty()) {
                    Text(stringResource(R.string.vault_dupes_empty))
                } else {
                    Column {
                        Text(
                            stringResource(
                                R.string.vault_dupes_summary,
                                groups.size,
                                groups.sumOf { it.size },
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        CappedLazyColumn {
                            items(groups.size, key = { it }) { index ->
                                val group = groups[index]
                                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                    group.forEach { name ->
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = name,
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .clickable {
                                                        val entry = entries.firstOrNull { it.name == name }
                                                        if (entry != null) {
                                                            duplicateGroups = null
                                                            showEditor = EditorMode.Edit(entry)
                                                        }
                                                    }
                                                    .padding(vertical = 6.dp),
                                            )
                                            IconButton(onClick = {
                                                deleteTarget = entries.firstOrNull { it.name == name }
                                            }) {
                                                Icon(
                                                    HugeIcons.Cancel01,
                                                    stringResource(R.string.vault_delete),
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }
                                    TextButton(onClick = { dupeDeleteGroup = group }) {
                                        Text(stringResource(R.string.vault_dupes_keep_first))
                                    }
                                    if (index < groups.lastIndex) HorizontalDivider()
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { duplicateGroups = null }) {
                    Text(stringResource(R.string.vault_cancel))
                }
            },
        )
    }
    dupeDeleteGroup?.let { group ->
        val extras = group.drop(1)
        AlertDialog(
            onDismissRequest = { dupeDeleteGroup = null },
            title = { Text(stringResource(R.string.vault_dupes_keep_first)) },
            text = {
                Text(
                    stringResource(
                        R.string.vault_dupes_delete_extras_confirm,
                        group.first(),
                        extras.joinToString(", "),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    dupeDeleteGroup = null
                    scope.launch {
                        extras.forEach { name ->
                            repository.getByName(name)?.let { moveToTrash(it) }
                        }
                        refresh()
                        duplicateGroups = repository.findDuplicateGroups()
                    }
                }) { Text(stringResource(R.string.vault_move_to_trash), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { dupeDeleteGroup = null }) {
                    Text(stringResource(R.string.vault_cancel))
                }
            },
        )
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                        ) {
                            Text(
                                stringResource(R.string.vault_list_title),
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            // 条目数做小胶囊徽标，不再挤进标题括号里
                            Box(
                                modifier = Modifier
                                    .background(
                                        MaterialTheme.colorScheme.primaryContainer,
                                        RoundedCornerShape(999.dp),
                                    )
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = entries.size.toString(),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                )
                            }
                        }
                    },
                navigationIcon = { BackButton() },
                actions = {
                    IconButton(onClick = { showFileImport = true }) {
                        Icon(HugeIcons.FileImport, stringResource(R.string.vault_file_import))
                    }
                    IconButton(onClick = { showKeyGen = true }) {
                        Icon(HugeIcons.Key01, stringResource(R.string.vault_new_key))
                    }
                    IconButton(onClick = { showEditor = EditorMode.Create() }) {
                        Icon(HugeIcons.AddCircle, stringResource(R.string.vault_new))
                    }
                    Box {
                        var moreMenuOpen by remember { mutableStateOf(false) }
                        IconButton(onClick = { moreMenuOpen = true }) {
                            Icon(HugeIcons.MoreVertical, stringResource(R.string.more_options))
                        }
                        DropdownMenu(
                            expanded = moreMenuOpen,
                            onDismissRequest = { moreMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.vault_dupes_title)) },
                                onClick = {
                                    moreMenuOpen = false
                                    scope.launch { duplicateGroups = repository.findDuplicateGroups() }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.vault_organize_title)) },
                                onClick = {
                                    moreMenuOpen = false
                                    scope.launch {
                                        val all = repository.getAll()
                                        val lastUsed = runCatching { repository.recentAudit(500) }.getOrDefault(emptyList())
                                            .groupBy { it.credentialName }
                                            .mapValues { (_, v) -> v.maxOf { it.tsMs } }
                                        organizeTotal = all.size
                                        organizeFindings = planVaultOrganize(
                                            all.map {
                                                VaultOrganizeEntry(
                                                    it.name, it.type, it.grp,
                                                    CredentialMeta.decode(it.metaJson), it.valueLength, lastUsed[it.name],
                                                )
                                            },
                                            System.currentTimeMillis(),
                                        )
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.vault_trash)) },
                                onClick = {
                                    moreMenuOpen = false
                                    scope.launch { loadTrash() }
                                },
                            )
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { padding ->
        if (entries.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
            ) {
                Icon(HugeIcons.Key01, null, modifier = Modifier.padding(8.dp))
                Text(stringResource(R.string.vault_empty_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.vault_empty_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = { showEditor = EditorMode.Create() }) { Text(stringResource(R.string.vault_new)) }
            }
        } else {
            // 取 Context 须在 @Composable 作用域内：LazyColumn 的 content lambda 不是 @Composable。
            val ctx = androidx.compose.ui.platform.LocalContext.current
            // 搜索过滤＋排序＋分组只在输入/条目变化时重算：原来在 LazyColumn content 里直接算，
            // 每敲一字都全量过滤＋排序＋重分组并重组整个列表（卡顿主因）。content lambda 不是
            // @Composable，不能在里面 remember，所以把派生列表提到这里。
            val query = searchQuery.trim().lowercase()
            val filtered = remember(entries, query, typeFilter) {
                entries.filter {
                    (query.isEmpty() ||
                        it.name.lowercase().contains(query) ||
                        it.description.lowercase().contains(query) ||
                        it.grp.lowercase().contains(query)) &&
                        (typeFilter.isEmpty() || it.type == typeFilter)
                }
            }
            val grouped = remember(filtered) { filtered.groupBy { it.grp } }
            val groupLabels = remember(grouped) { grouped.keys.associateWith { vaultGroupLabel(ctx, it) } }
            val orderedGroups = remember(grouped, groupLabels) {
                grouped.keys.sortedBy { g -> groupLabels[g]?.lowercase() ?: g.lowercase() }
            }
            val sortedGroups = remember(grouped, sortOrder, lastUsedByName) {
                grouped.mapValues { (_, list) -> sortVaultEntries(list, sortOrder, lastUsedByName) }
            }
            val flatList = remember(filtered, sortOrder, lastUsedByName) { sortVaultEntries(filtered, sortOrder, lastUsedByName) }
            LazyColumn(
                modifier = Modifier.fillMaxSize().imePadding().padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
            ) {
                // 搜索框（名称/描述/分组过滤）
                item(key = "search") {
                    SettingTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.vault_search_hint)) },
                        leadingIcon = { Icon(HugeIcons.Search01, null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) { Icon(HugeIcons.Cancel01, null) }
                            }
                        },
                        singleLine = true,
                    )
                }

                // 类型筛选：条目多时按类型快速定位（存储值仍是英文标识，仅显示层本地化）
                val typeOptions = entries.map { it.type }.filter { it.isNotBlank() }.distinct().sorted()
                if (typeOptions.isNotEmpty()) {
                    item(key = "type_filter") {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        ) {
                            FilterChip(
                                selected = typeFilter.isEmpty(),
                                onClick = { typeFilter = "" },
                                label = { Text(stringResource(R.string.vault_type_filter_all)) },
                            )
                            typeOptions.forEach { t ->
                                FilterChip(
                                    selected = typeFilter == t,
                                    onClick = { typeFilter = t },
                                    label = { Text(vaultTypeLabelText(t)) },
                                    leadingIcon = { VaultTypeMark(t, size = 20.dp) },
                                )
                            }
                        }
                    }
                }

                // 排序 + 视图：合到一行（横向滚动）。原先各占一行，两行筛选把列表压掉
                // 约 100dp，而它们互不干扰，可以并列。
                item(key = "sort_view") {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.compact),
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    ) {
                        listOf(
                            "used" to R.string.vault_sort_used,
                            "updated" to R.string.vault_sort_updated,
                            "created" to R.string.vault_sort_created,
                            "name" to R.string.vault_sort_name,
                        ).forEach { (key, res) ->
                            FilterChip(
                                selected = sortOrder == key,
                                onClick = { sortOrder = key },
                                label = { Text(stringResource(res)) },
                            )
                        }
                        FilterChip(
                            selected = !groupedView,
                            onClick = { groupedView = false },
                            label = { Text(stringResource(R.string.vault_view_flat)) },
                        )
                        FilterChip(
                            selected = groupedView,
                            onClick = { groupedView = true },
                            label = { Text(stringResource(R.string.vault_view_grouped)) },
                        )
                    }
                }

                // 按组展示：组间按组名字母序（好找） + 组内排序 + 搜索过滤
                // 过滤/排序/分组已在 LazyColumn 外用 remember 算好（见上），这里只读结果。
                if (groupedView) {
                    orderedGroups.forEach { group ->
                        val collapsed = group in collapsedGroups
                        item(key = "group_$group") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            collapsedGroups =
                                                if (collapsed) collapsedGroups - group else collapsedGroups + group
                                        }
                                        .padding(top = 8.dp, bottom = 4.dp),
                            ) {
                                Icon(
                                    imageVector = if (collapsed) HugeIcons.ArrowRight01 else HugeIcons.ArrowDown01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    vaultGroupLabel(ctx, group) + " (${grouped[group]!!.size})",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        if (collapsed) return@forEach
                        val groupList = sortedGroups[group]!!
                        groupList.forEachIndexed { idx, entry ->
                            item(key = entry.id) {
                                CredentialRow(
                                    entry = entry,
                                    revealed = entry.name in revealedNames,
                                    onRevealToggle = { toggleReveal(entry) },
                                    onEdit = { showEditor = EditorMode.Edit(entry) },
                                    onDelete = { deleteTarget = entry },
                                    shape = cardGroupItemShape(idx, groupList.size),
                                )
                            }
                        }
                    }
                } else {
                    // 平铺：全库按 sortOrder 连排（默认最近更新在前），行内带组名小标
                    flatList.forEachIndexed { idx, entry ->
                        item(key = entry.id) {
                            CredentialRow(
                                entry = entry,
                                revealed = entry.name in revealedNames,
                                onRevealToggle = { toggleReveal(entry) },
                                onEdit = { showEditor = EditorMode.Edit(entry) },
                                onDelete = { deleteTarget = entry },
                                groupLabel = vaultGroupLabel(ctx, entry.grp),
                                shape = cardGroupItemShape(idx, flatList.size),
                            )
                        }
                    }
                }
            }
        }
    }

    // 新增/编辑 BottomSheet 弹窗
    val context = androidx.compose.ui.platform.LocalContext.current
    val resources = LocalResources.current
    showEditor?.let { mode ->
        CredentialEditorDialog(
            mode = mode,
            existingGroups = (entries.map { it.grp } + "Other").distinct().sorted(),
            onDismiss = { showEditor = null },
            onSave = { oldName, name, value, description, group, publicKey, type, metaJson ->
                scope.launch {
                    try {
                        if (oldName != null && oldName != name) {
                            // 统一改名：值留空沿用原值、全字段保留、目标占用查冲突、
                            // 解密失败中止不删旧名；引用同步失败新旧两条都留。
                            val sourceBefore = repository.getByName(oldName)
                            val occupiedBefore = repository.getByName(name)
                            val outcome = repository.renameEntry(
                                oldName = oldName,
                                newName = name,
                                valueOverride = value.ifBlank { null },
                                description = description,
                                group = group,
                                publicKey = publicKey,
                                type = type,
                                metaJson = metaJson,
                            ) {
                                VaultReferenceSync.renameEverywhere(
                                    settingsStore, sshHostRepository, telegramBotPreferences, oldName, name,
                                )
                            }
                            when (outcome) {
                                is me.rerere.rikkahub.data.vault.VaultRenameOutcome.Renamed -> {
                                    repository.logAccess(oldName, "manual", "rename_from")
                                    repository.logAccess(name, "manual", "rename_to")
                                }
                                is me.rerere.rikkahub.data.vault.VaultRenameOutcome.TargetExists -> {
                                    // 类型冲突能靠对齐类型解决，值不同只能换名字——分开说，别让用户猜
                                    val message = if (outcome.typeConflict && sourceBefore != null && occupiedBefore != null) {
                                        resources.getString(
                                            R.string.vault_rename_target_type_conflict,
                                            sourceBefore.type,
                                            occupiedBefore.type,
                                        )
                                    } else {
                                        resources.getString(R.string.vault_rename_target_exists)
                                    }
                                    android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
                                    return@launch
                                }
                                me.rerere.rikkahub.data.vault.VaultRenameOutcome.DecryptFailed -> {
                                    android.widget.Toast.makeText(
                                        context,
                                        resources.getString(R.string.vault_rename_decrypt_failed),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                    return@launch
                                }
                                is me.rerere.rikkahub.data.vault.VaultRenameOutcome.PartialSync -> {
                                    android.widget.Toast.makeText(
                                        context,
                                        resources.getString(
                                            R.string.vault_rename_sync_failed,
                                            outcome.message?.let { " ($it)" }.orEmpty(),
                                        ),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                    return@launch
                                }
                                else -> {
                                    android.widget.Toast.makeText(
                                        context,
                                        resources.getString(R.string.vault_rename_target_exists),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                    return@launch
                                }
                            }
                        } else if (oldName == null) {
                            // 新建只许新建：同名已存在明确拒绝，绝不静默覆盖已有条目
                            try {
                                repository.insertNew(
                                    name = name,
                                    value = value,
                                    description = description,
                                    group = group,
                                    publicKey = publicKey,
                                    type = type,
                                    metaJson = metaJson,
                                )
                            } catch (e: IllegalStateException) {
                                AppLog.w("VaultCredentialsPage", "create refused for existing name $name", e)
                                android.widget.Toast.makeText(
                                    context,
                                    resources.getString(R.string.vault_credential_name_taken, name),
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                return@launch
                            }
                        } else {
                            repository.save(
                                name = name,
                                value = value,
                                description = description,
                                group = group,
                                publicKey = publicKey,
                                type = type,
                                metaJson = metaJson,
                            )
                        }
                        showEditor = null
                        refresh()
                    } catch (e: IllegalArgumentException) {
                        // 校验类失败（命名规范/值不可见）：提示并留在编辑器，不崩（闪退修复）
                        android.widget.Toast.makeText(context, e.message, android.widget.Toast.LENGTH_SHORT).show()
                    } catch (e: GeneralSecurityException) {
                        // 密钥不可用（KeyStore 损坏/锁死/StrongBox 故障）：保存失败，提示并留在编辑器，不崩
                        AppLog.e("VaultCredentialsPage", "failed to save credential: keystore unavailable", e)
                        android.widget.Toast.makeText(
                            context,
                            resources.getString(R.string.common_keystore_unavailable),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    } catch (e: ProviderException) {
                        AppLog.e("VaultCredentialsPage", "failed to save credential: keystore provider failure", e)
                        android.widget.Toast.makeText(
                            context,
                            resources.getString(R.string.common_keystore_unavailable),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    } catch (e: IOException) {
                        AppLog.e("VaultCredentialsPage", "failed to save credential: keystore io failure", e)
                        android.widget.Toast.makeText(
                            context,
                            resources.getString(R.string.common_keystore_unavailable),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            },
        )
    }

    // 删除确认
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.vault_delete_confirm_title, target.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(UiSpacing.compact)) {
                    Text(stringResource(R.string.vault_delete_confirm_text))
                    // 值预览：掩码 + 指纹（不是明文），用于确认删的是哪一条
                    val preview =
                        remember(target) {
                            runCatching {
                                repository.decryptValue(target)?.let { v ->
                                    val masked = if (v.length <= 8) "****" else v.take(4) + "…" + v.takeLast(4)
                                    // 指纹算不出时只显示掩码（不把 null 拼进文案）。
                                    val fp = repository.fingerprint(v)?.take(8)
                                    if (fp != null) "$masked　·　fp $fp" else masked
                                }
                            }.getOrNull()
                        }
                    if (preview != null) {
                        Text(
                            text = preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        scope.launch {
                            moveToTrash(target)
                            refresh()
                            if (duplicateGroups != null) {
                                duplicateGroups = repository.findDuplicateGroups()
                            }
                        }
                    },
                ) { Text(stringResource(R.string.vault_move_to_trash), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text(stringResource(R.string.vault_cancel)) } },
        )
    }


    // 一键整理预览：只报告 + 应用安全元数据修正（分组建议/预置刷新/类型补全），值永不触碰
    organizeFindings?.let { findings ->
        val dialogContext = androidx.compose.ui.platform.LocalContext.current
        val dialogResources = LocalResources.current
        AlertDialog(
            onDismissRequest = { organizeFindings = null },
            title = { Text(stringResource(R.string.vault_organize_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.vault_organize_summary, organizeTotal, findings.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    if (findings.isEmpty()) {
                        Text(stringResource(R.string.vault_organize_empty))
                    } else {
                        CappedLazyColumn {
                            items(findings.size, key = { it }) { index ->
                                val f = findings[index]
                                val kindLabel = stringResource(
                                    when (f.kind) {
                                        "placeholder" -> R.string.vault_organize_kind_placeholder
                                        "duplicate_value" -> R.string.vault_organize_kind_duplicate
                                        "unclassified_type" -> R.string.vault_organize_kind_unclassified
                                        "group_suggestion" -> R.string.vault_organize_kind_group
                                        "meta_missing_endpoint" -> R.string.vault_organize_kind_endpoint
                                        "preset_update_available" -> R.string.vault_organize_kind_preset
                                        "expiry" -> R.string.vault_organize_kind_expiry
                                        "stale_unused" -> R.string.vault_organize_kind_stale
                                        "in_trash" -> R.string.vault_organize_kind_trash
                                        else -> R.string.vault_organize_kind_other
                                    },
                                )
                                Text(
                                    text = "${f.name} · $kindLabel",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(vertical = 3.dp),
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    organizeFindings = null
                    scope.launch {
                        var regrouped = 0
                        findings.filter { it.kind == "group_suggestion" }.forEach { f ->
                            val entry = repository.getByName(f.name) ?: return@forEach
                            val target = suggestVaultGroup(f.name) ?: return@forEach
                            repository.save(entry.name, "", entry.description, target, entry.publicKey, entry.type, entry.metaJson)
                            regrouped++
                        }
                        var presetRefreshed = 0
                        findings.filter { it.kind == "preset_update_available" }.forEach { f ->
                            val entry = repository.getByName(f.name) ?: return@forEach
                            val meta = CredentialMeta.decode(entry.metaJson)
                            val preset = presetUpdateAvailable(meta) ?: return@forEach
                            repository.save(
                                entry.name, "", entry.description, entry.grp, entry.publicKey,
                                entry.type, CredentialMeta.encode(applyPresetMeta(meta, preset)),
                            )
                            presetRefreshed++
                        }
                        val backfilled = repository.backfillMissingTypes()
                        repository.logAccess("", "manual", "organize_apply")
                        refresh()
                        android.widget.Toast.makeText(
                            dialogContext,
                            dialogResources.getString(
                                R.string.vault_organize_applied, regrouped, presetRefreshed, backfilled,
                            ),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                }) { Text(stringResource(R.string.vault_organize_apply)) }
            },
            dismissButton = {
                TextButton(onClick = { organizeFindings = null }) {
                    Text(stringResource(R.string.vault_cancel))
                }
            },
        )
    }

    // 回收站：恢复或永久删除（永久删除只在这里）
    trashEntries?.let { trashed ->
        AlertDialog(
            onDismissRequest = { trashEntries = null },
            title = { Text(stringResource(R.string.vault_trash_title, trashed.size)) },
            text = {
                if (trashed.isEmpty()) {
                    Text(stringResource(R.string.vault_trash_empty))
                } else {
                    CappedLazyColumn {
                        items(trashed.size, key = { trashed[it].id }) { index ->
                            val entry = trashed[index]
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f).padding(vertical = 6.dp),
                                )
                                TextButton(onClick = {
                                    scope.launch {
                                        if (repository.setTrashed(entry.name, trashed = false)) {
                                            repository.logAccess(entry.name, "manual", "restore")
                                        }
                                        loadTrash()
                                        refresh()
                                    }
                                }) { Text(stringResource(R.string.vault_trash_restore)) }
                                TextButton(onClick = { permanentTarget = entry }) {
                                    Text(
                                        stringResource(R.string.vault_trash_permanent_delete),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { trashEntries = null }) {
                    Text(stringResource(R.string.vault_cancel))
                }
            },
        )
    }
    permanentTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { permanentTarget = null },
            title = { Text(stringResource(R.string.vault_trash_permanent_delete)) },
            text = { Text(stringResource(R.string.vault_trash_permanent_confirm, target.name)) },
            confirmButton = {
                TextButton(onClick = {
                    permanentTarget = null
                    scope.launch {
                        // Conditional: a restore/edit since the dialog opened
                        // aborts the delete instead of removing a live entry.
                        if (repository.deleteTrashedIfUnchanged(target)) {
                            repository.logAccess(target.name, "manual", "permanent_delete")
                        }
                        loadTrash()
                        refresh()
                    }
                }) {
                    Text(
                        stringResource(R.string.vault_trash_permanent_delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { permanentTarget = null }) {
                    Text(stringResource(R.string.vault_cancel))
                }
            },
        )
    }

    // 文件型凭证导入（PEM/kubeconfig/云凭证 JSON/PKCS#12）
    if (showFileImport) {
        VaultFileImportDialog(
            onDismiss = { showFileImport = false },
            onImported = {
                showFileImport = false
                scope.launch { refresh() }
            },
        )
    }

    // 生成 SSH 密钥对（私钥存凭证库 + 显示公钥）
    if (showKeyGen) {
        SshKeyPairDialog(
            credentialName = "",
            defaultGroup = "SSH",
            onDismiss = { showKeyGen = false },
            onSaved = { _ ->
                showKeyGen = false
                scope.launch { refresh() }
            },
        )
    }
}
