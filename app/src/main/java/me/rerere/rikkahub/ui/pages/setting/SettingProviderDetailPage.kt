package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FloatingToolbarDefaults.ScreenOffset
import androidx.compose.material3.FloatingToolbarDefaults.floatingToolbarVerticalNestedScroll
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.components.ai.ProviderBalanceText
import me.rerere.rikkahub.ui.components.ai.providerDisplayName
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.utils.baseUrlOrNull
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.PagerTab
import me.rerere.rikkahub.ui.components.ui.PagerTabs
import me.rerere.rikkahub.ui.components.ui.RikkaDeleteConfirmDialog
import me.rerere.rikkahub.ui.components.ui.ShareSheet
import me.rerere.rikkahub.ui.components.ui.SiliconFlowPowerByIcon
import me.rerere.rikkahub.ui.components.ui.rememberShareSheetState
import me.rerere.rikkahub.ui.components.ui.switchItem
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.assistant.detail.CustomHeaders
import me.rerere.rikkahub.ui.pages.setting.components.BackendProviderConfigure
import me.rerere.rikkahub.ui.pages.setting.components.ChatGPTProviderConfigure
import me.rerere.rikkahub.ui.pages.setting.components.CodexProviderConfigure
import me.rerere.rikkahub.ui.pages.setting.components.GrokProviderConfigure
import me.rerere.rikkahub.ui.pages.setting.components.NewProviderValidationError
import me.rerere.rikkahub.ui.pages.setting.components.ProviderConfigure
import me.rerere.rikkahub.ui.pages.setting.components.ProviderConnectionTestDialog
import me.rerere.rikkahub.ui.pages.setting.components.SettingProviderBalanceOption
import me.rerere.rikkahub.ui.pages.setting.components.convertTo
import me.rerere.rikkahub.ui.pages.setting.components.isUsingDefaultBaseUrl
import me.rerere.rikkahub.ui.pages.setting.components.resetBaseUrlToDefault
import me.rerere.rikkahub.ui.pages.setting.components.validateForCreate
import me.rerere.rikkahub.ui.theme.CustomColors
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.ProviderIconOverrides
import me.rerere.rikkahub.utils.listBundledIconNames
import me.rerere.rikkahub.ui.theme.UiSpacing
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private enum class ProviderDetailTab(
    override val icon: ImageVector,
    @param:StringRes private val labelRes: Int,
) : PagerTab {
    CONFIG(HugeIcons.Tools, R.string.setting_provider_page_configuration),
    MODELS(HugeIcons.Package01, R.string.setting_provider_page_models),
    ADVANCED(HugeIcons.Settings03, R.string.setting_provider_page_advanced_settings);

    override val label: String
        @Composable get() = stringResource(labelRes)
}

// OAuth 订阅类提供商与后端服务没有分享入口。
private fun ProviderSetting.supportsShareSheet(): Boolean {
    if (this is ProviderSetting.Codex) return false
    if (this is ProviderSetting.ChatGPT) return false
    if (this is ProviderSetting.Grok) return false
    if (this is ProviderSetting.Backend) return false
    return true
}

// 新建详情页的空表单模板：与原来新建对话框的初始草稿一致。
// DeepSeek 直接用自带两个精选模型的模板；其他类型走 convertTo（会清空模型）。
// convertTo 保留原名，所以模板名要按类型重写：品牌名直接写英文；兼容入口与
// 后端服务的默认名是本地化串，调用方在组合层解析后传进来。模板函数本身
// 不是 @Composable，写死中文会被公开面检查拦，写死英文又与界面语言脱节。
internal fun newProviderTemplate(
    typeKey: String,
    compatibleName: String = "OpenAI Compatible",
    backendName: String = "Backend Service",
): ProviderSetting {
    val template =
        // DeepSeek 模板的精选模型 id 是写死的（与内置 DeepSeek 相同），新建时必须换新 id
        if (typeKey == "deepseek") ProviderSetting.DeepSeek().withFreshModelIds()
        else ProviderSetting.OpenAI().convertTo(typeKey)
    return when (typeKey) {
        "openai_compatible" -> template.copyProvider(name = compatibleName)
        "claude" -> template.copyProvider(name = "Claude")
        "google" -> template.copyProvider(name = "Google")
        "backend" -> template.copyProvider(name = backendName)
        else -> template
    }
}

