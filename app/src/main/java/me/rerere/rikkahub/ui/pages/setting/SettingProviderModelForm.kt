package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.ai.registry.ModelRegistry
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.Grid
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.components.ai.ModelAbilityTag
import me.rerere.rikkahub.ui.components.ai.ModelKind
import me.rerere.rikkahub.ui.components.ai.ModelKindTag
import me.rerere.rikkahub.ui.components.ai.ModelModalityTag
import me.rerere.rikkahub.ui.components.ai.kindIcon
import me.rerere.rikkahub.ui.components.ai.kindLabel
import me.rerere.rikkahub.ui.components.ai.modelKind
import me.rerere.rikkahub.ui.components.ai.shouldShowModelKindFilter
import me.rerere.rikkahub.ui.components.ui.AutoModelIcon
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceButtons
import me.rerere.rikkahub.ui.components.ui.ConnectedChoiceLabel
import me.rerere.rikkahub.ui.components.ui.ConnectedMultiChoiceButtons
import me.rerere.rikkahub.ui.components.ui.PagerTab
import me.rerere.rikkahub.ui.components.ui.PagerTabs
import me.rerere.rikkahub.ui.components.ui.cardGroupItemShape
import me.rerere.rikkahub.ui.components.setting.SettingTextField
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.ui.pages.assistant.detail.CustomBodies
import me.rerere.rikkahub.ui.pages.assistant.detail.CustomHeaders
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.produceState
import me.rerere.rikkahub.utils.baseUrlOrNull
import me.rerere.rikkahub.ui.theme.UiSpacing

private enum class ModelFormTab(
    override val icon: ImageVector,
    @param:StringRes private val labelRes: Int,
) : PagerTab {
    BASIC(HugeIcons.Package01, R.string.setting_provider_page_basic_settings),
    ADVANCED(HugeIcons.Settings03, R.string.setting_provider_page_advanced_settings),
    BUILT_IN_TOOLS(HugeIcons.Tools, R.string.setting_page_built_in_tools);

    override val label: String
        @Composable get() = stringResource(labelRes)
}

