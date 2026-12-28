package me.rerere.rikkahub.ui.components.ai

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Badge
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Codesandbox
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Package01
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.Voice
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findChatModelFor
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.ExtensionSelector
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.workspace.WorkspaceShellStatus
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

private enum class FilesPickerPage {
    MAIN,
    MCP,
    EXTENSIONS,
    SEARCH,
    SEARCH_PROVIDER,
}

private val FilesPickerPage.parent: FilesPickerPage
    get() =
        when (this) {
            FilesPickerPage.SEARCH_PROVIDER -> FilesPickerPage.SEARCH
            else -> FilesPickerPage.MAIN
        }

@Composable
internal fun FilesPicker(
    conversation: Conversation,
    assistant: Assistant,
    state: ChatInputState,
    mcpManager: McpManager,
    onCompressContext: (additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int) -> Unit,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    showInjectionSheet: Boolean,
    onShowInjectionSheetChange: (Boolean) -> Unit,
    showCompressDialog: Boolean,
    onShowCompressDialogChange: (Boolean) -> Unit,
    showAutoCompressDialog: Boolean,
    onShowAutoCompressDialogChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onTakePic: () -> Unit,
    onPickImage: () -> Unit,
    onPickVideo: () -> Unit,
    onPickAudio: () -> Unit,
    onPickFile: () -> Unit,
    onStartVoiceMode: (() -> Unit)? = null,
    executionBackend: String = "",
    onBackendChange: (String) -> Unit = {},
) {
    val settings = LocalSettings.current
    val settingsStore = koinInject<SettingsStore>()
    val scope = rememberCoroutineScope()
    val chatModel =
        remember(settings, conversation.chatModelId, assistant.id) {
            settings.findChatModelFor(conversation.chatModelId, assistant.id)
        }
    val provider = chatModel?.findProvider(providers = settings.providers)
    val navController = LocalNavController.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    val workspaces by workspaceRepository.listFlow().collectAsState(initial = emptyList())

    val boundWorkspace =
        remember(workspaces, assistant.workspaceId) {
            workspaces.find { it.id == assistant.workspaceId?.toString() }
        }
    val showCwd = boundWorkspace != null && boundWorkspace.shellStatus == WorkspaceShellStatus.READY.name
    var showCwdSheet by remember { mutableStateOf(false) }

    var page by remember { mutableStateOf(FilesPickerPage.MAIN) }
    BackHandler(enabled = page != FilesPickerPage.MAIN) {
        page = page.parent
    }

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            if (targetState > initialState) {
                slideInHorizontally { it } + fadeIn() togetherWith
                    slideOutHorizontally { -it } + fadeOut()
            } else {
                slideInHorizontally { -it } + fadeIn() togetherWith
                    slideOutHorizontally { it } + fadeOut()
            }
        },
    ) { currentPage ->
        when (currentPage) {
            FilesPickerPage.MCP -> McpPickerPage(
                assistant = assistant,
                servers = settings.mcpServers,
                mcpManager = mcpManager,
                onUpdateAssistant = onUpdateAssistant,
                onBack = { page = FilesPickerPage.MAIN },
            )

            FilesPickerPage.EXTENSIONS -> ExtensionPickerPage(
                conversation = conversation,
                assistant = assistant,
                settings = settings,
                onUpdateAssistant = onUpdateAssistant,
                onUpdateConversation = onUpdateConversation,
                onBack = { page = FilesPickerPage.MAIN },
                onDismissAll = onDismiss,
            )

            FilesPickerPage.SEARCH -> SearchPickerPage(
                enableSearch = assistant.enableWebSearch,
                settings = settings,
                model = chatModel,
                onUpdateSearchMode = { mode ->
                    applySearchModeChange(
                        mode = mode,
                        model = chatModel,
                        settingsStore = settingsStore,
                        scope = scope,
                        onToggleLocalSearch = { enabled ->
                            onUpdateAssistant(assistant.copy(enableWebSearch = enabled))
                        },
                    )
                },
                onSelectProvider = { page = FilesPickerPage.SEARCH_PROVIDER },
                onBack = { page = FilesPickerPage.MAIN },
                onDismissAll = onDismiss,
            )

            FilesPickerPage.SEARCH_PROVIDER -> SearchProviderPicker(
                settings = settings,
                onUpdateSearchService = { index ->
                    scope.launch {
                        settingsStore.update { current ->
                            current.copy(searchServiceSelected = index)
                        }
                    }
                    page = FilesPickerPage.SEARCH
                },
                onBack = { page = FilesPickerPage.SEARCH },
            )

            FilesPickerPage.MAIN -> Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                AttachmentGrid(
                    actions =
                        buildList {
                            add(AttachmentAction(HugeIcons.Camera01, R.string.take_picture, onTakePic))
                            add(AttachmentAction(HugeIcons.Image02, R.string.photo, onPickImage))
                            if (provider != null && provider is ProviderSetting.Google) {
                                add(AttachmentAction(HugeIcons.Video01, R.string.video, onPickVideo))
                                add(AttachmentAction(HugeIcons.MusicNote03, R.string.audio, onPickAudio))
                            }
                            add(AttachmentAction(HugeIcons.Files02, R.string.upload_file, onPickFile))
                            onStartVoiceMode?.let { start ->
                                add(AttachmentAction(HugeIcons.Voice, R.string.chat_page_voice_title, start))
                            }
                        },
                )

                val showWorkspace = workspaces.isNotEmpty()
                val showMcp = settings.mcpServers.isNotEmpty()
                val itemCount =
                    5 + listOf(showWorkspace, showWorkspace && showCwd, showMcp).count { it }
                var itemIndex = 0

                Column(
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                ) {
                    SearchPickerListItem(
                        enableSearch = assistant.enableWebSearch,
                        settings = settings,
                        model = chatModel,
                        shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                        onClick = { page = FilesPickerPage.SEARCH },
                    )

                    // 执行后端（AI 执行通道）：本机 / 后端服务
                    val backendMenuOpen = remember { mutableStateOf(false) }
                    Box {
                        SegmentedListItem(
                            onClick = { backendMenuOpen.value = true },
                            shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                            leadingContent = {
                                CardGroupIcon(
                                    icon = HugeIcons.ServerStack01,
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    containerSize = 32.dp,
                                    iconSize = 16.dp,
                                )
                            },
                            trailingContent = {
                                Icon(HugeIcons.ArrowDown01, contentDescription = null)
                            },
                        ) {
                            Text(
                                text =
                                    stringResource(
                                        R.string.chat_page_backend_label,
                                        if (executionBackend.isBlank() || executionBackend == "local") {
                                            stringResource(R.string.chat_page_backend_local)
                                        } else {
                                            settings.providers.firstOrNull { it.id.toString() == executionBackend }
                                                ?.name?.ifBlank { stringResource(R.string.backend_service) }
                                                ?: executionBackend
                                        },
                                    ),
                            )
                        }
                        DropdownMenu(
                            expanded = backendMenuOpen.value,
                            onDismissRequest = { backendMenuOpen.value = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_page_backend_local)) },
                                onClick = {
                                    onBackendChange("local")
                                    backendMenuOpen.value = false
                                },
                            )
                            settings.providers.filter { it is ProviderSetting.Backend }.forEach { p ->
                                DropdownMenuItem(
                                    text = { Text(p.name.ifBlank { stringResource(R.string.backend_service) }) },
                                    onClick = {
                                        onBackendChange(p.id.toString())
                                        backendMenuOpen.value = false
                                    },
                                )
                            }
                        }
                    }

                    if (showWorkspace) {
                        WorkspacePickerListItem(
                            assistant = assistant,
                            conversation = conversation,
                            workspaces = workspaces,
                            shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                            onUpdateAssistant = onUpdateAssistant,
                            onUpdateConversation = onUpdateConversation,
                            onNavigateToDetail = { id ->
                                onDismiss()
                                navController.navigate(Screen.WorkspaceDetail(id))
                            },
                            onNavigateToTerminal = { id ->
                                onDismiss()
                                navController.navigate(Screen.WorkspaceTerminal(id))
                            },
                            onNavigateToManage = {
                                onDismiss()
                                navController.navigate(Screen.Workspaces())
                            },
                            onNavigateToCreateWorkspace = {
                                onDismiss()
                                navController.navigate(Screen.Workspaces(openCreate = true))
                            },
                        )

                        if (showCwd) {
                            SegmentedListItem(
                                onClick = { showCwdSheet = true },
                                shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                                leadingContent = {
                                    CardGroupIcon(
                                        icon = HugeIcons.Folder01,
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        containerSize = 32.dp,
                                        iconSize = 16.dp,
                                    )
                                },
                                trailingContent = {
                                    Icon(HugeIcons.ArrowRight01, contentDescription = null)
                                },
                            ) {
                                Text(
                                    text = conversation.workspaceCwd ?: "/workspace",
                                    maxLines = 1,
                                    overflow = TextOverflow.StartEllipsis,
                                )
                            }
                        }
                    }

                    if (showMcp) {
                        McpPickerListItem(
                            assistant = assistant,
                            servers = settings.mcpServers,
                            mcpManager = mcpManager,
                            shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                            onClick = { page = FilesPickerPage.MCP },
                            onUpdateAssistant = onUpdateAssistant,
                        )
                    }

                    // Extensions (Quick Messages + Prompt Injections + Skills)
                    val modeAndLorebookCount =
                        if (assistant.allowConversationPromptInjection) {
                            conversation.modeInjectionIds.size + conversation.lorebookIds.size
                        } else {
                            assistant.modeInjectionIds.size + assistant.lorebookIds.size
                        }
                    val activeCount =
                        assistant.quickMessageIds.size +
                            modeAndLorebookCount +
                            assistant.enabledSkills.size
                    SegmentedListItem(
                        onClick = { page = FilesPickerPage.EXTENSIONS },
                        shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Package,
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                containerSize = 32.dp,
                                iconSize = 16.dp,
                            )
                        },
                        trailingContent = {
                            if (activeCount > 0) {
                                CountBadge(count = activeCount)
                            }
                        },
                    ) {
                        Text(stringResource(R.string.assistant_page_tab_extensions))
                    }

                    // Compress History Button
                    SegmentedListItem(
                        onClick = { onShowCompressDialogChange(true) },
                        shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.Package01,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                containerSize = 32.dp,
                                iconSize = 16.dp,
                            )
                        },
                        trailingContent = {
                            val contextTokens =
                                remember(conversation.messageNodes) {
                                    val messages = conversation.currentMessages
                                    val msg = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
                                    val checkpoint = messages.lastOrNull { it.isContextCheckpoint }
                                    if (msg == null || (checkpoint != null && checkpoint.createdAt > msg.createdAt)) {
                                        null
                                    } else {
                                        msg.usage?.totalTokens?.takeIf { it > 0 }
                                    }
                                }
                            val contextLength = chatModel?.contextLength?.takeIf { it > 0 }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(horizontalAlignment = Alignment.End) {
                                    if (conversation.messageNodes.isNotEmpty()) {
                                        Text(
                                            text = stringResource(R.string.chat_page_message_count, conversation.messageNodes.size),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (contextTokens != null && contextLength != null) {
                                        Text(
                                            text = "${contextTokens.formatNumber()} / ${contextLength.formatNumber()}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (contextTokens != null && contextLength != null) {
                                    ContextUsageRing(fraction = contextTokens.toFloat() / contextLength)
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.chat_page_compress_context))
                    }

                    // Auto-compress context
                    SegmentedListItem(
                        onClick = { onShowAutoCompressDialogChange(true) },
                        shapes = ListItemDefaults.segmentedShapes(index = itemIndex++, count = itemCount),
                        leadingContent = {
                            CardGroupIcon(
                                icon = HugeIcons.ArrowDown01,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                containerSize = 32.dp,
                                iconSize = 16.dp,
                            )
                        },
                        supportingContent = {
                            Text(stringResource(R.string.setting_model_page_auto_compress_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = settings.autoCompressEnabled,
                                onCheckedChange = { onShowAutoCompressDialogChange(true) },
                            )
                        },
                    ) {
                        Text(stringResource(R.string.setting_model_page_auto_compress))
                    }
                }
            }
        }
    }

    if (showCwdSheet && boundWorkspace != null) {
        WorkspaceCwdPickerSheet(
            workspaceId = boundWorkspace.id,
            currentCwd = conversation.workspaceCwd,
            onSelectCwd = { newCwd ->
                onUpdateConversation(conversation.copy(workspaceCwd = newCwd))
            },
            onDismiss = { showCwdSheet = false },
        )
    }

    if (showInjectionSheet) {
        InjectionQuickConfigSheet(
            conversation = conversation,
            assistant = assistant,
            settings = settings,
            onUpdateAssistant = onUpdateAssistant,
            onUpdateConversation = onUpdateConversation,
            onDismiss = { onShowInjectionSheetChange(false) },
            onDismissAll = onDismiss,
        )
    }

    if (showCompressDialog) {
        CompressContextDialog(
            onDismiss = {
                onShowCompressDialogChange(false)
                onDismiss()
            },
            onConfirm = { additionalPrompt, targetTokens, keepRecentMessages ->
                onCompressContext(additionalPrompt, targetTokens, keepRecentMessages)
            },
            totalMessages = conversation.currentMessages.size,
        )
    }
}