@Composable
fun SettingProviderDetailPage(
    id: Uuid?,
    vm: SettingVM = koinViewModel(),
    createType: String? = null,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val isCreate = createType != null
    val compatibleName = stringResource(R.string.setting_provider_page_type_openai_compatible)
    val backendName = stringResource(R.string.backend_service)
    // 新建模式：草稿只放内存，保存才落盘；返回即丢弃，列表里不留空壳。
    var createDraft by remember(createType) {
        mutableStateOf(createType?.let { newProviderTemplate(it, compatibleName, backendName) })
    }
    val savedProvider = id?.let { lookupId -> settings.providers.find { it.id == lookupId } }
    // 显式写出非空类型：if 表达式的推断类型是可空的，只靠智能转型的话，
    // 后面闭包里捕获的可变变量会丢掉转型直接报可空。
    val provider: ProviderSetting =
        if (isCreate) {
            createDraft ?: return
        } else {
            savedProvider ?: return
        }
    val pager = rememberPagerState { ProviderDetailTab.entries.size }
    val toaster = LocalToaster.current
    val saveSuccessText = stringResource(R.string.setting_provider_page_save_success)
    val nameRequiredText = stringResource(R.string.setting_provider_page_name_required)
    val invalidBaseUrlText = stringResource(R.string.setting_provider_page_invalid_base_url)

    // 图标手动覆盖：点顶部图标打开选择器，选完写覆盖表（渲染优先级：覆盖 > 品牌匹配 > 首字母）
    val settingsStore = koinInject<SettingsStore>()
    val iconScope = rememberCoroutineScope()
    // 保存用独立作用域：新建 provider 要先等落盘完成再关页面，否则页面销毁会取消写盘
    val saveScope = rememberCoroutineScope()
    val iconContext = LocalContext.current
    var showIconPicker by remember { mutableStateOf(false) }
    val bundledIconNames = remember(iconContext) {
        listBundledIconNames(iconContext).filterNot { it.endsWith("-text.svg") }.sorted()
    }

    var selectionMode by rememberSaveable { mutableStateOf(false) }
    var selectedIds by rememberSaveable { mutableStateOf(setOf<Uuid>()) }
    var showDeleteSelectedDialog by remember { mutableStateOf(false) }
    // 配置页草稿提升到页级：HorizontalPager 会销毁切走的页，草稿放配置页里，
    // 切到“模型”页再回来就丢了；放这里切页也不丢。
    var configDraft by remember { mutableStateOf<ProviderSetting?>(null) }

    val onEdit = { newProvider: ProviderSetting ->
        vm.updateSettings { current ->
            current.copy(providers = current.providers.map { if (it.id == newProvider.id) newProvider else it })
        }
    }
    val onEditTransform: ((ProviderSetting) -> ProviderSetting) -> Unit = { transform ->
        vm.updateSettings { current ->
            current.copy(providers = current.providers.map { if (it.id == id) transform(it) else it })
        }
    }
    val onDelete = {
        AppLog.i(
            "SettingProvider",
            "deleteFromDetail: ${provider.id} name=${provider.name} builtIn=${provider.builtIn}",
        )
        // 写完再返回：删除也要等落盘，否则页面销毁会取消写盘（删除看起来没生效）
        saveScope.launch {
            vm.updateSettingsAndWait { current -> current.copy(providers = current.providers - provider) }
            navController.popBackStack()
        }
    }

    // 新建模式的保存：校验不过只弹错、不落盘、不退页；通过才插到列表最前并回列表。
    fun saveNewProvider(toSave: ProviderSetting) {
        when (toSave.validateForCreate()) {
            NewProviderValidationError.NAME_REQUIRED -> {
                toaster.show(nameRequiredText, type = ToastType.Error)
                return
            }

            NewProviderValidationError.INVALID_BASE_URL -> {
                toaster.show(invalidBaseUrlText, type = ToastType.Error)
                return
            }

            null -> {
                val saved = toSave.copyProvider(name = toSave.name.trim())
                AppLog.i(
                    "SettingProvider",
                    "addFromDetail: ${saved.id} name=${saved.name} type=${saved.providerKey} count=${settings.providers.size + 1}",
                )
                // 写完再返回：等落盘完成再关页面，否则页面销毁会取消写盘
                saveScope.launch {
                    vm.updateSettingsAndWait { current ->
                        current.copy(providers = listOf(saved) + current.providers)
                    }
                    NewProviderScrollRequest.request(saved.id.toString())
                    toaster.show(saveSuccessText, type = ToastType.Success)
                    navController.popBackStack()
                }
            }
        }
    }

    var lastPageIsConfig by remember { mutableStateOf(true) }
    val latestDraft by rememberUpdatedState(configDraft)
    val latestProvider by rememberUpdatedState(provider)
    LaunchedEffect(pager.currentPage) {
        val leavingConfig = lastPageIsConfig && pager.currentPage != ProviderDetailTab.CONFIG.ordinal
        lastPageIsConfig = pager.currentPage == ProviderDetailTab.CONFIG.ordinal
        if (leavingConfig) {
            // 切走前把草稿写回已保存的配置：不写回的话，改完 Key/地址、切到“模型”页
            // 看一眼再回来，刚才的修改全丢。模型列表与自定义请求头以已保存的为准
            // （模型页/高级页直接写库），避免保存草稿时把刚加的模型或请求头覆盖掉。
            latestDraft?.takeIf { it != latestProvider }?.let { draft ->
                onEdit(
                    draft.copyProvider(
                        name = draft.name.trim(),
                        models = latestProvider.models,
                        customHeaders = latestProvider.customHeaders,
                    ),
                )
                configDraft = null
                toaster.show(
                    saveSuccessText,
                    type = ToastType.Success,
                )
            }
        }
        if (selectionMode) {
            selectionMode = false
            selectedIds = emptySet()
        }
    }

    Scaffold(
        containerColor = CustomColors.topBarColors.containerColor,
        topBar = {
            TopAppBar(
                navigationIcon = {
                    BackButton()
                },
                colors = CustomColors.topBarColors,
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight),
                    ) {
                        AutoAIIcon(
                            provider.name,
                            modifier =
                                Modifier.size(22.dp).clickable(enabled = !isCreate) {
                                    showIconPicker = true
                                },
                            // 列表与详情必须同口径，否则会出现「列表有图标、点进去是首字母」
                            baseUrl = provider.baseUrlOrNull(),
                            iconOverride = settings.providerIconOverrides[provider.name],
                        )
                        Text(text = providerDisplayName(provider), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                actions = {
                    if (selectionMode) {
                        TextButton(
                            onClick = {
                                selectedIds =
                                    if (selectedIds.size == provider.models.size) {
                                        emptySet()
                                    } else {
                                        provider.models.map { it.id }.toSet()
                                    }
                            },
                        ) {
                            Text(stringResource(R.string.setting_provider_page_multi_select_all))
                        }
                        TextButton(
                            onClick = {
                                showDeleteSelectedDialog = true
                            },
                        ) {
                            Text(
                                stringResource(R.string.setting_provider_page_delete_selected, selectedIds.size),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        IconButton(onClick = {
                            selectedIds = emptySet()
                            selectionMode = false
                        }) {
                            Icon(HugeIcons.Cancel01, null)
                        }
                    } else if (!isCreate && provider.supportsShareSheet()) {
                        val shareSheetState = rememberShareSheetState()
                        ShareSheet(shareSheetState)
                        IconButton(
                            onClick = {
                                shareSheetState.show(provider)
                            },
                        ) {
                            Icon(HugeIcons.Share01, null)
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
        ) {
            if (isCreate) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f),
                ) {
                    SettingProviderConfigPage(
                        provider = provider,
                        draft = null,
                        onDraftChange = { createDraft = it },
                        onEdit = { saveNewProvider(it) },
                        onDelete = { navController.popBackStack() },
                        isCreate = true,
                    )
                }
            } else {
                PagerTabs(
                    pagerState = pager,
                    tabs = ProviderDetailTab.entries,
                    modifier = Modifier.padding(vertical = 4.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                )

                HorizontalPager(
                    state = pager,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f),
                ) { page ->
                    when (ProviderDetailTab.entries[page]) {
                        ProviderDetailTab.CONFIG -> {
                            SettingProviderConfigPage(
                                provider = provider,
                                draft = configDraft,
                                onDraftChange = { configDraft = it },
                                onEdit = {
                                    onEdit(it)
                                    configDraft = null
                                    toaster.show(
                                        saveSuccessText,
                                        type = ToastType.Success,
                                    )
                                },
                                onDelete = {
                                    onDelete()
                                },
                            )
                        }

                    ProviderDetailTab.MODELS -> {
                        SettingProviderModelPage(
                            provider = provider,
                            onEdit = onEdit,
                            onEditTransform = onEditTransform,
                            selectionMode = selectionMode,
                            selectedIds = selectedIds,
                            onSelectionModeChange = { selectionMode = it },
                            onSelectedIdsChange = { selectedIds = it },
                            iconOverride = settings.providerIconOverrides[provider.name],
                        )
                    }

                    ProviderDetailTab.ADVANCED -> {
                        SettingProviderAdvancedPage(
                            provider = provider,
                            onEdit = onEdit,
                        )
                    }
                }
            }
            }
        }
    }

    // 批量删除二次确认：之前一点就把选中的模型全删了，无确认、无撤销。
    RikkaDeleteConfirmDialog(
        show = showDeleteSelectedDialog,
        title = stringResource(R.string.confirm_delete),
        message = stringResource(R.string.setting_provider_delete_selected_message, selectedIds.size),
        onConfirm = {
            showDeleteSelectedDialog = false
            val toDelete = provider.models.filter { it.id in selectedIds }
            var updated = provider
            toDelete.forEach { updated = updated.delModel(it) }
            onEdit(updated)
            selectedIds = emptySet()
            selectionMode = false
        },
        onDismiss = { showDeleteSelectedDialog = false },
    )

    if (showIconPicker) {
        ProviderIconPickerDialog(
            currentOverride = settings.providerIconOverrides[provider.name],
            icons = bundledIconNames,
            onPick = { picked ->
                showIconPicker = false
                iconScope.launch {
                    settingsStore.update { current ->
                        val next = if (picked == null) {
                            current.providerIconOverrides - provider.name
                        } else {
                            current.providerIconOverrides +
                                (provider.name to ProviderIconOverrides.encodeAsset(picked))
                        }
                        current.copy(providerIconOverrides = next)
                    }
                }
            },
            onDismiss = { showIconPicker = false },
        )
    }
}

@Composable
private fun SettingProviderConfigPage(
    provider: ProviderSetting,
    draft: ProviderSetting?,
    onDraftChange: (ProviderSetting?) -> Unit,
    onEdit: (ProviderSetting) -> Unit,
    onDelete: () -> Unit,
    isCreate: Boolean = false,
) {
    if (provider is ProviderSetting.Codex) {
        CodexProviderConfigure(
            provider = provider,
            onEdit = onEdit,
        )
        return
    }
    if (provider is ProviderSetting.ChatGPT) {
        ChatGPTProviderConfigure(
            provider = provider,
            onEdit = onEdit,
        )
        return
    }
    if (provider is ProviderSetting.Grok) {
        GrokProviderConfigure(
            provider = provider,
            onEdit = onEdit,
        )
        return
    }
    if (!isCreate && provider is ProviderSetting.Backend) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            BackendProviderConfigure(
                provider = provider,
                onEdit = onEdit,
            )
        }
        return
    }
    // 草稿由父级持有（切页不丢）；同 id 的草稿优先于已保存的配置展示。
    val internalProvider = draft?.takeIf { it.id == provider.id } ?: provider
    // API Key / Base URL 等字段失焦才提交：保存前先 clearFocus() 让它们同步提交，
    // 提交经 updateDraft 写进 latestProvider；onClick 闭包里的 internalProvider 是组合期快照，
    // 要等重组才会更新，所以保存时读 latestProvider 而不是它。
    val focusManager = LocalFocusManager.current
    val latestProvider = remember { LatestProviderRef(internalProvider) }
    latestProvider.value = internalProvider
    val updateDraft: (ProviderSetting) -> Unit = {
        latestProvider.value = it
        onDraftChange(it)
    }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showTestDialog by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(true) }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .imePadding(),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .floatingToolbarVerticalNestedScroll(
                        expanded = expanded,
                        onExpand = { expanded = true },
                        onCollapse = { expanded = false },
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 128.dp),
            verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
        ) {
            ProviderConfigure(
                provider = internalProvider,
                onEdit = {
                    updateDraft(it)
                },
            )

            if (internalProvider is ProviderSetting.OpenAI) {
                SettingProviderBalanceOption(
                    provider = internalProvider,
                    balanceOption = internalProvider.balanceOption,
                    onEdit = { updateDraft(internalProvider.copyProvider(balanceOption = it)) },
                )
                ProviderBalanceText(providerSetting = provider, style = MaterialTheme.typography.labelSmall)
            }

            if (provider is ProviderSetting.OpenAI && provider.baseUrl.contains("siliconflow.cn")) {
                SiliconFlowPowerByIcon(
                    modifier =
                        Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(vertical = 16.dp),
                )
            }
        }

        // 底部操作栏常驻：之前随键盘隐藏，键盘一弹起保存/测试/删除全消失，必须先收键盘
        // 才能保存；Box 带 imePadding，键盘弹起时工具栏顶在键盘上方，仍可见可点。
        HorizontalFloatingToolbar(
            expanded = expanded,
            colors = CustomColors.floatingToolbarColors,
            modifier =
                Modifier
                    .align(Alignment.BottomCenter)
                    .offset(y = -ScreenOffset),
            leadingContent = {
                    IconButton(
                        onClick = { showTestDialog = true },
                    ) {
                        Icon(HugeIcons.Connect, null)
                    }

                    if (!isCreate && !internalProvider.builtIn) {
                        IconButton(
                            onClick = {
                                showDeleteDialog = true
                            },
                        ) {
                            Icon(HugeIcons.Delete01, stringResource(R.string.delete))
                        }
                    }

                    if (!internalProvider.isUsingDefaultBaseUrl()) {
                        IconButton(
                            onClick = {
                                updateDraft(internalProvider.resetBaseUrlToDefault())
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Refresh03,
                                contentDescription = stringResource(R.string.setting_model_page_reset_to_default),
                            )
                        }
                    }
                },
            ) {
                Button(
                    onClick = {
                        focusManager.clearFocus()
                        val providerToSave: ProviderSetting = latestProvider.value
                        // 模型列表与自定义请求头以已保存的为准（模型页/高级页直接写库），
                        // 避免保存草稿时把刚加的模型或请求头覆盖掉。
                        onEdit(
                            providerToSave.copyProvider(
                                name = providerToSave.name.trim(),
                                models = provider.models,
                                customHeaders = provider.customHeaders,
                            ),
                        )
                    },
                ) {
                    Row(
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            HugeIcons.FloppyDisk,
                            contentDescription = stringResource(R.string.setting_provider_page_save),
                        )
                        AnimatedVisibility(expanded) {
                            Row {
                                Spacer(modifier = Modifier.size(8.dp))
                                Text(stringResource(R.string.setting_provider_page_save))
                            }
                        }
                    }
                }
        }
    }

    if (showTestDialog) {
        ProviderConnectionTestDialog(
            internalProvider = internalProvider,
            onDismissRequest = { showTestDialog = false },
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = {
                Text(stringResource(R.string.confirm_delete))
            },
            text = {
                Text(stringResource(R.string.setting_provider_page_delete_dialog_text))
            },
            dismissButton = {
                TextButton(onClick = { showDeleteDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteDialog = false
                        onDelete()
                    },
                ) {
                    Text(stringResource(R.string.delete))
                }
            },
        )
    }
}