@Composable
internal fun ModelSettingsForm(
    model: Model,
    onModelChange: (Model) -> Unit,
    isEdit: Boolean,
    parentProvider: ProviderSetting? = null,
    // 点过提交才亮字段错误：刚打开表单必填项就是空的，没点确认就标红太吵。
    showErrors: Boolean = false,
    iconOverride: String? = null,
) {
    val pagerState = rememberPagerState { ModelFormTab.entries.size }

    fun setModelId(id: String) {
        onModelChange(model.withModelId(id))
    }

    Column {
        PagerTabs(
            pagerState = pagerState,
            tabs = ModelFormTab.entries,
        )

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth(),
        ) { page ->
            when (ModelFormTab.entries[page]) {
                ModelFormTab.BASIC -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .padding(vertical = 16.dp)
                                .verticalScroll(rememberScrollState()),
                    ) {
                        SettingTextField(
                            value = model.modelId,
                            onValueChange = {
                                if (!isEdit) {
                                    setModelId(it.trim())
                                }
                            },
                            label = { Text(stringResource(R.string.setting_provider_page_model_id)) },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                if (!isEdit) {
                                    Text(stringResource(R.string.setting_provider_page_model_id_placeholder))
                                }
                            },
                            enabled = !isEdit,
                            isError = showErrors && model.modelId.isBlank(),
                            supportingText = {
                                if (showErrors && model.modelId.isBlank()) {
                                    Text(stringResource(R.string.setting_provider_model_form_model_id_required), color = MaterialTheme.colorScheme.error)
                                }
                            },
                        )

                        SettingTextField(
                            value = model.displayName,
                            onValueChange = {
                                onModelChange(model.copy(displayName = it))
                            },
                            label = {
                                Text(
                                    stringResource(
                                        if (isEdit) R.string.setting_provider_page_model_name else R.string.setting_provider_page_model_display_name,
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = {
                                if (!isEdit) {
                                    Text(stringResource(R.string.setting_provider_page_model_display_name_placeholder))
                                }
                            },
                            isError = showErrors && model.displayName.isBlank(),
                            supportingText = {
                                if (showErrors && model.displayName.isBlank()) {
                                    Text(stringResource(R.string.setting_provider_model_form_name_required), color = MaterialTheme.colorScheme.error)
                                }
                            },
                        )

                        ModelTypeSelector(
                            selectedType = model.type,
                            onTypeSelected = {
                                onModelChange(model.copy(type = it))
                            },
                        )

                        ModelModalitySelector(
                            model = model,
                            inputModalities = model.inputModalities,
                            onUpdateInputModalities = {
                                onModelChange(model.copy(inputModalities = it))
                            },
                            outputModalities = model.outputModalities,
                            onUpdateOutputModalities = {
                                onModelChange(model.copy(outputModalities = it))
                            },
                        )

                        if (model.type == ModelType.CHAT) {
                            ModalAbilitySelector(
                                abilities = model.abilities,
                                onUpdateAbilities = {
                                    onModelChange(model.copy(abilities = it))
                                },
                            )
                            ModelContextWindowEditor(
                                contextLength = model.contextLength,
                                onChange = { onModelChange(model.copy(contextLength = it)) },
                            )
                        }
                    }
                }

                ModelFormTab.ADVANCED -> {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
                    ) {
                        ProviderOverrideSettings(
                            providerOverride = model.providerOverwrite,
                            onUpdateProviderOverride = { providerOverride ->
                                onModelChange(model.copy(providerOverwrite = providerOverride))
                            },
                            parentProvider = parentProvider,
                            iconOverride = iconOverride,
                        )

                        CustomHeaders(
                            headers = model.customHeaders,
                            onUpdate = { headers ->
                                onModelChange(model.copy(customHeaders = headers))
                            },
                        )

                        CustomBodies(
                            customBodies = model.customBodies,
                            onUpdate = { bodies ->
                                onModelChange(model.copy(customBodies = bodies))
                            },
                        )
                    }
                }

                ModelFormTab.BUILT_IN_TOOLS -> {
                    BuiltInToolsSettings(
                        tools = model.tools,
                        onUpdateTools = { tools ->
                            onModelChange(model.copy(tools = tools))
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun AddModelButton(
    models: List<Model>,
    loading: Boolean = false,
    error: String? = null,
    onRefresh: () -> Unit = {},
    selectedModels: List<Model>,
    expanded: Boolean,
    onAddModel: (Model) -> Unit,
    onRemoveModel: (Model) -> Unit,
    parentProvider: ProviderSetting,
    onUpdateProvider: (ProviderSetting) -> Unit,
    onUpdateProviderTransform: (((ProviderSetting) -> ProviderSetting) -> Unit)? = null,
    iconOverride: String? = null,
) {
    val dialogState = useEditState<Model> {
        onAddModel(it.copy(displayName = it.displayName.trim()))
    }
    val scope = rememberCoroutineScope()

    Row(
        horizontalArrangement = Arrangement.spacedBy(UiSpacing.section),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModelPicker(
            models = models,
            loading = loading,
            error = error,
            onRefresh = onRefresh,
            selectedModels = selectedModels,
            providerName = parentProvider.name,
            baseUrl = parentProvider.baseUrlOrNull(),
            iconOverride = iconOverride,
            onModelSelected = { model ->
                AppLog.i("ProviderModel", "add: provider=${parentProvider.id} name=${parentProvider.name} model=${model.modelId}")
                onAddModel(model.enrichCapabilities())
            },
            onModelDeselected = { model ->
                AppLog.i("ProviderModel", "remove: provider=${parentProvider.id} model=${model.modelId}")
                onRemoveModel(model)
            },
            onAllModelSelected = { batch ->
                AppLog.i("ProviderModel", "addAll: provider=${parentProvider.id} count=${batch.size}")
                val applyAll: (ProviderSetting) -> ProviderSetting = { current ->
                    val existingIds = current.models.mapTo(HashSet()) { it.modelId }
                    current.copyProvider(
                        models = current.models + batch.filter { it.modelId !in existingIds }.map { it.enrichCapabilities() },
                    )
                }
                if (onUpdateProviderTransform != null) {
                    onUpdateProviderTransform(applyAll)
                } else {
                    onUpdateProvider(applyAll(parentProvider))
                }
            },
            onAllModelDeselected = { filteredModels ->
                AppLog.i("ProviderModel", "removeAll: provider=${parentProvider.id} count=${filteredModels.size}")
                val applyClear: (ProviderSetting) -> ProviderSetting = { current ->
                    val removeIds = filteredModels.mapTo(HashSet()) { it.modelId }
                    current.copyProvider(
                        models = current.models.filterNot { it.modelId in removeIds },
                    )
                }
                if (onUpdateProviderTransform != null) {
                    onUpdateProviderTransform(applyClear)
                } else {
                    onUpdateProvider(applyClear(parentProvider))
                }
            },
        )

        Button(
            onClick = {
                dialogState.open(Model())
            },
        ) {
            Row(
                modifier = Modifier,
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    HugeIcons.Add01,
                    contentDescription = stringResource(R.string.setting_provider_page_add_model),
                )
                AnimatedVisibility(expanded) {
                    Row {
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(stringResource(R.string.setting_provider_page_add_new_model))
                    }
                }
            }
        }
    }

    if (dialogState.isEditing) {
        dialogState.currentState?.let { modelState ->
            val sheetState =
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                )
            // 提交尝试过才显示字段错误：刚打开弹层两个必填项都是空的，没点确认就标红太吵；
            // 点确认时校验不通过就亮出错误，告诉用户缺什么。
            var submitAttempted by remember { mutableStateOf(false) }
            ModalBottomSheet(
                onDismissRequest = {
                    dialogState.dismiss()
                },
                sheetState = sheetState,
                sheetGesturesEnabled = false,
                dragHandle = {
                    IconButton(
                        onClick = {
                            scope.launch {
                                sheetState.hide()
                                dialogState.dismiss()
                            }
                        },
                    ) {
                        Icon(HugeIcons.ArrowDown01, null)
                    }
                },
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .fillMaxHeight(0.78f)
                            .padding(16.dp)
                            .imePadding(),
                    verticalArrangement = Arrangement.spacedBy(UiSpacing.group),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_add_model),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(UiSpacing.field),
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                    ) {
                        ModelSettingsForm(
                            model = modelState,
                            onModelChange = { dialogState.currentState = it },
                            isEdit = false,
                            parentProvider = parentProvider,
                            showErrors = submitAttempted,
                            iconOverride = iconOverride,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        TextButton(
                            onClick = {
                                dialogState.dismiss()
                            },
                        ) {
                            Text(stringResource(R.string.cancel))
                        }
                        Button(
                            onClick = {
                                if (modelState.modelId.isNotBlank() && modelState.displayName.isNotBlank()) {
                                    dialogState.confirm()
                                } else {
                                    // 校验失败不再静默：亮出字段错误，用户知道缺什么。
                                    submitAttempted = true
                                }
                            },
                        ) {
                            Text(stringResource(R.string.setting_provider_page_add))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModelPicker(
    models: List<Model>,
    loading: Boolean = false,
    error: String? = null,
    onRefresh: () -> Unit = {},
    selectedModels: List<Model>,
    providerName: String? = null,
    baseUrl: String? = null,
    iconOverride: String? = null,
    onModelSelected: (Model) -> Unit,
    onModelDeselected: (Model) -> Unit,
    onAllModelSelected: (List<Model>) -> Unit,
    onAllModelDeselected: (List<Model>) -> Unit,
) {
    var showModal by remember { mutableStateOf(false) }
    if (showModal) {
        ModalBottomSheet(
            onDismissRequest = { showModal = false },
            sheetState =
                rememberBottomSheetState(
                    initialValue = SheetValue.Hidden,
                    enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
                ),
        ) {
            var filterText by remember { mutableStateOf("") }
            // 按种类筛选：null = 全部。种类判定与行内徽标同一份（ModelKind）。
            var kindFilter by remember { mutableStateOf<ModelKind?>(null) }
            val selectedIdSet = remember(selectedModels) { selectedModels.mapTo(HashSet()) { it.modelId } }
            val optimisticOverrides = remember { mutableStateMapOf<String, Boolean>() }
            LaunchedEffect(selectedIdSet) {
                optimisticOverrides.entries.removeAll { (id, targetState) -> (id in selectedIdSet) == targetState }
            }
            val enrichedMap by produceState(initialValue = emptyMap<String, Model>(), models) {
                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    models.associate { m -> m.modelId to m.enrichCapabilities() }
                }
            }
            // 种类计数只列实际出现的种类，芯片上带数量，长列表先看分布再筛。
            val kindCounts = remember(models, enrichedMap) {
                models.groupingBy { (enrichedMap[it.modelId] ?: it).modelKind() }.eachCount()
            }
            val filteredModels = remember(models, filterText, kindFilter, enrichedMap) {
                models.filterByKeywords(filterText).filter { model ->
                    kindFilter == null || (enrichedMap[model.modelId] ?: model).modelKind() == kindFilter
                }
            }
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight(0.75f)
                        .padding(8.dp)
                        .imePadding(),
                verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
            ) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_avaliable_models),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )

                    IconButton(
                        onClick = onRefresh,
                        enabled = !loading,
                    ) {
                        Icon(HugeIcons.Refresh01, contentDescription = stringResource(R.string.setting_provider_model_list_refresh))
                    }

                    val unselectedCount by remember(filteredModels, selectedIdSet) {
                        derivedStateOf {
                            filteredModels.count { model ->
                                val isAdded = optimisticOverrides[model.modelId] ?: (model.modelId in selectedIdSet)
                                !isAdded
                            }
                        }
                    }

                    TextButton(
                        onClick = {
                            if (unselectedCount > 0) {
                                onAllModelSelected(filteredModels)
                            } else {
                                onAllModelDeselected(filteredModels)
                            }
                        },
                    ) {
                        Text(
                            if (unselectedCount > 0) {
                                stringResource(
                                    R.string.setting_provider_page_select_all,
                                    unselectedCount,
                                )
                            } else {
                                stringResource(R.string.setting_provider_page_deselect_models)
                            },
                        )
                    }
                }

                if (shouldShowModelKindFilter(kindCounts, kindFilter)) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        item {
                            FilterChip(
                                selected = kindFilter == null,
                                onClick = { kindFilter = null },
                                label = {
                                    Text(
                                        stringResource(R.string.setting_provider_page_model_kind_all) +
                                            " " + models.size,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = HugeIcons.Grid,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                            )
                        }
                        items(ModelKind.entries.filter { it in kindCounts }) { kind ->
                            FilterChip(
                                selected = kindFilter == kind,
                                onClick = { kindFilter = if (kindFilter == kind) null else kind },
                                label = { Text(kind.kindLabel() + " " + kindCounts.getValue(kind)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = kind.kindIcon(),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                },
                            )
                        }
                    }
                }

                if (loading && filteredModels.isNotEmpty()) {
                    // 已有列表时手动刷新：顶上只显示一条波浪进度线，列表保留可见；
                    // 首次拉取（列表为空）时仍走下面的全区转圈。
                    LinearWavyProgressIndicator(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                    )
                }

                error?.let { message ->
                    // 拉取失败时保留上次拿到的列表，只在顶上显示原因；重试用标题栏的刷新按钮。
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                    ) {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }

                if (loading && filteredModels.isEmpty()) {
                    // 远程模型列表还在拉取：先转圈，别先给一个空列表；
                    // 拉完确实为空时再显示空态。
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (filteredModels.isEmpty()) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.setting_provider_page_no_models),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                        contentPadding = PaddingValues(8.dp),
                    ) {
                    itemsIndexed(filteredModels, key = { _, item -> item.id }) { index, it ->
                        Surface(
                            shape = cardGroupItemShape(index, filteredModels.size),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(UiSpacing.field),
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
                            ) {
                                AutoModelIcon(
                                    modelId = it.modelId,
                                    modifier = Modifier.size(30.dp),
                                    providerName = providerName,
                                    iconOverride = iconOverride,
                                    baseUrl = baseUrl,
                                )
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(UiSpacing.titleGap),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = it.modelId,
                                        style = MaterialTheme.typography.titleSmall,
                                    )

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                                        verticalArrangement = Arrangement.spacedBy(UiSpacing.micro),
                                    ) {
                                        val modelMeta = enrichedMap[it.modelId] ?: it
                                        ModelKindTag(
                                            model = modelMeta,
                                        )
                                        ModelModalityTag(
                                            model = modelMeta,
                                        )
                                        ModelAbilityTag(
                                            model = modelMeta,
                                        )
                                    }
                                }
                                val added = optimisticOverrides[it.modelId] ?: (it.modelId in selectedIdSet)
                                FilledTonalIconToggleButton(
                                    checked = added,
                                    onCheckedChange = { checked ->
                                        optimisticOverrides[it.modelId] = checked
                                        if (checked) {
                                            onModelSelected(enrichedMap[it.modelId] ?: it)
                                        } else {
                                            onModelDeselected(it)
                                        }
                                    },
                                ) {
                                    Icon(if (added) HugeIcons.Tick01 else HugeIcons.Add01, null)
                                }
                            }
                        }
                    }
                    }
                }
                SettingTextField(
                    value = filterText,
                    onValueChange = {
                        filterText = it
                    },
                    label = { Text(stringResource(R.string.setting_provider_page_filter_placeholder)) },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(stringResource(R.string.setting_provider_page_filter_example))
                    },
                    singleLine = true,
                )
            }
        }
    }
    BadgedBox(
        badge = {
            if (models.isNotEmpty()) {
                Badge {
                    Text(models.size.toString())
                }
            }
        },
    ) {
        IconButton(
            onClick = {
                showModal = true
            },
        ) {
            Icon(HugeIcons.Package01, null)
        }
    }
}

