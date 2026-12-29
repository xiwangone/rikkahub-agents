package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage

import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.costguards.LifetimeUsage
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.data.ai.ContextBudgetPlanner
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.ChatDraft
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.forConversation
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.clearTranslationField
import me.rerere.rikkahub.service.compressConversation
import me.rerere.rikkahub.service.deleteMessage
import me.rerere.rikkahub.service.effectiveKeepRecent
import me.rerere.rikkahub.service.editMessage
import me.rerere.rikkahub.service.forkConversationAtMessage
import me.rerere.rikkahub.service.generateSuggestion
import me.rerere.rikkahub.service.generateTitle
import me.rerere.rikkahub.service.handleToolApproval
import me.rerere.rikkahub.service.translateMessage
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.ui.components.ai.AutoTaskConfig
import me.rerere.rikkahub.ui.components.ai.MAX_AUTO_TASK_IDLE_SECONDS
import me.rerere.rikkahub.ui.components.ai.MIN_AUTO_TASK_IDLE_SECONDS
import me.rerere.rikkahub.ui.components.ai.resolveAutoTaskMessage
import me.rerere.rikkahub.ui.components.ai.writeAutoTaskConfig
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import me.rerere.rikkahub.utils.UpdateChecker
import java.util.Calendar
import java.util.Locale
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.combine
import me.rerere.rikkahub.data.datastore.resolveAssistantFor

private const val TAG = "ChatVM"
private const val DRAFT_SAVE_DEBOUNCE_MS = 300L

/**
 * 会话的联网搜索开关读会话自己的助手（与开关写入侧同口径），不是全局当前助手。
 */
internal fun webSearchEnabledFor(settings: Settings, conversation: Conversation): Boolean =
    settings.resolveAssistantFor(conversation.assistantId).enableWebSearch