@Composable
private fun WorkspacePickerListItem(
    assistant: Assistant,
    conversation: Conversation,
    workspaces: List<WorkspaceEntity>,
    shapes: ListItemShapes,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onNavigateToDetail: (String) -> Unit,
    onNavigateToTerminal: (String) -> Unit,
    onNavigateToManage: () -> Unit,
    onNavigateToCreateWorkspace: () -> Unit,
) {
    var showSheet by remember { mutableStateOf(false) }
    val boundWorkspace =
        remember(workspaces, assistant.workspaceId) {
            workspaces.find { it.id == assistant.workspaceId?.toString() }
        }

    SegmentedListItem(
        onClick = { showSheet = true },
        shapes = shapes,
        leadingContent = {
            CardGroupIcon(
                icon = HugeIcons.Codesandbox,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                containerSize = 32.dp,
                iconSize = 16.dp,
            )
        },
        supportingContent = {
            Text(
                text = boundWorkspace?.let { main ->
                    val extraCount = (assistant.extraWorkspaceIds + conversation.extraWorkspaceIds)
                        .count { it.toString() != main.id }
                    if (extraCount > 0) {
                        stringResource(R.string.workspace_bound_count, main.name, extraCount)
                    } else {
                        main.name
                    }
                } ?: stringResource(R.string.assistant_page_workspace_unbound),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        trailingContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (boundWorkspace != null) {
                    IconButton(onClick = { onNavigateToDetail(boundWorkspace.id) }) {
                        Icon(
                            imageVector = HugeIcons.Settings02,
                            contentDescription = stringResource(R.string.workspace_detail),
                        )
                    }
                    if (boundWorkspace.shellStatus != WorkspaceShellStatus.DISABLED.name) {
                        IconButton(onClick = { onNavigateToTerminal(boundWorkspace.id) }) {
                            Icon(
                                imageVector = HugeIcons.ComputerTerminal01,
                                contentDescription = stringResource(R.string.workspace_terminal),
                            )
                        }
                    }
                }
            }
        },
    ) {
        Text(stringResource(R.string.assistant_page_workspace))
    }

    if (showSheet) {
        WorkspaceSelectSheet(
            assistant = assistant,
            workspaces = workspaces,
            onSelect = { workspaceId ->
                val newId = workspaceId?.let { Uuid.parse(it) }
                if (newId != assistant.workspaceId) {
                    onUpdateAssistant(assistant.copy(workspaceId = newId))
                    if (conversation.workspaceCwd != null) {
                        onUpdateConversation(conversation.copy(workspaceCwd = null))
                    }
                }
                showSheet = false
            },
            onManage = {
                showSheet = false
                onNavigateToManage()
            },
            onCreate = {
                showSheet = false
                onNavigateToCreateWorkspace()
            },
            onDismiss = { showSheet = false },
            extraWorkspaceIds = conversation.extraWorkspaceIds.map { it.toString() }.toSet(),
            excludedWorkspaceIds = assistant.excludedWorkspaceIds.map { it.toString() }.toSet(),
            onToggleExcluded = { workspaceId, excluded ->
                val id = Uuid.parse(workspaceId)
                onUpdateAssistant(
                    if (excluded) {
                        assistant.copy(
                            excludedWorkspaceIds = assistant.excludedWorkspaceIds + id,
                            extraWorkspaceIds = assistant.extraWorkspaceIds - id,
                            workspaceId = if (assistant.workspaceId == id) null else assistant.workspaceId,
                        )
                    } else {
                        assistant.copy(excludedWorkspaceIds = assistant.excludedWorkspaceIds - id)
                    },
                )
            },
            onToggleExtra = { workspaceId, checked ->
                val id = Uuid.parse(workspaceId)
                onUpdateConversation(
                    conversation.copy(
                        extraWorkspaceIds = if (checked) {
                            conversation.extraWorkspaceIds + id
                        } else {
                            conversation.extraWorkspaceIds - id
                        },
                    ),
                )
            },
        )
    }
}

