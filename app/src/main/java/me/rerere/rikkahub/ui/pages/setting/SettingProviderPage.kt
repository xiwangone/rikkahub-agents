package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import android.net.Uri
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Search01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.chatgpt.ChatGPTAccountRepository
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.datastore.ProviderDescriptors
import me.rerere.rikkahub.data.gemini.GeminiAccountRepository
import me.rerere.rikkahub.data.grok.GrokAccountRepository
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.utils.baseUrlOrNull
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.components.ui.decodeProviderSetting
import me.rerere.rikkahub.ui.components.ui.rememberReorderCommitState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import androidx.compose.foundation.layout.Box
import me.rerere.rikkahub.ui.pages.setting.components.ProviderRequirement
import me.rerere.rikkahub.ui.pages.setting.components.ProviderTypeSheet
import me.rerere.rikkahub.ui.pages.setting.components.oauthAccountCountFor
import me.rerere.rikkahub.ui.pages.setting.components.providerTypeName
import me.rerere.rikkahub.ui.scanner.QRResult
import me.rerere.rikkahub.ui.scanner.ScanQRCode
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid

/**
 * 供应商搜索匹配：名字、类型 key/本地化类型名、模型 ID/显示名都算。
 * 以前只含名字，搜 "openai" 类型或某个模型名搜不到对应供应商。
 */
internal fun ProviderSetting.matchesProviderQuery(
    query: String,
    typeName: String = "",
): Boolean {
    val q = query.trim()
    if (q.isBlank()) return true
    if (name.contains(q, ignoreCase = true)) return true
    if (providerKey.contains(q, ignoreCase = true)) return true
    if (typeName.contains(q, ignoreCase = true)) return true
    return models.filterByKeywords(q).isNotEmpty()
}

/**
 * 列表可见性：搜索词与「只看已启用」是与关系，禁用的提供商只在开关关着时出现。
 * 纯函数，供单测直接覆盖；组合层只负责把状态传进来。
 */
internal fun List<ProviderSetting>.filterVisibleProviders(
    query: String,
    typeNames: Map<Uuid, String>,
    showEnabledOnly: Boolean,
): List<ProviderSetting> =
    filter { provider ->
        (!showEnabledOnly || provider.enabled) &&
            provider.matchesProviderQuery(query, typeNames[provider.id].orEmpty())
    }

/**
 * 手动置顶：把目标项移到列表第 0 位，其余项保持相对顺序；目标不在列表里时原样返回。
 * 纯函数，供单测直接覆盖。
 */
internal fun List<ProviderSetting>.pinProviderToTop(targetId: Uuid): List<ProviderSetting> {
    val target = firstOrNull { it.id == targetId } ?: return this
    return listOf(target) + filter { it.id != targetId }
}

/**
 * 克隆提供商：副本插在原条目后一位；目标不在列表里时追加到末尾。
 * 副本对象由调用方用 copyProvider 造好（新 id、后缀名），这里只负责放位置。
 * 纯函数，供单测直接覆盖。
 */
internal fun List<ProviderSetting>.withDuplicatedProvider(
    target: ProviderSetting,
    copy: ProviderSetting,
): List<ProviderSetting> {
    val updated = toMutableList()
    val index = indexOfFirst { it.id == target.id }
    if (index >= 0) updated.add(index + 1, copy) else updated.add(copy)
    return updated
}

/** 克隆后的名字：原名 + 本地化后缀，中间一个空格（"OpenAI 副本"）。 */
internal fun duplicateProviderName(name: String, copySuffix: String): String = "$name $copySuffix"

/** 长按弹窗的置顶动作：抽出来是为避开弹窗里再套三层 lambda 的嵌套深度。 */
private fun pinProviderToTop(vm: SettingVM, target: ProviderSetting) {
    vm.updateSettings { current ->
        current.copy(providers = current.providers.pinProviderToTop(target.id))
    }
}