class ChatVM(
    id: String,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    val updateChecker: UpdateChecker,
    private val filesManager: FilesManager,
    private val favoriteRepository: FavoriteRepository,
    private val draftStore: ChatDraftStore,
    private val appScope: AppScope,
) : ViewModel() {
    // The DI key packs conversation id and the optional explicitly requested
    // assistant id (see chatVmKey); plain ids keep working unchanged.
    private val keyParts = id.split('|')
    private val _conversationId: Uuid = Uuid.parse(keyParts.first())
    private val requestedAssistantId: String? = keyParts.getOrNull(1)?.ifEmpty { null }
    val isTemporarySession: Boolean = keyParts.getOrNull(2) == "temp"
    val conversation: StateFlow<Conversation> = chatService.getConversationFlow(_conversationId)

    // 会话级 token 累计（当前分支所有消息 usage 之和），供聊天底部统计条展示
    /** 待发送队列（生成中发送的消息按序排队，本轮结束后自动发出）。 */
    val pendingQueue: StateFlow<MessageQueueState> =
        chatService.messageQueueState(_conversationId)

    /**
     * 语音模式会话控制器（跨重组/旋转保持，因为放在 ViewModel 里）。
     *
     * 语音不自己持有队列：它只是往聊天队列投递消息（[ChatService.enqueueVoiceMessage]），
     * 再按提交顺序朗读拿到的回复文本。
     */
    val voiceSession = VoiceSessionController(
        sessionScope = viewModelScope,
        stringProvider = { context.getString(it) },
        enqueueMessage = { text -> chatService.enqueueVoiceMessage(_conversationId, text) },
    )

    fun removeQueuedMessage(id: Uuid) = chatService.removeQueuedMessage(_conversationId, id)

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)

    fun finishEditQueuedMessage(id: Uuid, parts: List<UIMessagePart>?) =
        chatService.finishEditQueuedMessage(_conversationId, id, parts)

    fun resumeMessageQueue() = chatService.resumeMessageQueue(_conversationId)

    val sessionTotals: StateFlow<TokenBudgetTracker.Totals> =
        conversation
            .distinctUntilChanged { old, new ->
                old.messageNodes === new.messageNodes ||
                    (
                        old.messageNodes.size == new.messageNodes.size &&
                            old.messageNodes.indices.all { i ->
                                val a = old.messageNodes[i].currentMessage
                                val b = new.messageNodes[i].currentMessage
                                a.usage == b.usage && a.lastUsage == b.lastUsage && a.stepCount == b.stepCount
                            }
                        )
            }
            .map { TokenBudgetTracker.aggregate(it) }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, TokenBudgetTracker.aggregate(conversation.value))

    /**
     * 会话**累计**用量：由「每次请求上报」事件驱动累加（见 `LifetimeUsage`），这里只读取并收敛显示。
     * 读出时把命中量收敛到输入量，保证「命中 ≤ 输入」（历史脏记录也不会显示 >100%）。
     */
    val lifetimeTotals: StateFlow<LifetimeUsage?> =
        settingsStore
            .convLifetimeUsageFlow(_conversationId.toString())
            .map { usage ->
                usage?.copy(cachedTokens = usage.cachedTokens.coerceAtMost(usage.inputTokens))
            }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部

    // 聊天输入状态 - 保存在 ViewModel 中避免 TransactionTooLargeException
    val inputState = ChatInputState()

    // 草稿恢复完成前不保存，否则空输入框会覆盖掉磁盘上的草稿；值为是否恢复出了草稿
    private val draftRestored = CompletableDeferred<Boolean>()
    private var savedDraft = ChatDraft()
    private var incomingContentHandled = false

    // 自动任务调度 Job
    private var autoTaskJob: Job? = null
    private val _autoTaskActive = kotlinx.coroutines.flow.MutableStateFlow(false)
    val autoTaskActive: kotlinx.coroutines.flow.StateFlow<Boolean> = _autoTaskActive.asStateFlow()

    /** 用户最近活跃时间（用户发送消息时更新），自动任务活跃监测用 */
    private var userActivityAtMs = 0L

    private companion object {
        /** 活跃监测窗口：此时间段内有用户操作（或正在生成回复）视为活跃，跳过自动触发 */
        const val USER_ACTIVE_SKIP_MS = 60_000L
    }

    // 异步任务 (从ChatService获取，响应式)
    val conversationJob: StateFlow<Job?> =
        chatService
            .getGenerationJobStateFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    /** 已点停止、任务收尾中：UI 生成态立即停转，不等 job 完成。 */
    val stopping: StateFlow<Boolean> = chatService.getStoppingFlow(_conversationId)

    val conversationJobs =
        chatService
            .getConversationJobs()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        // 添加对话引用
        chatService.addConversationReference(_conversationId)

        // 初始化对话，之后恢复并持续保存输入草稿
        launchDraftSync()

        // 记住对话ID, 方便下次启动恢复
        if (!isTemporarySession) {
            context.writeStringPreference("lastConversationId", _conversationId.toString())
        }


    }

    override fun onCleared() {
        voiceSession.stop()
        flushDraft()
        super.onCleared()
        cancelAutoTask()
        // 移除对话引用
        chatService.removeConversationReference(_conversationId)
    }

    @OptIn(FlowPreview::class)
    private fun launchDraftSync() = viewModelScope.launch {
        chatService.initializeConversation(_conversationId, requestedAssistantId?.let { Uuid.parseOrNull(it) }, isTemporary = isTemporarySession)
        draftRestored.complete(restoreDraft())
        launch {
            chatService.conversationDeletedFlow.collect { id ->
                if (id != _conversationId) return@collect
                // 草稿文件和附件已经随会话删掉了，这里只清内存
                savedDraft = ChatDraft()
                inputState.clearInput()
            }
        }
        snapshotFlow { inputState.toDraft() }
            .debounce(DRAFT_SAVE_DEBOUNCE_MS)
            .collect { saveDraft(it) }
    }

    /** 返回是否恢复出了草稿 */
    private suspend fun restoreDraft(): Boolean {
        if (isTemporarySession) return false
        val draft = draftStore.load(_conversationId) ?: return false
        if (!inputState.isEmpty() || inputState.isEditing()) return false
        val editingId = draft.editingMessageId
        // 被编辑的消息不在了或者内容已经变了（比如在网页端改过），按原内容合并会覆盖掉新内容
        val editingStale = editingId != null && conversation.value.getMessageNodeByMessageId(editingId)
            ?.messages?.firstOrNull { it.id == editingId }?.parts != draft.editingParts
        inputState.restoreDraft(if (editingStale) draft.withoutEditing() else draft)
        savedDraft = draft
        return true
    }

    private suspend fun saveDraft(draft: ChatDraft) {
        if (isTemporarySession) return
        if (draft == savedDraft) return
        draftStore.save(_conversationId, draft)
        savedDraft = draft
    }

    /**
     * 分享/快捷方式带进来的文字和文件。每个 VM 只处理一次，避免旋转屏幕时重复填入；
     * 已经恢复出草稿时以草稿为准：进程被杀后重建页面，路由参数还在，但用户在草稿里可能已经改过了。
     */
    fun applyIncomingContent(files: List<Uri>, text: String?) {
        if (incomingContentHandled) return
        incomingContentHandled = true
        if (files.isEmpty() && text.isNullOrEmpty()) return
        viewModelScope.launch {
            if (draftRestored.await()) return@launch
            if (files.isNotEmpty()) {
                val (parts, notice) = withContext(Dispatchers.IO) { createIncomingParts(files) }
                notice?.let { incomingFilesNotice = it }
                inputState.messageContent = parts
            }
            if (!text.isNullOrEmpty()) inputState.setMessageText(text)
        }
    }

    /** 一次性通知：分享带进来的附件有复制失败 / 类型不支持（由 ChatPage 消费后清空） */
    var incomingFilesNotice by mutableStateOf<IncomingFilesNotice?>(null)
        private set

    fun consumeIncomingFilesNotice() {
        incomingFilesNotice = null
    }

    /**
     * 分享带进来的附件：先落盘，再按成功顺序组装部件。
     *
     * 成功列表与原列表按顺序对齐取 mime/文件名——复制失败会让成功列表变短，
     * 按原列表下标取会把后一个附件判成前一个的类型。复制失败与类型不支持的
     * 文件名随通知返回，由 ChatPage 向用户提示，不许静默丢掉。
     */
    private fun createTemporaryIncomingParts(files: List<Uri>): Pair<List<UIMessagePart>, IncomingFilesNotice?> {
        val savedUris = mutableListOf<Uri>()
        val failedUris = mutableListOf<Uri>()
        files.forEach { uri ->
            val displayName = filesManager.getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
            val staged = me.rerere.rikkahub.data.repository.TemporaryChatAttachmentStore.copyIntoTemporaryDir(
                context = context,
                conversationId = _conversationId,
                sourceUri = uri,
                fileName = displayName,
            )
            if (staged != null) savedUris.add(android.net.Uri.fromFile(staged)) else failedUris.add(uri)
        }
        val failedNames = failedUris.map { filesManager.getFileNameFromUri(it) ?: it.lastPathSegment ?: "file" }
        val failedSet = failedUris.toSet()
        val successfulSources = files.filter { it !in failedSet }
        val attachments = savedUris.mapIndexed { index, local ->
            val source = successfulSources.getOrNull(index)
            IncomingAttachment(
                localUrl = local.toString(),
                mimeType = source?.let { filesManager.getFileMimeType(it) },
                displayName = source?.let { filesManager.getFileNameFromUri(it) } ?: local.lastPathSegment ?: "file",
            )
        }
        val mapped = buildIncomingParts(attachments)
        mapped.unsupportedUrls.forEach { url -> url.toUri().path?.let { java.io.File(it).delete() } }
        val notice = if (failedNames.isNotEmpty() || mapped.unsupportedNames.isNotEmpty()) {
            IncomingFilesNotice(failedNames = failedNames, unsupportedNames = mapped.unsupportedNames)
        } else null
        return mapped.parts to notice
    }

    private fun createIncomingParts(files: List<Uri>): Pair<List<UIMessagePart>, IncomingFilesNotice?> {
        if (isTemporarySession) return createTemporaryIncomingParts(files)
        val result = filesManager.createChatFilesByContentsWithResult(files)
        val failedNames = result.failed.map { filesManager.getFileNameFromUri(it) ?: it.lastPathSegment ?: "file" }
        val failedSet = result.failed.toSet()
        val successfulSources = files.filter { it !in failedSet }
        val attachments = result.saved.mapIndexed { index, local ->
            val source = successfulSources.getOrNull(index)
            IncomingAttachment(
                localUrl = local.toString(),
                mimeType = source?.let { filesManager.getFileMimeType(it) },
                displayName = source?.let { filesManager.getFileNameFromUri(it) }
                    ?: local.lastPathSegment ?: "file",
            )
        }
        val mapped = buildIncomingParts(attachments)
        // 类型不支持的附件已经复制进 upload 目录并登记，但不会被任何消息引用：立即删掉本地副本
        if (mapped.unsupportedUrls.isNotEmpty()) {
            filesManager.deleteChatFiles(mapped.unsupportedUrls.map { it.toUri() })
        }
        val notice =
            if (failedNames.isNotEmpty() || mapped.unsupportedNames.isNotEmpty()) {
                IncomingFilesNotice(failedNames = failedNames, unsupportedNames = mapped.unsupportedNames)
            } else {
                null
            }
        return mapped.parts to notice
    }

    // viewModelScope 已经取消，防抖中还没写盘的改动放到 appScope 里写
    private fun flushDraft() {
        if (!draftRestored.isCompleted) return
        val draft = inputState.toDraft()
        appScope.launch {
            // 没落库的新会话只有“启动时打开上次的会话”才回得去
            val reachable = chatService.isConversationPersisted(_conversationId) ||
                (
                    !context.readBooleanPreference("create_new_conversation_on_start", true) &&
                        context.readStringPreference("lastConversationId") == _conversationId.toString()
                    )
            if (reachable) {
                saveDraft(draft)
            } else {
                // 没落库的新会话离开后就找不回来了，草稿和它的附件一起清掉
                draftStore.discard(_conversationId, draft)
            }
        }
    }

    // 用户设置
    val settings: StateFlow<Settings> = settingsStore.settingsFlow

    // 网络搜索(每个助手独立)
    // 网络搜索(每个助手独立)：读会话所属助手，和开关写入侧同一口径
    val enableWebSearch =
        combine(settingsStore.settingsFlow, conversation) { current, conv ->
            webSearchEnabledFor(current, conv)
        }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            webSearchEnabledFor(settingsStore.settingsFlow.value, conversation.value),
        )

    // 当前模型
    val currentChatModel =
        settings
            .map { settings ->
                settings.getCurrentChatModel()
            }.stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                settingsStore.settingsFlow.value.getCurrentChatModel(),
            )

    // 错误状态（仅展示当前会话与全局错误，避免旧会话错误卡片串页到新建/其他对话）
    val errors: StateFlow<List<ChatError>> =
        chatService.errors
            .map { it.forConversation(_conversationId) }
            .stateIn(
                viewModelScope,
                SharingStarted.Eagerly,
                chatService.errors.value.forConversation(_conversationId),
            )

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun clearAllErrors() = chatService.clearErrorsForConversation(_conversationId)

    // 生成完成
    val generationDoneFlow: SharedFlow<Uuid> = chatService.generationDoneFlow

    // MCP管理器
    val mcpManager = chatService.mcpManager

    // 更新设置
    fun updateSettings(transform: (Settings) -> Settings): Job =
        viewModelScope.launch {
            settingsStore.update { current ->
                val updated = transform(current)
                // Check deletion against the same latest value used for this update.
                checkUserAvatarDelete(current, updated)
                updated
            }
        }

    // 检查用户头像删除
    private fun checkUserAvatarDelete(
        oldSettings: Settings,
        newSettings: Settings,
    ) {
        val oldAvatar = oldSettings.displaySetting.userAvatar
        val newAvatar = newSettings.displaySetting.userAvatar

        if (oldAvatar is Avatar.Image && oldAvatar != newAvatar) {
            filesManager.deleteChatFiles(listOf(oldAvatar.url.toUri()))
        }
    }

    /** 只改当前会话的模型：不写助手，其它会话不受影响（null = 跟随助手默认）。 */
    fun setChatModel(
        conversationId: Uuid,
        model: Model,
    ) = overrideConversationModel(conversationId, model.id)

    /** 清除会话级模型 → 该会话重新跟随所属助手的默认模型。 */
    fun clearChatModel(conversationId: Uuid) = overrideConversationModel(conversationId, null)

    private fun overrideConversationModel(conversationId: Uuid, modelId: Uuid?) {
        viewModelScope.launch {
            // 新会话在发出第一条消息前还没落库（ChatService.getOrCreateSession 只建内存态），
            // 此时 getConversationById 返回 null —— 改取内存快照，否则这次切换会被静默丢弃
            // 当前会话走 ChatService（内存态一致），其它会话直接落库
            if (conversationId == _conversationId) {
                saveCurrentConversationWith { it.copy(chatModelId = modelId) }
            } else {
                val conversationFull =
                    conversationRepo.getConversationById(conversationId)
                        ?: chatService.getConversationFlow(conversationId).value
                conversationRepo.updateConversation(conversationFull.copy(chatModelId = modelId))
            }
        }
    }

    /**
     * 改当前会话的元数据并落库：在内存态上改，再保存内存里的最新会话。
     *
     * 不能拿库副本改完再 saveConversation：生成中内存领先库（流式落盘有间隔），
     * 用库副本覆盖内存会让 checkFilesDelete 把内存里还没落库的附件（如工具刚产出的图片）当成被删而物理删除。
     * 内存为空（会话尚未从库加载，或新会话）时没有未落库附件，这时以库副本为底，
     * 否则 saveConversation 的“空快照不覆盖非空库”保护会把这次修改拦掉。
     *
     * @return false 表示内存为空且库里也没有该会话（调用方按需放弃）
     */
    private suspend fun saveCurrentConversationWith(
        requirePersisted: Boolean = false,
        update: (Conversation) -> Conversation,
    ): Boolean {
        if (conversation.value.messageNodes.isEmpty()) {
            val stored = conversationRepo.getConversationById(_conversationId)
            if (stored == null && requirePersisted) return false
            val base = stored ?: conversation.value
            chatService.saveConversation(_conversationId, update(base))
        } else {
            chatService.updateConversationState(_conversationId, update)
            chatService.saveConversation(_conversationId, conversation.value)
        }
        return true
    }

    // Update checker
    val updateState = updateChecker.updateState

    /**
     * 处理消息发送
     *
     * @param content 消息内容
     * @param answer 是否触发消息生成，如果为false，则仅添加消息到消息列表中
     */
    fun handleMessageSend(
        content: List<UIMessagePart>,
        answer: Boolean = true,
        fromAutoTask: Boolean = false,
    ) {
        if (content.isEmptyInputMessage()) return

        // 用户主动发送消息 → 更新活跃时间（自动任务触发不算用户活跃）
        if (!fromAutoTask) {
            userActivityAtMs = System.currentTimeMillis()
        }

        // 自动压缩检查：开关开启时，达到触发点（当前模式阈值）即弹窗询问
        if (answer) {
            val s = settings.value
            if (s.autoCompressEnabled) {
                viewModelScope.launch(Dispatchers.Default) { maybeAutoCompress(s) }
            }
        }

        chatService.sendMessage(_conversationId, content, answer, ConversationOrigin.APP)
    }

    /**
     * 会话级自动压缩触发点（绝对 token 数），null 表示尚未初始化（首次检查时懒初始化）。
     * 触发后由用户决定：确认压缩 → 回到阈值；取消 → 延后到「当前累计值 + 阈值」。
     */
    var autoCompressNextTriggerAt by mutableStateOf<Long?>(null)

    /** 自动压缩触发确认弹窗：达到触发点时置 true，由 ChatPage 弹出「是否确认压缩？」 */
    var pendingAutoCompressConfirm by mutableStateOf(false)

    /** 百分比模式基准未设置时沿用的默认 context 估算（按 512K 估算） */
    private val defaultAutoCompressBase: Long = 512 * 1024

    /** 当前模式的触发阈值（绝对 token 数）：模式A = 基准×百分比/100，模式B = token 消耗上限 */
    private fun autoCompressTriggerPoint(s: Settings): Long =
        when (s.autoCompressMode) {
            1 -> {
                s.autoCompressTokenLimit
            }

            else -> {
                val base = if (s.autoCompressTokenBase > 0) s.autoCompressTokenBase else defaultAutoCompressBase
                base * s.autoCompressThreshold.coerceIn(50, 95) / 100
            }
        }

    /** 当前模式的累计检测值：模式A = ContextBudgetPlanner 精确估算（usage 优先 + ASCII 3:1/中文 1:1 + 媒体/工具计入），模式B = 会话累计 totalTokens */
    private fun autoCompressCurrentValue(): Long =
        when (settings.value.autoCompressMode) {
            1 -> {
                sessionTotals.value.totalTokens
            }

            else -> {
                ContextBudgetPlanner
                    .estimateContextTokens(
                        messages = conversation.value.currentMessages,
                        documentInlineCapChars =
                            settings.value.displaySetting.attachmentInlineThreshold,
                    )
                    .toLong()
            }
        }

    /**
     * 自动压缩检查：当前检测值超过会话级触发点（nextTriggerAt）时，
     * 不直接压缩，而是置 [pendingAutoCompressConfirm] 由 ChatPage 弹窗询问用户。
     * 如果当前正在生成（AI 流式回复中），则等待生成结束后再弹窗，
     * 避免确认弹窗盖在回复流上。
     */
    private suspend fun maybeAutoCompress(s: Settings) {
        // 模式B：未设置累计上限（0 = 不启用）时不触发
        if (s.autoCompressMode == 1 && s.autoCompressTokenLimit <= 0) return
        // 首次检查：触发点 = 当前模式阈值
        if (autoCompressNextTriggerAt == null) {
            autoCompressNextTriggerAt = autoCompressTriggerPoint(s)
        }
        val current = autoCompressCurrentValue()
        if (current > autoCompressNextTriggerAt!!) {
            // 生成中不弹窗，延后到生成结束再弹（最多等 5 分钟防死锁）
            withTimeoutOrNull(300_000L) {
                conversationJob.first { it == null || !it.isActive }
            }
            pendingAutoCompressConfirm = true
        }
    }

    /** 确认压缩：压缩对话，累计随上下文归零（聚合值自然回落），触发点回到阈值 */
    fun confirmAutoCompress() {
        pendingAutoCompressConfirm = false
        viewModelScope.launch {
            val totalMessages = conversation.value.currentMessages.size
            if (totalMessages == 0) {
                // 空对话无事可压：直接回落触发点，不发起必定失败的压缩。
                autoCompressNextTriggerAt = autoCompressTriggerPoint(settings.value)
                return@launch
            }
            chatService
                .compressConversation(
                    _conversationId,
                    conversation.value,
                    additionalPrompt = "",
                    targetTokens = 2000,
                    // 硬编码 32 在短对话上必抛错（keepRecent > total）：钳制到 total - 1。
                    keepRecentMessages = effectiveKeepRecent(totalMessages, 32),
                ).onSuccess {
                    // 压缩会重写历史，缓存前缀必然失效，提示用户下一条消息缓存将重置
                    compressCacheResetNotice = true
                }.onFailure {
                    chatService.addError(
                        it,
                        conversationId = _conversationId,
                        title = context.getString(R.string.error_title_compress_conversation),
                        autoDismiss = false,
                    )
                }
            autoCompressNextTriggerAt = autoCompressTriggerPoint(settings.value)
        }
    }

    /** 一次性通知：压缩完成 → 缓存前缀已重置（由 ChatPage 消费后清空） */
    var compressCacheResetNotice by mutableStateOf(false)
        private set

    fun consumeCompressCacheResetNotice() {
        compressCacheResetNotice = false
    }

    /** 取消压缩：延后触发点 = 当前累计值 + 阈值（累计统计不清零） */
    fun cancelAutoCompress() {
        autoCompressNextTriggerAt = autoCompressCurrentValue() + autoCompressTriggerPoint(settings.value)
        pendingAutoCompressConfirm = false
    }

    /** 用户重设阈值/模式：触发点 = 当前累计值 + 新阈值 */
    fun resetAutoCompressTriggerPoint(newSettings: Settings) {
        autoCompressNextTriggerAt = autoCompressCurrentValue() + autoCompressTriggerPoint(newSettings)
    }

    fun handleMessageEdit(
        parts: List<UIMessagePart>,
        messageId: Uuid,
    ) {
        if (parts.isEmptyInputMessage()) return

        viewModelScope.launch {
            chatService.editMessage(_conversationId, messageId, parts)
        }
    }

    // 正在进行的手动压缩；弹窗确认后即关闭，靠它拒绝重复发起
    private var compressJob: Job? = null

    /**
     * 手动压缩上下文：后台进行，不等待结果。
     *
     * 确认后弹窗直接关闭，压缩在 ViewModel 作用域里跑完：成功时用
     * [compressCacheResetNotice] 提示缓存前缀已重置，失败记到该对话的错误里。
     * 生成中发起会与流式写入互相覆盖，先报“需先停下生成”并不发起压缩。
     */
    fun handleCompressContext(
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int,
    ) {
        // 上一次压缩还在跑（聊天页显示“压缩中”加载行）：不再发起第二次，否则后一次必在
        // requireConversationUnchanged 处失败
        if (compressJob?.isActive == true) return
        if (conversationJob.value != null) {
            chatService.addError(
                IllegalStateException(context.getString(R.string.chat_page_compress_blocked_generating)),
                conversationId = _conversationId,
                title = context.getString(R.string.error_title_compress_conversation),
            )
            return
        }
        compressJob = viewModelScope.launch {
            chatService.compressConversation(
                _conversationId,
                conversation.value,
                additionalPrompt,
                targetTokens,
                keepRecentMessages,
            ).onSuccess {
                // 压缩会重写历史，缓存前缀必然失效，提示用户下一条消息缓存将重置
                compressCacheResetNotice = true
            }.onFailure {
                chatService.addError(
                    it,
                    conversationId = _conversationId,
                    title = context.getString(R.string.error_title_compress_conversation),
                    autoDismiss = false,
                )
            }
        }
    }

    suspend fun forkMessage(messageId: Uuid, fromLastCheckpoint: Boolean): Conversation =
        chatService.forkConversationAtMessage(_conversationId, messageId, fromLastCheckpoint)

    fun deleteMessage(message: UIMessage) {
        viewModelScope.launch {
            chatService.deleteMessage(_conversationId, message)
        }
    }

    fun showDeleteBlockedWhileGeneratingError() {
        chatService.addError(
            error = IllegalStateException(context.getString(R.string.chat_stop_generation_before_delete)),
            conversationId = _conversationId,
            title = context.getString(R.string.error_title_operation),
        )
    }

    fun regenerateAtMessage(
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
    ) {
        chatService.regenerateAtMessage(_conversationId, message, regenerateAssistantMsg, ConversationOrigin.APP)
    }

    /**
     * 错误卡片「重试」：只处理属于当前会话的错误——跨会话的错误卡片（后台其他
     * 会话的生成失败）不静默重发别的会话。重试触发后关闭该错误卡片；新的生成
     * 失败时会在原地产生新的错误卡片。
     */
    fun retryError(error: ChatError) {
        val conversationId = error.conversationId ?: return
        if (conversationId != _conversationId) return
        chatService.retryLastGeneration(conversationId, ConversationOrigin.APP)
        dismissError(error.id)
    }

    fun handleToolApproval(
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        scope: me.rerere.rikkahub.service.ChatService.ApprovalScope =
            me.rerere.rikkahub.service.ChatService.ApprovalScope.Once,
        toolName: String? = null,
    ) {
        chatService.handleToolApproval(
            conversationId = _conversationId,
            toolCallId = toolCallId,
            approved = approved,
            reason = reason,
            scope = scope,
            toolName = toolName,
        )
    }

    fun handleToolAnswer(
        toolCallId: String,
        answer: String,
    ) {
        chatService.handleToolApproval(_conversationId, toolCallId, approved = true, answer = answer)
    }

    fun stopGeneration() {
        viewModelScope.launch {
            chatService.stopGeneration(_conversationId)
        }
    }

    fun clearConversationContext(): Job = viewModelScope.launch {
        try {
            withContext(NonCancellable) {
                // Compression also writes a replacement snapshot and archive. Finish/cancel
                // the manual request before invoking the service's serialized clear operation.
                compressJob?.cancelAndJoin()
                pendingAutoCompressConfirm = false
                chatService.clearConversationContext(_conversationId)
            }
            inputState.clearInput()
            savedDraft = ChatDraft()
            autoCompressNextTriggerAt = autoCompressTriggerPoint(settings.value)
            compressCacheResetNotice = false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            chatService.addError(
                e,
                conversationId = _conversationId,
                title = context.getString(R.string.error_title_operation),
            )
        }
    }

    fun retryLastGeneration() {
        chatService.retryLastGeneration(_conversationId, ConversationOrigin.APP)
    }


    fun saveConversationAsync() {
        viewModelScope.launch {
            chatService.saveConversation(_conversationId, conversation.value)
        }
    }

    fun updateTitle(title: String) {
        viewModelScope.launch {
            val updatedConversation = conversation.value.copy(title = title)
            chatService.saveConversation(_conversationId, updatedConversation)
        }
    }

    suspend fun archiveConversation(conversation: Conversation) {
        chatService.setConversationArchived(conversation.id, isArchived = true)
    }

    fun discardTemporaryConversation() {
        appScope.launch {
            chatService.discardTemporaryConversation(_conversationId)
        }
    }

    fun deleteConversation(conversation: Conversation): Job =
        viewModelScope.launch {
            // 经 ChatService：先停生成/丢会话态再删库，避免流回调把会话写回（「删了又出现」）
            chatService.deleteConversation(conversation.id)
        }

    fun updatePinnedStatus(conversation: Conversation) {
        viewModelScope.launch {
            conversationRepo.togglePinStatus(conversation.id)
        }
    }

    fun moveConversationToAssistant(
        conversation: Conversation,
        targetAssistantId: Uuid,
    ) {
        viewModelScope.launch {
            // Folders are per-assistant groupings; after switching assistant the old folder is
            // not visible under the new one, so clear the assignment to avoid losing the chat.
            val move: (Conversation) -> Conversation = {
                it.copy(
                    assistantId = targetAssistantId,
                    folderId = null,
                )
            }
            // 非当前会话照旧读库副本；当前会话在内存态上改（见 saveCurrentConversationWith）
            val conversationFull =
                if (conversation.id == _conversationId) {
                    null
                } else {
                    conversationRepo.getConversationById(conversation.id) ?: return@launch
                }
            // Drop any "Allow for this chat" grants the user gave the previous assistant.
            // The grants apply to a tool surface the new assistant may use very differently
            // (different prompt, different tool list), and the user authorised them under
            // the old persona's behaviour, not this one's. Persistent "Always Allow" grants
            // stay (they were granted globally) but ChatScope is reset.
            me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
                .clearChat(conversation.id)
            if (conversationFull == null) {
                // 原逻辑：库里没有该会话就不移动；内存已有内容时则以内存为准
                if (!saveCurrentConversationWith(requirePersisted = true, update = move)) return@launch
                settingsStore.updateAssistant(targetAssistantId)
            } else {
                // 非当前会话走单列更新并同步活跃内存态，避免整对象旧快照覆盖并发写入。
                chatService.moveConversationToAssistant(conversation.id, targetAssistantId)
            }
        }
    }

    fun translateMessage(
        message: UIMessage,
        targetLanguage: Locale,
    ) {
        chatService.translateMessage(_conversationId, message, targetLanguage)
    }

    fun generateTitle(
        conversation: Conversation,
        force: Boolean = false,
    ) {
        viewModelScope.launch {
            val conversationFull = conversationRepo.getConversationById(conversation.id) ?: return@launch
            chatService.generateTitle(_conversationId, conversationFull, force)
        }
    }

    fun generateSuggestion(conversation: Conversation) {
        viewModelScope.launch {
            chatService.generateSuggestion(_conversationId, conversation)
        }
    }

    fun clearTranslationField(messageId: Uuid) {
        chatService.clearTranslationField(_conversationId, messageId)
    }

    fun updateConversation(newConversation: Conversation) {
        chatService.updateConversationState(_conversationId) {
            newConversation
        }
    }

    /** 新会话尚未落库且无消息时，同步抽屉当前选中的文件夹。 */
    fun updateDraftFolder(folderId: Uuid?) {
        viewModelScope.launch {
            if (conversation.value.messageNodes.isEmpty() && !conversationRepo.existsConversationById(_conversationId)) {
                chatService.updateConversationState(_conversationId) { current ->
                    if (current.messageNodes.isEmpty()) current.copy(folderId = folderId) else current
                }
            }
        }
    }

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            val currentlyFavorited = favoriteRepository.isNodeFavorited(_conversationId, node.id)
            if (currentlyFavorited) {
                favoriteRepository.removeNodeFavorite(_conversationId, node.id)
            } else {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = conversation.value.title,
                        nodeId = node.id,
                        node = node,
                    ),
                )
            }

            chatService.updateConversationState(_conversationId) { currentConversation ->
                currentConversation.copy(
                    messageNodes =
                        currentConversation.messageNodes.map { existingNode ->
                            if (existingNode.id == node.id) {
                                existingNode.copy(isFavorite = !currentlyFavorited)
                            } else {
                                existingNode
                            }
                        },
                )
            }
        }
    }

    /**
     * 调度自动任务：触发模式可多选组合。
     *  - 空闲触发（[AutoTaskConfig.modeIdle]）：会话空闲 [AutoTaskConfig.intervalSeconds] 秒后到点触发
     *  - 每日定时（[AutoTaskConfig.modeDaily]）：在 [AutoTaskConfig.dailyTimes] 每个 HH:mm 时间点触发
     *  - 任务列表（[AutoTaskConfig.useTaskList]）：每次触发按序推进任务列表，列表跑完自动停止
     * 执行内容：固定消息（[AutoTaskConfig.useFixedMessage]）与任务列表可同时勾选，每次触发发送组合内容。
     * 次数：0 = 无限，默认 100，上限 100；任务列表跑完或到达次数即自动停止。
     * 活跃监测：会话正在生成回复，或用户 60 秒内有操作时，跳过本次触发。
     */
    fun scheduleAutoTask(config: AutoTaskConfig) {
        me.rerere.rikkahub.data.log.AppLog.d("AutoTask", "调度: idle=${config.modeIdle} daily=${config.modeDaily} taskList=${config.useTaskList} fixed=${config.useFixedMessage} count=${config.triggerCount} interval=${config.intervalSeconds} times=${config.dailyTimes} tasks=${config.tasks.size}")
        cancelAutoTask()

        val hasTriggerMode = config.modeIdle || config.modeDaily || config.useTaskList
        val hasExecContent = config.useFixedMessage || config.useTaskList
        val valid = hasTriggerMode && hasExecContent && (!config.useTaskList || config.tasks.isNotEmpty())
        if (!valid) {
            _autoTaskActive.value = false
            return
        }

        _autoTaskActive.value = true
        autoTaskJob =
            viewModelScope.launch {
                val triggerChannel = Channel<Unit>(Channel.UNLIMITED)
                val idleJob = if (config.modeIdle) launch { idleTriggerProducer(config, triggerChannel) } else null
                val dailyJob = if (config.modeDaily) launch { dailyTriggerProducer(config, triggerChannel) } else null
                var finished = false
                try {
                    var triggered = 0
                    var taskIdx = config.taskIndex.coerceIn(0, (config.tasks.size - 1).coerceAtLeast(0))
                    var done = config.useTaskList && config.tasks.isNotEmpty() && taskIdx >= config.tasks.size
                    while (isActive && !done) {
                        triggerChannel.receive()
                        if (!isActive) break

                        // 活跃监测：会话正在生成回复，或用户 60 秒内有操作 → 跳过本次触发
                        val job = conversationJob.value
                        if (job != null && job.isActive) continue
                        if (System.currentTimeMillis() - userActivityAtMs < USER_ACTIVE_SKIP_MS) continue

                        triggered++
                        val msg = resolveAutoTaskMessage(config, taskIdx, context.resources.getString(R.string.auto_task_item_prefix_format))
                        if (config.useTaskList && config.tasks.isNotEmpty()) {
                            taskIdx++
                        }
                        me.rerere.rikkahub.data.log.AppLog.d("AutoTask", "触发 #$triggered: ${msg.take(48)}")
                        handleMessageSend(
                            listOf(UIMessagePart.Text(msg)),
                            answer = true,
                            fromAutoTask = true,
                        )
                        writeAutoTaskConfig(context, config.copy(taskIndex = taskIdx))

                        // 停止条件：任务列表跑完，或达到设定次数（0 = 无限）
                        if (config.useTaskList && config.tasks.isNotEmpty() && taskIdx >= config.tasks.size) {
                            done = true
                            finished = true
                        }
                        if (config.triggerCount > 0 && triggered >= config.triggerCount) {
                            done = true
                            finished = true
                        }
                    }
                } finally {
                    idleJob?.cancel()
                    dailyJob?.cancel()
                    // 自然跑完（任务列表到底/满次数）：保留全部配置（消息、任务列表、触发模式、
                    // 间隔时长原样落盘），仅把任务列表进度复位到 0——下次勾选从第一条重跑，不必重填。
                    // 取消路径（cancelAutoTask / onCleared）走进这里时 finished=false，什么都不写，
                    // 连任务进度都保留，重新开始可从断点续。
                    if (finished) {
                        writeAutoTaskConfig(context, config.copy(taskIndex = 0))
                    }
                    _autoTaskActive.value = false
                }
            }
    }

    /** 空闲触发生产者：会话连续空闲 intervalSeconds 秒后发送一次触发事件（随后继续监听下一轮空闲） */
    private suspend fun CoroutineScope.idleTriggerProducer(
        config: AutoTaskConfig,
        triggerChannel: Channel<Unit>,
    ) {
        val interval = config.intervalSeconds.coerceIn(MIN_AUTO_TASK_IDLE_SECONDS, MAX_AUTO_TASK_IDLE_SECONDS)
        while (isActive) {
            // 等待当前生成中的回复完成
            val job = conversationJob.value
            if (job != null && job.isActive) {
                try {
                    withTimeoutOrNull(300_000L) {
                        conversationJob.first { it == null || !it.isActive }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    me.rerere.rikkahub.data.log.AppLog.w("AutoTask", "等待生成结束失败", e)
                }
            }
            // 会话空闲计时：空闲达设定秒数后触发
            var idleSeconds = 0
            while (idleSeconds < interval && isActive) {
                delay(1_000L)
                val currentJob = conversationJob.value
                if (currentJob != null && currentJob.isActive) {
                    idleSeconds = 0
                    continue
                }
                idleSeconds++
            }
            if (!isActive) break
            triggerChannel.send(Unit)
        }
    }

    /** 每日定时生产者：在每个 HH:mm 时间点发送一次触发事件（跨天循环） */
    private suspend fun CoroutineScope.dailyTriggerProducer(
        config: AutoTaskConfig,
        triggerChannel: Channel<Unit>,
    ) {
        val times = config.dailyTimes.mapNotNull { parseDailyTimeMinutes(it) }.distinct().sorted()
        if (times.isEmpty()) return
        while (isActive) {
            val delayMs = nextDailyTriggerDelayMs(times, System.currentTimeMillis())
            if (delayMs > 0) delay(delayMs)
            if (isActive) triggerChannel.send(Unit)
        }
    }

    /** 解析 HH:mm → 当天第几分钟；格式非法返回 null */
    private fun parseDailyTimeMinutes(hhmm: String): Int? {
        val parts = hhmm.split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    /** 距下一个 HH:mm 触发点的延迟毫秒数：今天未到 → 今天；已过 → 明天 */
    private fun nextDailyTriggerDelayMs(
        timesMinutes: List<Int>,
        nowMs: Long,
    ): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = nowMs
        val nowMinutesOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val nowMsOfDay = nowMinutesOfDay * 60_000L + cal.get(Calendar.SECOND) * 1000L + cal.get(Calendar.MILLISECOND)
        val dayMs = 24 * 60 * 60 * 1000L
        val todayTriggerMs = timesMinutes.map { it * 60_000L }.firstOrNull { it > nowMsOfDay }
        val nextMs = todayTriggerMs ?: (timesMinutes.first() * 60_000L + dayMs)
        return nextMs - nowMsOfDay
    }

    /**
     * 取消当前调度的自动任务。
     */
    fun cancelAutoTask() {
        autoTaskJob?.cancel()
        autoTaskJob = null
        _autoTaskActive.value = false
    }
}

/** Packs a conversation id and optional requested assistant id into one DI key. */
internal fun chatVmKey(
    conversationId: String,
    assistantId: String?,
    temporary: Boolean = false,
): String = when {
    temporary -> "$conversationId|${assistantId.orEmpty()}|temp"
    assistantId == null -> conversationId
    else -> "$conversationId|$assistantId"
}