@Composable
private fun ExtensionPickerPage(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onBack: () -> Unit,
    onDismissAll: () -> Unit,
) {
    val navController = LocalNavController.current

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.75f)
                .padding(horizontal = 16.dp),
    ) {
        SheetHeader(
            title = stringResource(R.string.assistant_page_tab_extensions),
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(HugeIcons.ArrowLeft01, contentDescription = stringResource(R.string.back))
                }
            },
        )
        ExtensionSelector(
            assistant = assistant,
            settings = settings,
            onUpdate = onUpdateAssistant,
            conversation = conversation,
            onUpdateConversation = onUpdateConversation,
            modifier = Modifier.weight(1f),
            onNavigateToQuickMessages = {
                onDismissAll()
                navController.navigate(Screen.QuickMessages)
            },
            onNavigateToPrompts = {
                onDismissAll()
                navController.navigate(Screen.Prompts)
            },
            onNavigateToSkills = {
                onDismissAll()
                navController.navigate(Screen.Skills)
            },
        )

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun InjectionQuickConfigSheet(
    conversation: Conversation,
    assistant: Assistant,
    settings: Settings,
    onUpdateAssistant: (Assistant) -> Unit,
    onUpdateConversation: (Conversation) -> Unit,
    onDismiss: () -> Unit,
    onDismissAll: () -> Unit,
) {
    val sheetState =
        rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    val navController = LocalNavController.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.75f)
                    .padding(horizontal = 16.dp),
        ) {
            ExtensionSelector(
                assistant = assistant,
                settings = settings,
                onUpdate = onUpdateAssistant,
                conversation = conversation,
                onUpdateConversation = onUpdateConversation,
                modifier = Modifier.weight(1f),
                onNavigateToQuickMessages = {
                    onDismissAll()
                    navController.navigate(Screen.QuickMessages)
                },
                onNavigateToPrompts = {
                    onDismissAll()
                    navController.navigate(Screen.Prompts)
                },
                onNavigateToSkills = {
                    onDismissAll()
                    navController.navigate(Screen.Skills)
                },
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

private class AttachmentAction(
    val icon: ImageVector,
    @param:StringRes val label: Int,
    val onClick: () -> Unit,
)

@Composable
private fun AttachmentGrid(
    actions: List<AttachmentAction>,
    modifier: Modifier = Modifier,
) {
    val perRow = if (actions.size <= 4) actions.size else (actions.size + 1) / 2
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        actions.chunked(perRow).fastForEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                row.fastForEach { action ->
                    AttachmentTile(
                        action = action,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun AttachmentTile(
    action: AttachmentAction,
    modifier: Modifier = Modifier,
) {
    FilledTonalButton(
        onClick = action.onClick,
        shapes =
            ButtonDefaults.shapes(
                shape = MaterialTheme.shapes.extraLarge,
                pressedShape = MaterialTheme.shapes.medium,
            ),
        modifier = modifier.heightIn(min = 78.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 14.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = action.icon,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
            )
            Text(
                text = stringResource(action.label),
                autoSize = TextAutoSize.StepBased(minFontSize = 11.sp, maxFontSize = 13.sp),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun CountBadge(count: Int) {
    Badge(
        containerColor = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ) {
        Text(count.toString())
    }
}

@Composable
private fun ContextUsageRing(fraction: Float) {
    val color =
        when {
            fraction >= 0.9f -> MaterialTheme.colorScheme.error
            fraction >= 0.7f -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.primary
        }
    CircularProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = Modifier.size(24.dp),
        color = color,
        strokeWidth = 3.dp,
        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )
}

@Preview(showBackground = true)
@Composable
private fun AttachmentGridPreview() {
    AttachmentGrid(
        actions =
            listOf(
                AttachmentAction(HugeIcons.Camera01, R.string.take_picture) {},
                AttachmentAction(HugeIcons.Image02, R.string.photo) {},
                AttachmentAction(HugeIcons.Video01, R.string.video) {},
                AttachmentAction(HugeIcons.MusicNote03, R.string.audio) {},
                AttachmentAction(HugeIcons.Files02, R.string.upload_file) {},
            ),
        modifier = Modifier.padding(16.dp),
    )
}