@Composable
private fun ModelTypeSelector(
    selectedType: ModelType,
    onTypeSelected: (ModelType) -> Unit,
) {
    Text(
        stringResource(R.string.setting_provider_page_model_type),
        style = MaterialTheme.typography.titleSmall,
    )
    ConnectedChoiceButtons(
        options = ModelType.entries,
        selected = selectedType,
        onSelect = onTypeSelected,
    ) { type, selected ->
        ConnectedChoiceLabel(
            text =
                stringResource(
                    when (type) {
                        ModelType.CHAT -> R.string.setting_provider_page_chat_model
                        ModelType.EMBEDDING -> R.string.setting_provider_page_embedding_model
                        ModelType.IMAGE -> R.string.setting_provider_page_image_model
                        ModelType.VIDEO -> R.string.setting_provider_page_video_model
                    },
                ),
            selected = selected,
        )
    }
}

@Composable
private fun ModelModalitySelector(
    model: Model,
    inputModalities: List<Modality>,
    onUpdateInputModalities: (List<Modality>) -> Unit,
    outputModalities: List<Modality>,
    onUpdateOutputModalities: (List<Modality>) -> Unit,
) {
    if (model.type == ModelType.CHAT) {
        Text(
            stringResource(R.string.setting_provider_page_input_modality),
            style = MaterialTheme.typography.titleSmall,
        )
        ConnectedMultiChoiceButtons(
            options = Modality.entries,
            selected = inputModalities,
            onToggle = { modality, checked ->
                onUpdateInputModalities(if (checked) inputModalities + modality else inputModalities - modality)
            },
        ) { modality, selected ->
            ConnectedChoiceLabel(
                text =
                    stringResource(
                        when (modality) {
                            Modality.TEXT -> R.string.setting_provider_page_text
                            Modality.IMAGE -> R.string.setting_provider_page_image
                            Modality.VIDEO -> R.string.video
                        },
                    ),
                selected = selected,
                icon = HugeIcons.Tick01,
            )
        }

        Text(
            stringResource(R.string.setting_provider_page_output_modality),
            style = MaterialTheme.typography.titleSmall,
        )
        ConnectedMultiChoiceButtons(
            options = Modality.entries,
            selected = outputModalities,
            onToggle = { modality, checked ->
                onUpdateOutputModalities(if (checked) outputModalities + modality else outputModalities - modality)
            },
        ) { modality, selected ->
            ConnectedChoiceLabel(
                text =
                    stringResource(
                        when (modality) {
                            Modality.TEXT -> R.string.setting_provider_page_text
                            Modality.IMAGE -> R.string.setting_provider_page_image
                            Modality.VIDEO -> R.string.video
                        },
                    ),
                selected = selected,
                icon = HugeIcons.Tick01,
            )
        }
    }
}

