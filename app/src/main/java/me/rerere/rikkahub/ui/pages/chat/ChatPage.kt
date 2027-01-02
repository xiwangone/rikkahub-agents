package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.ChatScrollMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findChatModelFor
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.resolveAssistantFor
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.canForkFromCheckpoint
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.ai.AutoTaskConfig
import me.rerere.rikkahub.ui.components.ai.AutoTaskDialog
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.components.ai.CompressContextDialog

import me.rerere.rikkahub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkahub.ui.components.ai.readAutoTaskConfig
import me.rerere.rikkahub.ui.components.ai.writeAutoTaskConfig
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.base64Decode
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

internal class ClearContextConfirmation(private val onConfirm: () -> Job) {
    private val mutableVisible = MutableStateFlow(false)
    private val mutableRunning = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = mutableVisible.asStateFlow()
    val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    fun request() {
        if (!mutableRunning.value) mutableVisible.value = true
    }

    fun cancel() {
        if (!mutableRunning.value) mutableVisible.value = false
    }

    fun confirm() {
        if (!mutableVisible.value || mutableRunning.value) return
        mutableRunning.value = true
        onConfirm().invokeOnCompletion {
            mutableVisible.value = false
            mutableRunning.value = false
        }
    }
}

internal fun requestNewChat(
    requestLeaveTemporaryIfNeeded: (() -> Unit) -> Unit,
    navigateToNewChat: () -> Unit,
) {
    requestLeaveTemporaryIfNeeded(navigateToNewChat)
}