/**
 * 给每个模型换新随机 id：复制提供商 / 从模板新建时用。
 * 模型 id 全局按 id 查找（findProvider / 选择器 LazyColumn key），两个提供商共用同一批 id
 * 会让选择器 key 冲突崩溃、选中的模型发到错误的提供商。
 */
internal fun ProviderSetting.withFreshModelIds(): ProviderSetting =
    copyProvider(models = models.map { it.copy(id = Uuid.random()) })

/** 长按弹窗的复制动作：新 id + 后缀名 + 模型新 id，插在原条目后一位。 */
private fun duplicateProvider(vm: SettingVM, target: ProviderSetting, copySuffix: String) {
    val copy =
        target.copyProvider(
            id = Uuid.random(),
            name = duplicateProviderName(target.name, copySuffix),
        ).withFreshModelIds()
    vm.updateSettings { current ->
        current.copy(providers = current.providers.withDuplicatedProvider(target, copy))
    }
}

@Composable
fun SettingProviderPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    // 订阅类提供商的账号数：每种 OAuth 类型全应用只有一个账号池
    //（ChatGPT 与 Codex 各自独立），列表卡片的"未登录"标签就读这几份数据。
    val codexAccountRepository = koinInject<CodexAccountRepository>()
    val chatgptAccountRepository = koinInject<ChatGPTAccountRepository>()
    val geminiAccountRepository = koinInject<GeminiAccountRepository>()
    val grokAccountRepository = koinInject<GrokAccountRepository>()
    val codexAccounts by codexAccountRepository.accounts.collectAsStateWithLifecycle()
    val chatgptEntries by chatgptAccountRepository.entries.collectAsStateWithLifecycle()
    val geminiAccounts by geminiAccountRepository.accounts.collectAsStateWithLifecycle()
    val grokAccounts by grokAccountRepository.accounts.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var searchQuery by remember { mutableStateOf("") }
    // 只看已启用：视图过滤，跟搜索框同一口径——仅当次会话有效，跨启动不保留，
    // 新开页面默认全量展示，禁用的提供商不会被静默藏起来。进详情页返回与旋转后仍在。
    var showEnabledOnly by rememberSaveable { mutableStateOf(false) }
    val lazyListState = rememberLazyListState()
    var providerToDelete by remember { mutableStateOf<ProviderSetting?>(null) }
    // 长按打开的操作弹窗（置顶 / 复制 / 删除）；删除点确认后才走下面的删除确认弹窗。
    var providerActions by remember { mutableStateOf<ProviderSetting?>(null) }
    // 拖动只改本地顺序，停手后统一提交一次（每格都写设置会让整列重组、拖动明显卡顿）
    val reorderCommit =
        rememberReorderCommitState(
            items = settings.providers,
            key = { it.id },
            // 过滤态下列表下标与全量 providers 不一致（直接套用会移动错项）→ 仅未过滤时允许排序
            enabled = searchQuery.isBlank() && !showEnabledOnly,
            onCommit = { vm.updateSettings { current -> current.copy(providers = it) } },
        )
    val reorderableState =
        rememberReorderableLazyListState(lazyListState) { from, to ->
            reorderCommit.onMove(from.key, to.key)
        }

    // 类型名是本地化的（providerTypeName 是 @Composable），先在组合层算好再过滤，
    // 不能在 remember 的计算块里调 @Composable。
    val providerTypeNames = settings.providers.associate { it.id to providerTypeName(it.providerKey) }
    val providersByQuery =
        remember(settings.providers, searchQuery, providerTypeNames, showEnabledOnly) {
            settings.providers.filterVisibleProviders(searchQuery, providerTypeNames, showEnabledOnly)
        }
    // 非过滤态用拖动本地顺序（拖动即时反馈）；过滤态下标与全量不一致 → 不参与排序
    val isFiltering = searchQuery.isNotBlank() || showEnabledOnly
    val filteredProviders = if (isFiltering) providersByQuery else reorderCommit.items

    // 新增的提供商插在列表最前，用户若已滚到下面就看不见；搜索词还可能把它整个过滤掉。
    // 设置是异步写入的 → 先记下待滚的 id，等新项真的进了 filteredProviders 再滚，滚完即清。
    // 用 rememberSaveable：本组合被重建（如进详情页再返回、配置变更）时，待滚意图不能丢
    var pendingScrollId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(pendingScrollId, filteredProviders) {
        val id = pendingScrollId ?: return@LaunchedEffect
        val index = filteredProviders.indexOfFirst { it.id.toString() == id }
        if (index >= 0) {
            lazyListState.animateScrollToItem(index)
            pendingScrollId = null
        }
    }
    // 新建详情页保存后回列表：滚动请求经进程内 holder 跨页传一次，用完即清。
    val newProviderScrollId by NewProviderScrollRequest.providerId.collectAsStateWithLifecycle()
    LaunchedEffect(newProviderScrollId) {
        newProviderScrollId?.let {
            // 与本页 addProvider() 同口径：先清搜索词与「只看已启用」，再记待滚 id。
            // 过滤状态在列表页组合内（不在 ViewModel），详情页够不到，只能在消费滚动请求处清；
            // 不清的话，表单里关掉启用开关的新项会被「只看已启用」滤掉，待滚请求也一直挂着。
            searchQuery = ""
            showEnabledOnly = false
            pendingScrollId = it
            NewProviderScrollRequest.consume()
        }
    }

    // 新建与导入走同一条路：清搜索词与启用过滤 → 记待滚 id → 插到列表最前
    // 本页只有「新建」与「导入」两个入口，统一走 addProvider
    fun addProvider(provider: ProviderSetting) {
        // 新增留痕：只记 id/名称/类型与插入后的总数，不碰密钥与端点
        AppLog.i(
            "SettingProvider",
            "add: ${provider.id} name=${provider.name} type=${provider.providerKey} count=${settings.providers.size + 1}",
        )
        searchQuery = ""
        // 订阅类等新项默认未启用：不关掉「只看已启用」会被过滤掉，待滚请求也一直挂着
        showEnabledOnly = false
        pendingScrollId = provider.id.toString()
        vm.updateSettings { current ->
            current.copy(
                providers = listOf(provider) + current.providers,
            )
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(text = stringResource(R.string.setting_provider_page_title))
                },
                navigationIcon = {
                    BackButton()
                },
                actions = {
                    ImportProviderButton {
                        addProvider(it.copyProvider(Uuid.random()))
                    }
                    AddButton {
                        addProvider(it)
                    }
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(top = innerPadding.calculateTopPadding()),
        ) {
            // Search bar
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text(stringResource(R.string.setting_provider_page_search_providers)) },
                leadingIcon = {
                    Icon(HugeIcons.Search01, contentDescription = null)
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.accessibility_clear_text))
                        }
                    }
                },
                singleLine = true,
                shape = CircleShape,
            )

            // 只看已启用：常驻一行，不过滤时它就是个未选中的 chip，不随有无禁用项出现消失。
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
            ) {
                FilterChip(
                    selected = showEnabledOnly,
                    onClick = { showEnabledOnly = !showEnabledOnly },
                    label = { Text(stringResource(R.string.setting_provider_page_show_enabled_only)) },
                )
            }

            // 搜不到/一个没有时以前整页空白：给空态文案，新建/导入入口本来就在顶栏。
            if (filteredProviders.isEmpty()) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text =
                            stringResource(
                                when {
                                    searchQuery.isNotBlank() -> R.string.setting_provider_page_empty_search
                                    showEnabledOnly -> R.string.setting_provider_page_empty_enabled_only
                                    else -> R.string.setting_provider_page_empty
                                },
                                ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                } else {
                    LazyColumn(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .imePadding(),
                        contentPadding =
                            PaddingValues(horizontal = 16.dp, vertical = 8.dp) +
                                PaddingValues(bottom = innerPadding.calculateBottomPadding()),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                        state = lazyListState,
                    ) {
                        items(filteredProviders, key = { it.id }) { provider ->
                            ReorderableItem(
                                state = reorderableState,
                                key = provider.id,
                            ) { isDragging ->
                                ProviderItem(
                                    modifier =
                                        Modifier
                                            .scale(if (isDragging) 0.95f else 1f)
                                            .fillMaxWidth(),
                                    provider = provider,
                                    iconOverride = settings.providerIconOverrides[provider.name],
                                    oauthAccountCount =
                                        oauthAccountCountFor(
                                            provider.providerKey,
                                            codexAccounts.size,
                                            geminiAccounts.size,
                                            grokAccounts.size,
                                            chatgptEntries.count { it.credential != null },
                                        ),
                                    dragHandle = {
                                        val haptic = LocalHapticFeedback.current
                                        IconButton(
                                            onClick = {},
                                            modifier =
                                                Modifier
                                                    .longPressDraggableHandle(
                                                        onDragStarted = {
                                                            haptic.performHapticFeedback(
                                                                HapticFeedbackType.GestureThresholdActivate,
                                                            )
                                                            reorderCommit.onDragStart()
                                                        },
                                                        onDragStopped = {
                                                            haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                                            reorderCommit.onDragStop()
                                                        },
                                                    ),
                                        ) {
                                            Icon(
                                                imageVector = HugeIcons.DragDropHorizontal,
                                                contentDescription = null,
                                            )
                                        }
                                    },
                                    onClick = {
                                        navController.navigate(
                                            Screen.SettingProviderDetail(providerId = provider.id.toString()),
                                        )
                                    },
                                    onLongClick = {
                                        providerActions = provider
                                    },
                                )
                        }
                    }
                }
            }
        }

        // 长按操作弹窗：置顶 / 复制 / 删除。AlertDialog 只有确认/取消两个槽位，
        // 四个动作塞不进底部一行按钮，就把操作列进正文；删除仍走二次确认弹窗。
        providerActions?.let { target ->
            val isAlreadyFirst = settings.providers.firstOrNull()?.id == target.id
            val copySuffix = stringResource(R.string.setting_provider_page_copy_suffix)
            AlertDialog(
                onDismissRequest = { providerActions = null },
                title = {
                    Text(
                        text = target.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                text = {
                    ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(UiSpacing.field)) {
                        OutlinedButton(
                            onClick = {
                                pinProviderToTop(vm, target)
                                providerActions = null
                            },
                            enabled = !isAlreadyFirst,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.setting_provider_page_pin_to_top))
                        }
                        OutlinedButton(
                            onClick = {
                                duplicateProvider(vm, target, copySuffix)
                                providerActions = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.setting_provider_page_duplicate))
                        }
                        TextButton(
                            onClick = {
                                providerToDelete = target
                                providerActions = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.setting_provider_delete_confirm),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { providerActions = null }) {
                        Text(stringResource(R.string.setting_provider_delete_cancel))
                    }
                },
            )
        }

        providerToDelete?.let { target ->
            AlertDialog(
                onDismissRequest = { providerToDelete = null },
                title = { Text(stringResource(R.string.setting_provider_delete_title)) },
                text = {
                    Text(stringResource(R.string.setting_provider_delete_body, target.name))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            AppLog.i(
                                "SettingProvider",
                                "delete: ${target.id} name=${target.name} builtIn=${target.builtIn} count=${settings.providers.size - 1}",
                            )
                            vm.updateSettings { current ->
            current.copy(
                                    providers = current.providers.filter { it.id != target.id },
                                    // If the user removed a built-in default, remember the
                                    // intent so the re-seed pass on settings load doesn't
                                    // resurrect it. Without this gate the row just bobs to
                                    // the bottom of the list on next reload.
                                    deletedBuiltInProviderIds =
                                        if (target.builtIn) {
                                            current.deletedBuiltInProviderIds + target.id
                                        } else {
                                            current.deletedBuiltInProviderIds
                                        },
                                )
                            }
                            providerToDelete = null
                        },
                    ) {
                        Text(
                            text = stringResource(R.string.setting_provider_delete_confirm),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { providerToDelete = null }) {
                        Text(stringResource(R.string.setting_provider_delete_cancel))
                    }
                },
            )
        }
    }
}