@Composable
private fun ModelContextWindowEditor(
    contextLength: Int?,
    onChange: (Int?) -> Unit,
) {
    var customValue by remember(contextLength) { mutableStateOf(contextLength?.toString().orEmpty()) }
    Text(
        stringResource(R.string.setting_provider_page_context_window_title),
        style = MaterialTheme.typography.titleSmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(UiSpacing.tight)) {
        listOf(128_000, 200_000, 1_000_000).forEach { preset ->
            TextButton(onClick = { customValue = preset.toString(); onChange(preset) }) { Text(preset.toString()) }
        }
        TextButton(onClick = { customValue = ""; onChange(null) }) {
            Text(stringResource(R.string.setting_provider_page_context_window_unknown))
        }
    }
    SettingTextField(
        value = customValue,
        onValueChange = { raw ->
            customValue = raw.filter(Char::isDigit)
            onChange(customValue.toIntOrNull()?.takeIf { it > 0 })
        },
        label = { Text(stringResource(R.string.setting_provider_page_context_window_custom)) },
        singleLine = true,
    )
}

@Composable
fun ModalAbilitySelector(
    abilities: List<ModelAbility>,
    onUpdateAbilities: (List<ModelAbility>) -> Unit,
) {
    Text(
        stringResource(R.string.setting_provider_page_abilities),
        style = MaterialTheme.typography.titleSmall,
    )
    ConnectedMultiChoiceButtons(
        options = ModelAbility.entries,
        selected = abilities,
        onToggle = { ability, checked ->
            onUpdateAbilities(if (checked) abilities + ability else abilities - ability)
        },
    ) { ability, selected ->
        ConnectedChoiceLabel(
            text =
                stringResource(
                    when (ability) {
                        ModelAbility.TOOL -> R.string.setting_provider_page_tool
                        ModelAbility.REASONING -> R.string.setting_provider_page_reasoning
                    },
                ),
            selected = selected,
            icon = HugeIcons.Tick01,
        )
    }
}