@Composable
fun ChatPage(
    id: Uuid,
    text: String?,
    files: List<Uri>,
    nodeId: Uuid? = null,
    assistantId: Uuid? = null,
    autoVoice: Boolean = false,
    temporary: Boolean = false,
) {
    val vm: ChatVM =
        koinViewModel(
            key = id.toString(),
            parameters = {
                parametersOf(chatVmKey(id.toString(), assistantId?.toString(), temporary))
            },
        )
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val setting by vm.settings.collectAsStateWithLifecycle()
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val rawLoadingJob by vm.conversationJob.collectAsStateWithLifecycle()
    val stopping by vm.stopping.collectAsStateWithLifecycle()
    // 点停止后任务还要收尾（落最终形状），但生成态同帧停转，不等 job 完成。
    val loadingJob = rawLoadingJob?.takeUnless { stopping }
    val processingStatus by vm.processingStatus.collectAsStateWithLifecycle()
    val currentChatModel by vm.currentChatModel.collectAsStateWithLifecycle()
    val enableWebSearch by vm.enableWebSearch.collectAsStateWithLifecycle()
    val errors by vm.errors.collectAsStateWithLifecycle()

    // 新会话发出第一条消息前，跟随抽屉当前选中的文件夹
    // Lint: LocalContext 不应被强转为 Activity（ContextCastToActivity）→ 用 LocalActivity；
    // 但 LocalActivity.current 的静态类型是 Activity，而 ViewModelStoreOwner 由 ComponentActivity 实现，
    // 故再收窄一层。
    val hostActivity =
        checkNotNull(LocalActivity.current as? androidx.activity.ComponentActivity) {
            "ChatPage requires a ComponentActivity host"
        }
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = hostActivity)
    val selectedFolderId by drawerVm.selectedFolderId.collectAsStateWithLifecycle()
    LaunchedEffect(selectedFolderId) {
        vm.updateDraftFolder(selectedFolderId)
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    var pendingTemporaryExitAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val requestLeaveTemporaryIfNeeded: (() -> Unit) -> Unit = { action ->
        if (conversation.isTemporary || temporary) {
            if (conversation.messageNodes.isNotEmpty()) {
                pendingTemporaryExitAction = action
            } else {
                vm.discardTemporaryConversation()
                action()
            }
        } else {
            action()
        }
    }

    BackHandler(enabled = (conversation.isTemporary || temporary) && !drawerState.isOpen) {
        requestLeaveTemporaryIfNeeded {
            if (!navController.closeTemporaryChat()) {
                navigateToChatPage(navController)
            }
        }
    }

    pendingTemporaryExitAction?.let { leaveAction ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingTemporaryExitAction = null },
            title = { Text(stringResource(R.string.temporary_chat_leave_title)) },
            text = { Text(stringResource(R.string.temporary_chat_leave_message)) },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        pendingTemporaryExitAction = null
                        vm.discardTemporaryConversation()
                        leaveAction()
                    },
                ) {
                    Text(stringResource(R.string.temporary_chat_leave_confirm))
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingTemporaryExitAction = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            },
        )
    }

    // Handle back press when drawer is open
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // Clear input focus so popup transitions cannot reopen the keyboard.
    // isOpen only flips after the open animation ends; targetValue flips when it
    // starts, so the keyboard and selection handles do not cover the drawer.
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    @Suppress("DEPRECATION") // LocalWindowInfo replaces this in a future Compose bump
    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    // 语音模式启动器（放在自适应抽屉分支之上：窗口尺寸变化不重建会话）
    val startVoiceMode = rememberVoiceModeStarter(vm, setting)
    var dictationRequestToken by remember(id) { mutableStateOf(0L) }
    val widgetDictationRequest = (hostActivity as? me.rerere.rikkahub.RouteActivity)?.widgetDictationRequest
    LaunchedEffect(id, widgetDictationRequest?.sequence) {
        val request = widgetDictationRequest ?: return@LaunchedEffect
        if (request.conversationId == id.toString()) {
            dictationRequestToken = request.sequence
            (hostActivity as? me.rerere.rikkahub.RouteActivity)?.consumeWidgetDictationRequest(request.sequence)
        }
    }
    var autoVoiceStarted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(autoVoice) {
        if (autoVoice && !autoVoiceStarted) {
            autoVoiceStarted = true
            startVoiceMode()
        }
    }

    val inputState = vm.inputState

    // 处理传入的 files 和 text 参数，和草稿的先后由 VM 决定
    LaunchedEffect(files, text) {
        vm.applyIncomingContent(files, text?.base64Decode())
    }

    val chatListState = rememberLazyListState(prefetchStrategy = remember { ChatListPrefetchStrategy() })
    val chatScrollAnchor = remember(setting.displaySetting.chatScrollMode) {
        ChatScrollAnchorState(followReply = setting.displaySetting.chatScrollMode == ChatScrollMode.FOLLOW_REPLY)
    }
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                val index = conversation.messageNodes.indexOfFirst { it.id == nodeId }
                if (index >= 0) {
                    chatListState.scrollToItem(index)
                }
            } else {
                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    when {
        isBigScreen -> {
            PermanentNavigationDrawer(
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting,
                    )
                },
            ) {
                ChatPageContent(
                    onRequestLeaveTemporary = requestLeaveTemporaryIfNeeded,
                    onStartVoiceMode = startVoiceMode,
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    chatScrollAnchor = chatScrollAnchor,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    dictationRequestToken = dictationRequestToken,
                    bigScreen = true,
                    showBack = navController.isImMode,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    onRetryError = { vm.retryError(it) },
                )
            }
        }

        else -> {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting,
                    )
                },
            ) {
                ChatPageContent(
                    onRequestLeaveTemporary = requestLeaveTemporaryIfNeeded,
                    onStartVoiceMode = startVoiceMode,
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    chatScrollAnchor = chatScrollAnchor,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    dictationRequestToken = dictationRequestToken,
                    bigScreen = false,
                    showBack = navController.isImMode,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    onRetryError = { vm.retryError(it) },
                )
            }
            BackHandler(drawerState.isOpen) {
                scope.launch { drawerState.close() }
            }
        }
    }

    // 自动压缩触发确认弹窗：达到触发点时询问「是否确认压缩？」
    // 确认 → 压缩；取消 → 延后触发点（当前累计值 + 阈值，累计统计不清零）
    // 压缩完成后提示缓存前缀已重置（下一条消息缓存 miss）
    val toaster = LocalToaster.current
    val context = LocalContext.current
    LaunchedEffect(vm.compressCacheResetNotice) {
        if (vm.compressCacheResetNotice) {
            toaster.show(
                context.getString(R.string.auto_compress_cache_reset_notice),
                type = ToastType.Warning,
            )
            vm.consumeCompressCacheResetNotice()
        }
    }
    // 分享带进来的附件有复制失败 / 类型不支持：逐个报文件名，不能让附件悄悄少了
    LaunchedEffect(vm.incomingFilesNotice) {
        val notice = vm.incomingFilesNotice ?: return@LaunchedEffect
        notice.failedNames.forEach { name ->
            toaster.show(
                context.getString(R.string.chat_input_file_read_failed, name),
                type = ToastType.Error,
            )
        }
        notice.unsupportedNames.forEach { name ->
            toaster.show(
                context.getString(R.string.chat_input_unsupported_file_type, name),
                type = ToastType.Error,
            )
        }
        vm.consumeIncomingFilesNotice()
    }
    if (vm.pendingAutoCompressConfirm) {
        AlertDialog(
            onDismissRequest = { vm.cancelAutoCompress() },
            title = { Text(stringResource(R.string.auto_compress_confirm_title)) },
            text = { Text(stringResource(R.string.auto_compress_confirm_desc)) },
            confirmButton = {
                TextButton(onClick = { vm.confirmAutoCompress() }) {
                    Text(stringResource(R.string.settings_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.cancelAutoCompress() }) {
                    Text(stringResource(R.string.settings_cancel))
                }
            },
        )
    }
}