@Composable
private fun ImportProviderButton(onAdd: (ProviderSetting) -> Unit) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    var showImportDialog by remember { mutableStateOf(false) }

    val scanQrCodeLauncher =
        rememberSafeLauncherForActivityResult(ScanQRCode()) { result ->
            handleQRResult(result, onAdd, toaster, context)
        }

    val pickImageLauncher =
        rememberSafeLauncherForActivityResult(
            ActivityResultContracts.PickVisualMedia(),
        ) { uri ->
            uri?.let {
                handleImageQRCode(it, onAdd, toaster, context)
            }
        }

    IconButton(
        onClick = {
            showImportDialog = true
        },
    ) {
        Icon(HugeIcons.FileImport, stringResource(R.string.accessibility_import))
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.setting_provider_page_import_dialog_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
            },
            text = {
                ScrollableDialogContent(
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_import_dialog_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.inline),
                    ) {
                        // 主要操作：扫描二维码
                        Button(
                            onClick = {
                                showImportDialog = false
                                scanQrCodeLauncher.launch(null)
                            },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(44.dp),
                            shape = MaterialTheme.shapes.large,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Camera01,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.setting_provider_page_scan_qr_code),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }

                        // 次要操作：从相册选择
                        OutlinedButton(
                            onClick = {
                                showImportDialog = false
                                pickImageLauncher.launch(
                                    androidx.activity.result.PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                                    ),
                                )
                            },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .height(44.dp),
                            shape = MaterialTheme.shapes.large,
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Image02,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.setting_provider_page_select_from_gallery),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showImportDialog = false },
                    shape = MaterialTheme.shapes.large,
                ) {
                    Text(
                        text = stringResource(R.string.cancel),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }
}