/**
 * 没有端点元数据时用注册表（名字匹配）补能力。名字匹配认不出小厂模型时，文本模型默认勾上
 * 工具与推理：厂商侧能力通常已开，只是名字对不上登记表；用户在表单里确认或取消即可。
 * 只影响新添加的模型（添加流程与选择器标签展示调用这里），已存模型编辑时不走这里。
 */
private val NON_CHAT_MODEL_PATTERN = Regex(
    "(?:^|[/\\-_.:])(flux|bge|embed|embedding|rerank|reranker|tts|aura|whisper|speech|cosyvoice|sensevoice|asr|dall-?e|imagen|midjourney|stable-diffusion|sdxl|sd3|kling|wan|jimeng|kolors|z-image|moss-image|image-edit|sora|veo|cogview|cogvideo|seedance|vidu|hailuo|ocr)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)

private val EMBEDDING_MODEL_PATTERN = Regex(
    "(?:^|[/\\-_.:])(bge|embed|embedding|rerank|reranker)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)

private val IMAGE_GEN_MODEL_PATTERN = Regex(
    "(?:^|[/\\-_.:])(flux|dall-?e|imagen|midjourney|stable-diffusion|sdxl|sd3|cogview|jimeng|kolors|z-image|moss-image|image-edit|wan[0-9.]*-image)(?:$|[/\\-_.:0-9])",
    RegexOption.IGNORE_CASE,
)

/**
 * 手动输入模型 ID 时的能力补全：与选择器添加走同一套补全（[Model.enrichCapabilities]）——
 * 注册表查不到的文本模型默认勾上工具与推理，而不是静默失去能力；非对话/媒体类模型不补能力。
 */
internal fun Model.withModelId(id: String): Model =
    copy(modelId = id, displayName = id).enrichCapabilities()

private fun Model.enrichCapabilities(): Model =
    if (supportedParameters.isNotEmpty()) {
        this
    } else {
        val inputs = ModelRegistry.MODEL_INPUT_MODALITIES.getData(modelId)
        val outputs = ModelRegistry.MODEL_OUTPUT_MODALITIES.getData(modelId)
        val abilities = ModelRegistry.MODEL_ABILITIES.getData(modelId)
        val isNonChatOrMedia =
            NON_CHAT_MODEL_PATTERN.containsMatchIn(modelId) ||
                (Modality.IMAGE in outputs && abilities.isEmpty()) ||
                Modality.VIDEO in outputs
        val inferredType =
            when {
                type != ModelType.CHAT -> type
                EMBEDDING_MODEL_PATTERN.containsMatchIn(modelId) -> ModelType.EMBEDDING
                Modality.VIDEO in outputs -> ModelType.VIDEO
                IMAGE_GEN_MODEL_PATTERN.containsMatchIn(modelId) -> ModelType.IMAGE
                else -> type
            }
        copy(
            type = inferredType,
            inputModalities = inputs,
            outputModalities = outputs,
            abilities =
                if (isNonChatOrMedia || inferredType != ModelType.CHAT) {
                    emptyList()
                } else if (abilities.isEmpty()) {
                    listOf(ModelAbility.TOOL, ModelAbility.REASONING)
                } else {
                    abilities
                },
        )
    }