@Composable
private fun ChatPageContent(
    onRequestLeaveTemporary: (() -> Unit) -> Unit = { it() },
    onStartVoiceMode: () -> Unit,
    dictationRequestToken: Long,
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    showBack: Boolean = false,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    chatScrollAnchor: ChatScrollAnchorState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRetryError: (ChatError) -> Unit,
) {
    val sessionTotals by vm.sessionTotals.collectAsStateWithLifecycle()
    val lifetimeTotals by vm.lifetimeTotals.collectAsStateWithLifecycle()
    val mergedTotals =
        remember(lifetimeTotals, sessionTotals) {
            lifetimeTotals?.let { lt ->
                val input = maxOf(lt.inputTokens, sessionTotals.inputTokens)
                val output = maxOf(lt.outputTokens, sessionTotals.outputTokens)
                val cached = maxOf(lt.cachedTokens, sessionTotals.cachedTokens).coerceAtMost(input)
                val cost = maxOf(lt.costUsd, sessionTotals.costUsd)
                val count = maxOf(lt.turns, sessionTotals.messageCount)
                me.rerere.rikkahub.costguards.TokenBudgetTracker.Totals(
                    inputTokens = input,
                    outputTokens = output,
                    cachedTokens = cached,
                    totalTokens = input + output,
                    perMessageMax = sessionTotals.perMessageMax,
                    messageCount = count,
                    lastRequestHitPct = sessionTotals.lastRequestHitPct,
                    costUsd = cost,
                )
            } ?: sessionTotals
        }
    // 待发送队列长度：> 0 时输入区上方显示「待发送 N 条」
    val pendingQueue by vm.pendingQueue.collectAsStateWithLifecycle()
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    // 资源取值走 LocalResources（configuration-aware）：Composable 作用域内用 context.getString 会被 lint 判为配置变化后取到过期值。
    val resources = LocalResources.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    // Vault 授权（对话输入框 🔑）
    val vaultSessionManager: me.rerere.rikkahub.data.vault.VaultSessionManager = koinInject()
    val biometricBuffer: me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer = koinInject()
    var showVaultAuthDialog by remember { mutableStateOf(false) }
    // 授权时长选择（rememberSaveable：跨弹窗开合/页面重建记忆）
    var vaultAuthForever by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var vaultAuthorized by remember { mutableStateOf(false) }
    var vaultAuthMsg by remember { mutableStateOf<String?>(null) }

    fun checkVaultAuth() {
        scope.launch {
            // 工具桥模式：授权状态 = 存在未过期内存会话（不再依赖沙箱 vault-token 文件或查询数据库）
            vaultAuthorized = vaultSessionManager.hasActiveAuthorization()
        }
    }
    fun doVaultAuthorize(ttlMs: Long) {
        scope.launch {
            me.rerere.rikkahub.data.log.AppLog.d("VaultAuth", "授权点击：ttlMs=$ttlMs")
            val ok = me.rerere.rikkahub.data.vault.VaultBiometric.authenticate(
                context, biometricBuffer, context.getString(R.string.vault_authorize_title),
            )
            if (!ok) {
                vaultAuthMsg = context.getString(R.string.vault_authorize_cancelled)
                me.rerere.rikkahub.data.log.AppLog.d("VaultAuth", "指纹取消/失败")
                return@launch
            }
            runCatching {
                // 工具桥模式：签发授权会话（30 分钟/一直有效），不再写沙箱 vault-token（Web 通道已退役）
                vaultSessionManager.issueSessionToken(ttlMs = ttlMs)
                me.rerere.rikkahub.data.log.AppLog.d("VaultAuth", "授权会话签发成功 ttlMs=$ttlMs")
                vaultAuthorized = true
                vaultAuthMsg = context.getString(R.string.vault_authorize_success)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                me.rerere.rikkahub.data.log.AppLog.d("VaultAuth", "授权失败: ${e.message}")
                vaultAuthMsg = context.getString(R.string.chat_page_vault_auth_failed, e.message)
            }
        }
    }
    fun doVaultRevoke() {
        scope.launch {
            runCatching {
                vaultSessionManager.revokeAll()
                val ws = workspaceRepository.getAll().firstOrNull()
                if (ws != null) {
                    val deleted =
                        runCatching {
                            workspaceRepository.deleteFile(
                                ws.id,
                                me.rerere.workspace.WorkspaceStorageArea.FILES,
                                "credentials/vault-token",
                                false,
                            )
                        }
                            .onFailure { if (it is CancellationException) throw it }
                    me.rerere.rikkahub.data.log.AppLog.d("VaultRevoke", "deleteFile FILES 结果=${deleted.getOrNull()} 异常=${deleted.exceptionOrNull()?.message} ws.id=${ws.id} root=${ws.root}")
                } else {
                    me.rerere.rikkahub.data.log.AppLog.d("VaultRevoke", "ws 为 null——未执行 deleteFile")
                }
                vaultAuthorized = false
                vaultAuthMsg = resources.getString(R.string.vault_authorize_revoked)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                me.rerere.rikkahub.data.log.AppLog.d("VaultRevoke", "撤销失败: ${e.message}")
                vaultAuthMsg = resources.getString(R.string.chat_page_vault_revoke_failed, e.message)
            }
        }
    }
    // 进入对话页时检查沙箱授权状态（token 文件是否存在）
    LaunchedEffect(Unit) { checkVaultAuth() }
    var previewMode by rememberSaveable { mutableStateOf(false) }
    val hazeState = rememberHazeState()
    val assistant = setting.resolveAssistantFor(conversation.assistantId)
    // 该会话是否在用独立模型（助手允许 + 会话有覆盖）：决定「恢复为助手模型」提示是否出现
    val hasConversationModelOverride = assistant.allowPerConversationModel && conversation.chatModelId != null
    var showFilesSheet by remember { mutableStateOf(false) }
    var showSlashExportSheet by remember { mutableStateOf(false) }
    var showSlashCompactDialog by remember { mutableStateOf(false) }
    val clearContextConfirmation = remember(vm) { ClearContextConfirmation { vm.clearConversationContext() } }
    val showClearContextConfirmation by clearContextConfirmation.visible.collectAsStateWithLifecycle()
    val clearContextRunning by clearContextConfirmation.running.collectAsStateWithLifecycle()
    var showAutoTaskDialog by remember { mutableStateOf(false) }
    var autoTaskConfig by remember { mutableStateOf(readAutoTaskConfig(context)) }
    // 等用户选择分支从哪里开始的消息
    var forkingMessageId by remember { mutableStateOf<Uuid?>(null) }
    val forkAt: (Uuid, Boolean) -> Unit = { messageId, fromLastCheckpoint ->
        scope.launch {
            val fork = vm.forkMessage(messageId, fromLastCheckpoint)
            navigateToChatPage(navController, chatId = fork.id)
        }
    }

    val completionProviders =
        remember(assistant.workspaceId, conversation.workspaceCwd, workspaceRepository) {
            assistant.workspaceId
                ?.let { workspaceId ->
                    listOf(
                        WorkspaceCompletionProvider(
                            workspaceId = workspaceId.toString(),
                            repository = workspaceRepository,
                            currentCwd = conversation.workspaceCwd,
                            refreshScope = scope,
                        ),
                    )
                }.orEmpty()
        }

    TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize(),
    ) {
        AssistantBackground(
            setting = setting,
            modifier = Modifier.hazeSource(hazeState),
            assistantId = conversation.assistantId,
        )
        Scaffold(
            topBar = {
                TopBar(
                    showBack = showBack,
                    onBackClick = {
                        onRequestLeaveTemporary {
                            if (conversation.isTemporary && !navController.closeTemporaryChat()) {
                                navigateToChatPage(navController)
                            } else if (!conversation.isTemporary) {
                                navController.popBackStack()
                            }
                        }
                    },
                    settings = setting,
                    conversation = conversation,
                    bigScreen = bigScreen,
                    drawerState = drawerState,
                    previewMode = previewMode,
                    onNewChat = {
                        requestNewChat(onRequestLeaveTemporary) {
                            navigateToChatPage(navController)
                        }
                    },
                    onNewTemporaryChat = {
                        if (conversation.isTemporary) {
                            // Eye toggle while temporary: close it and return
                            // to the conversation underneath.
                            onRequestLeaveTemporary {
                                if (!navController.closeTemporaryChat()) {
                                    navigateToChatPage(navController)
                                }
                            }
                        } else {
                            navigateToChatPage(navController, temporary = true)
                        }
                    },
                    onClickMenu = {
                        previewMode = !previewMode
                    },
                    onUpdateTitle = {
                        vm.updateTitle(it)
                    },
                    conversationModelOverride = hasConversationModelOverride,
                    onResetConversationModel = { vm.clearChatModel(conversation.id) },
                )
            },
            bottomBar = {
                Column(
                    // 底栏是不透明面板：加背景，避免可滚动内容从底栏下方透出来（曾出现消息与底栏文字重叠）
                    modifier = Modifier.background(MaterialTheme.colorScheme.background),
                ) {
                    ChatInput(
                        state = inputState,
                        loading = loadingJob != null,
                        messageQueue = pendingQueue,
                        onRemoveQueuedMessage = vm::removeQueuedMessage,
                        onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                        onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                        onResumeMessageQueue = vm::resumeMessageQueue,
                        onStartVoiceMode = onStartVoiceMode,
                        dictationRequestToken = dictationRequestToken,
                        voiceState = voiceState,
                        onStopVoiceMode = vm.voiceSession::stop,
                        settings = setting,
                        conversationModelId = conversation.chatModelId,
                        conversationAssistantId = conversation.assistantId,
                    onResetConversationModel =
                        if (hasConversationModelOverride) {
                            { vm.clearChatModel(conversation.id) }
                        } else {
                            null
                        },
                        hazeState = hazeState,
                        completionProviders = completionProviders,
                        onSlashCommand = { commandId ->
                            when (commandId) {
                                "new" -> requestNewChat(onRequestLeaveTemporary) {
                                    navigateToChatPage(navController)
                                }
                                "clear" -> clearContextConfirmation.request()
                                "export" -> showSlashExportSheet = true
                                "compact" -> showSlashCompactDialog = true
                                "retry" -> vm.retryLastGeneration()
                                "stop" -> vm.stopGeneration()
                                "settings" -> navController.navigate(Screen.Setting)
                            }
                        },
                        onCancelClick = {
                            vm.stopGeneration()
                        },
                        enableSearch = enableWebSearch,
                        sessionTotals = sessionTotals,
                        lifetimeTotals = lifetimeTotals,
                        onToggleSearch = {
                            val current = setting.resolveAssistantFor(conversation.assistantId)
                            vm.updateSettings { next ->
            next.copy(
                                    assistants =
                                        next.assistants.map { assistant ->
                                            if (assistant.id == current.id) {
                                                assistant.copy(enableWebSearch = !enableWebSearch)
                                            } else {
                                                assistant
                                            }
                                        },
                                )
        }
                        },
                        onSendClick = {
                            // 发送前置校验必须与生成链路口径一致（ChatService 生成时用
                            // conversation.chatModelId ?: assistant.chatModelId ?: settings.chatModelId）：
                            // 会话级模型覆盖也算「已选模型」。此前只查全局 currentChatModel，
                            // 用户在会话里选了模型、助手/全局默认未配时照样被「请先选择模型」
                            // toast 挡掉，且输入框不清空（E2B Run5 P8 实证——真 bug）。
                            val effectiveChatModel =
                                setting.findChatModelFor(conversation.chatModelId, conversation.assistantId)
                            if (effectiveChatModel == null) {
                                toaster.show(
                                    resources.getString(R.string.chat_select_model_first),
                                    type = ToastType.Error,
                                )
                                return@ChatInput
                            }
                            if (inputState.isEditing()) {
                                vm.handleMessageEdit(
                                    parts = inputState.getContents(),
                                    messageId = inputState.editingMessage!!,
                                )
                            } else {
                                chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                                vm.handleMessageSend(inputState.getContents())
                            }
                            inputState.clearInput()
                        },
                        onLongSendClick = {
                            if (inputState.isEditing()) {
                                vm.handleMessageEdit(
                                    parts = inputState.getContents(),
                                    messageId = inputState.editingMessage!!,
                                )
                            } else {
                                chatScrollAnchor.anchorNextUserMessage(conversation.messageNodes)
                                vm.handleMessageSend(content = inputState.getContents(), answer = false)
                            }
                            inputState.clearInput()
                        },
                        onUpdateChatModel = {
                            vm.setChatModel(conversationId = conversation.id, model = it)
                        },
                        onUpdateAssistant = {
                            vm.updateSettings { current ->
            current.copy(
                                    assistants =
                                        current.assistants.map { assistant ->
                                            if (assistant.id == it.id) {
                                                it
                                            } else {
                                                assistant
                                            }
                                        },
                                )
        }
                        },
                        onSelectConversationAssistant = { selectedAssistant ->
                            vm.moveConversationToAssistant(conversation, selectedAssistant.id)
                        },
                        onUpdateSearchService = { index ->
                            vm.updateSettings { current ->
            current.copy(
                                    searchServiceSelected = index,
                                )
        }
                        },
                        onMoreClick = {
                            showFilesSheet = true
                        },
                        onVaultAuthorizeClick = {
                            checkVaultAuth()
                            showVaultAuthDialog = true
                        },
                        onAutoClick = {
                            autoTaskConfig = readAutoTaskConfig(context)
                            showAutoTaskDialog = true
                        },
                    )
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            ChatList(
                innerPadding = innerPadding,
                conversation = conversation,
                state = chatListState,
                scrollAnchor = chatScrollAnchor,
                loading = loadingJob != null,
                processingStatus = processingStatus,
                previewMode = previewMode,
                settings = setting,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRetryError = onRetryError,
                onRegenerate = {
                    chatScrollAnchor.anchorTurnOf(conversation.messageNodes, it.id)
                    vm.regenerateAtMessage(it)
                },
                onEdit = {
                    inputState.editingMessage = it.id
                    inputState.setContents(it.parts)
                },
                onForkMessage = {
                    if (conversation.canForkFromCheckpoint(it.id)) {
                        forkingMessageId = it.id
                    } else {
                        forkAt(it.id, false)
                    }
                },
                onQuote = {
                    inputState.quoteText(it)
                    // 输入框未挂载时请求焦点会抛异常，引用本身已经存好
                    runCatching { inputState.focusRequester.requestFocus() }
                },
                onDelete = {
                    if (loadingJob != null) {
                        vm.showDeleteBlockedWhileGeneratingError()
                    } else {
                        vm.deleteMessage(it)
                    }
                },
                onUpdateMessage = { newNode ->
                    val latest = vm.conversation.value
                    vm.updateConversation(
                        latest.copy(
                            messageNodes =
                                latest.messageNodes.map { node ->
                                    if (node.id == newNode.id) {
                                        newNode
                                    } else {
                                        node
                                    }
                                },
                        ),
                    )
                    vm.saveConversationAsync()
                },
                onClickSuggestion = { suggestion ->
                    inputState.exitEditing()
                    inputState.setMessageText(suggestion)
                },
                onTranslate = { message, locale ->
                    vm.translateMessage(message, locale)
                },
                onClearTranslation = { message ->
                    vm.clearTranslationField(message.id)
                },
                onJumpToMessage = { index ->
                    previewMode = false
                    scope.launch {
                        chatListState.requestScrollToItem(index)
                    }
                },
                onToolApproval = { toolCallId, approved, reason, scope, toolName ->
                    vm.handleToolApproval(toolCallId, approved, reason, scope, toolName)
                },
                onToolAnswer = { toolCallId, answer ->
                    vm.handleToolAnswer(toolCallId, answer)
                },
                onToggleFavorite = { node ->
                    vm.toggleMessageFavorite(node)
                },
                onConversationSystemPromptChange = { newPrompt ->
                    vm.updateConversation(vm.conversation.value.copy(customSystemPrompt = newPrompt))
                    vm.saveConversationAsync()
                },
                sessionTotals = mergedTotals,
            )
        }

        if (showClearContextConfirmation) {
            AlertDialog(
                onDismissRequest = clearContextConfirmation::cancel,
                title = { Text(stringResource(R.string.chat_input_slash_clear_title)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.chat_input_slash_clear_message))
                        if (clearContextRunning) {
                            androidx.compose.material3.CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = clearContextConfirmation::confirm,
                        enabled = !clearContextRunning,
                    ) {
                        Text(stringResource(R.string.settings_confirm))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = clearContextConfirmation::cancel,
                        enabled = !clearContextRunning,
                    ) {
                        Text(stringResource(R.string.settings_cancel))
                    }
                },
            )
        }

        forkingMessageId?.let { messageId ->
            ForkConversationDialog(
                onDismiss = { forkingMessageId = null },
                onFork = { fromLastCheckpoint ->
                    forkingMessageId = null
                    forkAt(messageId, fromLastCheckpoint)
                },
            )
        }

        if (showSlashCompactDialog) {
            CompressContextDialog(
                onDismiss = { showSlashCompactDialog = false },
                onConfirm = vm::handleCompressContext,
                totalMessages = conversation.messageNodes.size,
            )
        }
        ChatExportSheet(
            visible = showSlashExportSheet,
            onDismissRequest = { showSlashExportSheet = false },
            conversation = conversation,
            selectedMessages = conversation.messageNodes.mapNotNull { node ->
                node.messages.getOrNull(node.selectIndex)
            },
        )
        if (showFilesSheet) {
            ChatFilesPickerSheet(
                inputState = inputState,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                vm = vm,
                onStartVoiceMode = if (setting.getSelectedASRProvider()?.supportsServerVadVoiceMode == true) {
                    onStartVoiceMode
                } else {
                    null
                },
                onDismiss = { showFilesSheet = false },
            )
        }

        if (showAutoTaskDialog) {
            AutoTaskDialog(
                config = autoTaskConfig,
                onDismiss = { showAutoTaskDialog = false },
                onConfirm = { config ->
                    autoTaskConfig = config
                    writeAutoTaskConfig(context, config)
                    vm.scheduleAutoTask(config)
                },
                onStop = {
                    vm.cancelAutoTask()
                    writeAutoTaskConfig(context, AutoTaskConfig())
                    autoTaskConfig = AutoTaskConfig()
                },
                hasActiveTask = vm.autoTaskActive.collectAsStateWithLifecycle().value,
            )
        }

        // Vault 授权弹窗：①授权（自动签发写沙箱）②授权时间 ③跳转凭证入口
        if (showVaultAuthDialog) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showVaultAuthDialog = false },
                title = { Text(stringResource(R.string.vault_authorize_dialog_title)) },
                text = {
                    ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        vaultAuthMsg?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        }
                        // 授权状态
                        Text(
                            text =
                                when {
                                    vaultAuthorized && vaultAuthForever -> stringResource(R.string.vault_authorize_status_on_forever)
                                    vaultAuthorized -> stringResource(R.string.vault_authorize_status_on)
                                    else -> stringResource(R.string.vault_authorize_status_off)
                                },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        // ② 授权时间选择
                        androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                androidx.compose.material3.RadioButton(selected = !vaultAuthForever, onClick = { vaultAuthForever = false })
                                Text(stringResource(R.string.vault_authorize_short), style = MaterialTheme.typography.bodyMedium)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                androidx.compose.material3.RadioButton(selected = vaultAuthForever, onClick = { vaultAuthForever = true })
                                Text(stringResource(R.string.vault_authorize_forever), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                },
                confirmButton = {
                    // ① 主授权按钮：未授权=授权；已授权=重新授权（按当前时长选择，直接覆盖旧 token）
                    TextButton(
                        onClick = {
                            doVaultAuthorize(if (vaultAuthForever) Long.MAX_VALUE else 30L * 60 * 1000)
                            showVaultAuthDialog = false
                        },
                    ) {
                        Text(
                            stringResource(
                                if (vaultAuthorized) R.string.vault_authorize_renew else R.string.vault_authorize_confirm,
                            ),
                        )
                    }
                },
                dismissButton = {
                    Row {
                        if (vaultAuthorized) {
                            TextButton(onClick = { doVaultRevoke(); showVaultAuthDialog = false }) {
                                Text(stringResource(R.string.vault_authorize_revoke), color = MaterialTheme.colorScheme.error)
                            }
                        }
                        // ③ 跳转凭证相关入口
                        TextButton(
                            onClick = {
                                showVaultAuthDialog = false
                                navController.navigate(me.rerere.rikkahub.Screen.Vault)
                            },
                        ) { Text(stringResource(R.string.vault_authorize_open_vault)) }
                        TextButton(onClick = { showVaultAuthDialog = false }) { Text(stringResource(R.string.settings_cancel)) }
                    }
                },
            )
        }
    }
}