private fun handleQRResult(
    result: QRResult,
    onAdd: (ProviderSetting) -> Unit,
    toaster: com.dokar.sonner.ToasterState,
    context: android.content.Context,
) {
    runCatching {
        when (result) {
            is QRResult.QRError -> {
                toaster.show(
                    context.getString(
                        R.string.setting_provider_page_scan_error,
                        result,
                    ),
                    type = ToastType.Error,
                )
            }

            QRResult.QRMissingPermission -> {
                toaster.show(
                    context.getString(R.string.setting_provider_page_no_permission),
                    type = ToastType.Error,
                )
            }

            is QRResult.QRSuccess -> {
                val setting = decodeProviderSetting(result.content.rawValue ?: "")
                onAdd(setting)
                toaster.show(
                    context.getString(R.string.setting_provider_page_import_success),
                    type = ToastType.Success,
                )
            }

            QRResult.QRUserCanceled -> {}
        }
    }.onFailure { error ->
        toaster.show(
            context.getString(R.string.setting_provider_page_qr_decode_failed, error.message ?: ""),
            type = ToastType.Error,
        )
    }
}

private fun handleImageQRCode(
    uri: Uri,
    onAdd: (ProviderSetting) -> Unit,
    toaster: com.dokar.sonner.ToasterState,
    context: android.content.Context,
) {
    runCatching {
        // 使用ImageUtils解析二维码
        val qrContent = ImageUtils.decodeQRCodeFromUri(context, uri)

        if (qrContent.isNullOrEmpty()) {
            toaster.show(
                context.getString(R.string.setting_provider_page_no_qr_found),
                type = ToastType.Error,
            )
            return
        }

        val setting = decodeProviderSetting(qrContent)
        onAdd(setting)
        toaster.show(
            context.getString(R.string.setting_provider_page_import_success),
            type = ToastType.Success,
        )
    }.onFailure { error ->
        toaster.show(
            context.getString(R.string.setting_provider_page_image_qr_decode_failed, error.message ?: ""),
            type = ToastType.Error,
        )
    }
}