@Composable
private fun SettingProviderModelPage(
    provider: ProviderSetting,
    onEdit: (ProviderSetting) -> Unit,
    onEditTransform: ((ProviderSetting) -> ProviderSetting) -> Unit,
    selectionMode: Boolean,
    selectedIds: Set<Uuid>,
    onSelectionModeChange: (Boolean) -> Unit,
    onSelectedIdsChange: (Set<Uuid>) -> Unit,
    iconOverride: String? = null,
) {
    ModelList(
        providerSetting = provider,
        onUpdateProvider = onEdit,
        onUpdateProviderTransform = onEditTransform,
        selectionMode = selectionMode,
        selectedIds = selectedIds,
        onSelectionModeChange = onSelectionModeChange,
        onSelectedIdsChange = onSelectedIdsChange,
        iconOverride = iconOverride,
    )
}

@Composable
private fun SettingProviderAdvancedPage(
    provider: ProviderSetting,
    onEdit: (ProviderSetting) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
    ) {
        CustomHeaders(
            headers = provider.customHeaders,
            onUpdate = { headers ->
                onEdit(provider.copyProvider(customHeaders = headers))
            },
        )
    }
}

@Composable
internal fun BuiltInToolsSettings(
    tools: Set<BuiltInTools>,
    onUpdateTools: (Set<BuiltInTools>) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(UiSpacing.section),
    ) {
        Text(
            text = stringResource(R.string.setting_page_built_in_tools_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        val availableTools =
            listOf(
                BuiltInTools.Search to
                    Pair(
                        stringResource(R.string.setting_page_built_in_tools_search),
                        stringResource(R.string.setting_page_built_in_tools_search_desc),
                    ),
                BuiltInTools.UrlContext to
                    Pair(
                        stringResource(R.string.setting_page_built_in_tools_url_context),
                        stringResource(R.string.setting_page_built_in_tools_url_context_desc),
                    ),
                BuiltInTools.ImageGeneration to
                    Pair(
                        stringResource(R.string.setting_page_built_in_tools_image_generation),
                        stringResource(R.string.setting_page_built_in_tools_image_generation_desc),
                    ),
            )

        CardGroup {
            availableTools.forEach { (tool, info) ->
                val (title, description) = info
                switchItem(
                    checked = tool in tools,
                    onCheckedChange = { checked ->
                        if (checked) {
                            onUpdateTools(tools + tool)
                        } else {
                            onUpdateTools(tools - tool)
                        }
                    },
                    headlineContent = { Text(title) },
                    supportingContent = { Text(description) },
                )
            }
        }
    }
}

@Composable
internal fun ProviderOverrideSettings(
    providerOverride: ProviderSetting?,
    onUpdateProviderOverride: (ProviderSetting?) -> Unit,
    parentProvider: ProviderSetting?,
    // 模型级覆盖是父提供商的副本（名字不变），沿用父提供商的图标覆盖。
    iconOverride: String? = null,
) {
    var showProviderConfig by remember { mutableStateOf(false) }
    var editingProvider by remember { mutableStateOf<ProviderSetting?>(null) }
    var showRemoveOverrideDialog by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
    ) {
        CardGroup(title = { Text(stringResource(R.string.setting_provider_page_provider_override)) }) {
            if (providerOverride != null) {
                item(
                    leadingContent = {
                        AutoAIIcon(
                            providerOverride.name,
                            modifier = Modifier.size(24.dp),
                            baseUrl = providerOverride.baseUrlOrNull(),
                            iconOverride = iconOverride,
                        )
                    },
                    headlineContent = {
                        Text(stringResource(R.string.provider_override_label, providerOverride.name))
                    },
                    supportingContent = {
                        Text(stringResource(R.string.setting_provider_page_provider_override_desc))
                    },
                    trailingContent = {
                        Row {
                            IconButton(
                                onClick = {
                                    editingProvider = providerOverride
                                    showProviderConfig = true
                                },
                            ) {
                                Icon(HugeIcons.Tools, contentDescription = stringResource(R.string.provider_action_edit_override))
                            }
                            IconButton(
                                onClick = {
                                    showRemoveOverrideDialog = true
                                },
                            ) {
                                Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.provider_action_remove_override))
                            }
                        }
                    },
                )
            } else {
                item(
                    onClick = {
                        editingProvider =
                            parentProvider?.copyProvider(
                                id = Uuid.random(),
                                builtIn = false,
                                models = emptyList(),
                            )
                        showProviderConfig = true
                    },
                    leadingContent = { Icon(HugeIcons.Add01, contentDescription = null) },
                    headlineContent = { Text(stringResource(R.string.setting_provider_page_add_provider_override)) },
                    supportingContent = {
                        Text(stringResource(R.string.setting_provider_page_provider_override_desc))
                    },
                )
            }
        }

        if (showProviderConfig && editingProvider != null) {
            ModalBottomSheet(
                onDismissRequest = {
                    showProviderConfig = false
                    editingProvider = null
                },
                sheetState =
                    rememberBottomSheetState(
                        initialValue = SheetValue.Hidden,
                        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                    ),
            ) {
                var internalProvider by remember(editingProvider) { mutableStateOf(editingProvider!!) }
                val focusManager = LocalFocusManager.current

                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.75f)
                            .padding(16.dp)
                            .imePadding(),
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_configure_provider_override),
                        style = MaterialTheme.typography.titleLarge,
                    )

                    Column(
                        modifier =
                            Modifier
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
                    ) {
                        ProviderConfigure(
                            provider = internalProvider,
                            onEdit = { internalProvider = it },
                        )
                        Spacer(Modifier.height(8.dp))
                    }

                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(
                            onClick = {
                                showProviderConfig = false
                                editingProvider = null
                            },
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                        TextButton(
                            onClick = {
                                // 先清焦点让失焦才提交的字段同步写回 internalProvider（state 委托，读的是最新值）
                                focusManager.clearFocus()
                                onUpdateProviderOverride(internalProvider.copyProvider(name = internalProvider.name.trim()))
                                showProviderConfig = false
                                editingProvider = null
                            },
                        ) {
                            Text(stringResource(R.string.setting_provider_page_save))
                        }
                    }
                }
            }
        }
    }

    // 移除覆盖二次确认：之前一点就把模型级的供应商覆盖删了，无确认、无撤销。
    RikkaDeleteConfirmDialog(
        show = showRemoveOverrideDialog,
        title = stringResource(R.string.confirm_delete),
        message = stringResource(R.string.setting_provider_remove_override_message),
        onConfirm = {
            showRemoveOverrideDialog = false
            onUpdateProviderOverride(null)
        },
        onDismiss = { showRemoveOverrideDialog = false },
    )
}

/** 保存按钮读最新草稿用的持有者：普通字段，不触发重组。 */
private class LatestProviderRef(var value: ProviderSetting)
