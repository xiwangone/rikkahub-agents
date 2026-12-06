package me.rerere.rikkahub.ui.pages.setting

import android.net.Uri
import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import me.rerere.rikkahub.data.datastore.ProviderDescriptors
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
import me.rerere.rikkahub.ui.pages.setting.components.providerTypeName
import me.rerere.rikkahub.ui.scanner.QRResult
import me.rerere.rikkahub.ui.scanner.ScanQRCode
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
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

@Composable
fun SettingProviderPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var searchQuery by remember { mutableStateOf("") }
    // 只看已启用：视图过滤，跟搜索框同一口径——仅当次会话有效，跨启动不保留，
    // 新开页面默认全量展示，禁用的提供商不会被静默藏起来。进详情页返回与旋转后仍在。
    var showEnabledOnly by rememberSaveable { mutableStateOf(false) }
    val lazyListState = rememberLazyListState()
    var providerToDelete by remember { mutableStateOf<ProviderSetting?>(null) }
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
            pendingScrollId = it
            NewProviderScrollRequest.consume()
        }
    }

    // 新建与导入走同一条路：清搜索词 → 记待滚 id → 插到列表最前
    // 本页只有「新建」与「导入」两个入口，统一走 addProvider
    fun addProvider(provider: ProviderSetting) {
        searchQuery = ""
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
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                        verticalArrangement = Arrangement.spacedBy(8.dp),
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
                                        providerToDelete = provider
                                    },
                                )
                        }
                    }
                }
            }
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
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_import_dialog_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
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
        Icon(HugeIcons.Add01, "Add")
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
) {
    Surface(
        modifier =
            modifier.combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = cardGroupItemShape(0, 1),
        // Disabled providers previously got an errorContainer background, which
        // reads as a broken/error state; the enabled/disabled tag below already
        // carries the state, so all cards share one container color.
        color = CustomColors.listItemColors.containerColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                verticalArrangement = Arrangement.spacedBy(4.dp),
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
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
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
                    ProviderRequirement.from(provider).forEach { req ->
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