// Add sheet entries: the convertible types in Types order, then the subscription
// providers, with the backend service last. AICore is not here: it is a singleton
// built-in and cannot be added twice. The import entry stays a separate top-bar
// button, it is not a sheet row.
private val AddProviderSheetTypes: List<String> =
    listOf(
        "openai",
        "openai_compatible",
        "google",
        "claude",
        "deepseek",
        "codex",
        "chatgpt",
        "grok",
        "gemini_oauth",
        "backend",
    )

@Composable
private fun AddButton(onAdd: (ProviderSetting) -> Unit) {
    val navController = LocalNavController.current
    var showTypeSheet by remember { mutableStateOf(false) }
    IconButton(
        onClick = {
            showTypeSheet = true
        },
    ) {
        Icon(HugeIcons.Add01, stringResource(R.string.accessibility_add_provider))
    }

    if (showTypeSheet) {
        ProviderTypeSheet(
            title = stringResource(R.string.setting_provider_page_add_provider),
            types = AddProviderSheetTypes,
            typeName = { providerTypeName(it) },
            onSelect = { type ->
                showTypeSheet = false
                when (type) {
                    // Subscription providers have no apiKey/baseUrl form: add them
                    // directly, the user signs in from the detail page.
                    "codex" -> onAdd(ProviderSetting.Codex())
                    "chatgpt" -> onAdd(ProviderSetting.ChatGPT())
                    "grok" -> onAdd(ProviderSetting.Grok())
                    "gemini_oauth" -> onAdd(ProviderSetting.GeminiOAuth())
                    // Anything else opens the detail page with an empty form;
                    // the draft lives only in memory until Save.
                    else -> navController.navigate(Screen.SettingProviderDetailNew(providerKey = type))
                }
            },
            onDismiss = { showTypeSheet = false },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProviderItem(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    dragHandle: @Composable () -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
    iconOverride: String? = null,
    oauthAccountCount: Int? = null,
) {
    // 未登录标签的文案在组合层取本地化串，传给纯函数做条件判断。
    val notLoggedInLabel = stringResource(R.string.setting_provider_page_not_logged_in)
    Surface(
        modifier =
            modifier.combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = cardGroupItemShape(0, 1),
        // Disabled cards keep the half-strength error-container tint and add a
        // solid error-colored outline: the tint alone is nearly invisible
        // against the page background in light theme, while a full-strength
        // pink fill read as a broken/error state. The outline marks the card
        // as disabled without repainting the whole card red.
        color = if (provider.enabled) {
            CustomColors.listItemColors.containerColor
        } else {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
        },
        border =
            if (provider.enabled) {
                null
            } else {
                BorderStroke(1.dp, MaterialTheme.colorScheme.error)
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(UiSpacing.inline),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AutoAIIcon(
                name = provider.name,
                modifier = Modifier.size(36.dp),
                iconOverride = iconOverride,
                // 名字无解时由端点域名兜底，与详情页同口径
                baseUrl = provider.baseUrlOrNull(),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
            ) {
                Text(
                    text = provider.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                    CompositionLocalProvider(LocalContentColor provides LocalContentColor.current.copy(alpha = 0.7f)) {
                        ProviderDescriptors.get(provider.id).shortDescription()
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                ) {
                    Tag(type = if (provider.enabled) TagType.SUCCESS else TagType.WARNING) {
                        Text(
                            stringResource(
                                if (provider.enabled) R.string.setting_provider_page_enabled else R.string.setting_provider_page_disabled,
                            ),
                        )
                    }
                    Tag(type = TagType.INFO) {
                        Text(
                            stringResource(
                                R.string.setting_provider_page_model_count,
                                provider.models.size,
                            ),
                        )
                    }
                    ProviderRequirement.from(provider, oauthAccountCount, notLoggedInLabel).forEach { req ->
                        Tag(type = req.severity) {
                            Text(req.label)
                        }
                    }
                }
            }
            dragHandle()
        }
    }
}
