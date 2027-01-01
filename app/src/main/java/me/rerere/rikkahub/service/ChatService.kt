
package me.rerere.rikkahub.service

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.FailureKind
import me.rerere.rikkahub.data.ai.classifyFailureKind
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.LocalTools
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.MediaSourceNormalizeTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.ToolPairingRepairTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.files.ChatDraftStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

/**
 * 生成过程中把内存快照写入数据库的最小间隔（毫秒）。
 *
 * 生成期间文本/推理/工具增量只在内存累积（[updateConversation] 不落盘），进程若在生成
 * 中途被系统回收（内存压力下 LMK 的常见行为），这一轮已生成的内容会整体丢失。
 * 按此间隔落盘后，最多只丢最后一个间隔内的增量。
 */
internal const val STREAM_PERSIST_INTERVAL_MS = 8_000L

/**
 * 流式界面提交节流：数据块到达频率远高于屏幕刷新率，逐块提交会让消息列表反复重组造成卡顿。
 * 内存态按此间隔提交；每个数据块携带全量快照，跳过的中间块由下一次提交自然补上，
 * 生成结束与兜底路径仍会提交最终状态。
 */
internal const val STREAM_UI_INTERVAL_MS = 32L

/**
 * 进度通知的更新节流：更新通知要走系统跨进程调用并重绘通知栏，逐块更新在长回复下既拖慢
 * 通知栏，也容易被系统合并丢弃而停在旧内容上。按此间隔更新，内容足够接近最新。
 */
internal const val STREAM_NOTIFICATION_INTERVAL_MS = 1_000L

// 审批续跑时等待前一个生成任务结束的上限（不取消前一个，避免打断其审批写入）。
internal const val PREV_JOB_JOIN_TIMEOUT_MS = 10_000L

internal fun backgroundTextGenerationParams(
    model: Model,
    conversationId: Uuid,
    reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
): TextGenerationParams =
    TextGenerationParams(
        model = model,
        reasoningLevel = reasoningLevel,
        customHeaders = model.customHeaders,
        customBody = model.customBodies,
        sessionId = conversationId.toString(),
    )

private val forkTitleSuffixRegex = Regex("""\((\d+)\)$""")

internal fun forkConversationTitle(sourceTitle: String, existingTitles: Set<String>): String {
    val suffix = forkTitleSuffixRegex.find(sourceTitle)
    val baseTitle = suffix?.let { sourceTitle.removeRange(it.range) } ?: sourceTitle
    val start = suffix?.groupValues?.get(1)?.toIntOrNull()?.let { it + 1 } ?: 1
    return generateSequence(start) { it + 1 }.map { "$baseTitle($it)" }.first { it !in existingTitles }
}

/**
 * 会话落库记录（[ChatService.isConversationPersisted] 的依据）。
 *
 * 只记「库里有没有这一行」，不复用 ConversationSession.isInitialized：
 * 新建会话初始化时也会被 markInitialized()，拿它判断永远返回 true，
 * 没发消息就离开的新会话草稿清不掉。
 */
internal class PersistedConversationTracker {
    private val ids: MutableSet<Uuid> = java.util.Collections.synchronizedSet(mutableSetOf())

    fun markPersisted(id: Uuid) {
        ids.add(id)
    }

    fun markNotPersisted(id: Uuid) {
        ids.remove(id)
    }

    fun isPersisted(id: Uuid): Boolean = ids.contains(id)
}

/**
 * 发送准入判定（纯函数）：未水合先入队等初始化，生成中/待审批入队，空闲直发。
 * 判定与入队/setJob 必须在同一把会话发送锁内完成，见 ChatService 的锁序说明。
 */
internal enum class SendAdmission { QUEUE_FOR_HYDRATION, QUEUE_BUSY, SEND_NOW }

internal fun decideSendAdmission(
    isInitialized: Boolean,
    isGenerating: Boolean,
    hasPendingTools: Boolean,
): SendAdmission = when {
    !isInitialized -> SendAdmission.QUEUE_FOR_HYDRATION
    shouldQueueChatMessage(isGenerating = isGenerating, hasPendingTools = hasPendingTools) ->
        SendAdmission.QUEUE_BUSY
    else -> SendAdmission.SEND_NOW
}

/** 等待并发的首次水合/初始化释放会话初始化门。 */
internal suspend fun awaitConversationInitialization(session: ConversationSession) {
    session.initMutex.withLock { }
}

/**
 * 进程被强杀后周期落盘里可能留有 finishedAt 为空的思考块。加载无活跃生成任务的
 * 会话时补齐结束时间，避免聊天页把已中断的思考块当成仍在思考持续刷新计时。
 */
internal fun closeOrphanedReasoningParts(conversation: Conversation): Conversation {
    val closedAtFloor = kotlin.time.Instant.fromEpochMilliseconds(conversation.updateAt.toEpochMilli())
    var changed = false
    val fixedNodes = conversation.messageNodes.map { node ->
        val fixedMessages = node.messages.map { message ->
            closeOrphanedReasoningInMessage(message, closedAtFloor).also { fixed ->
                if (fixed !== message) changed = true
            }
        }
        if (fixedMessages.zip(node.messages).any { (a, b) -> a !== b }) {
            node.copy(messages = fixedMessages)
        } else {
            node
        }
    }
    return if (changed) conversation.copy(messageNodes = fixedNodes) else conversation
}

private fun closeOrphanedReasoningInMessage(
    message: UIMessage,
    closedAtFloor: kotlin.time.Instant,
): UIMessage {
    var changed = false
    val fixedParts = message.parts.map { part ->
        if (part is UIMessagePart.Reasoning && part.finishedAt == null) {
            changed = true
            part.copy(finishedAt = maxOf(part.createdAt, closedAtFloor))
        } else {
            part
        }
    }
    return if (changed) message.copy(parts = fixedParts) else message
}

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
    existingTitles: Set<String> = emptySet(),
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    title = forkConversationTitle(source.title, existingTitles),
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
    /**
     * 错误分类（复用生成侧同一判据 [classifyFailureKind]），供错误卡片给出**可操作建议**；
     * 分类不到（UNKNOWN）时为 null → 保持“原文兜底”，不硬塞提示。
     */
    val kind: FailureKind? = null,
    /**
     * 是否可自动消失；要等很久才出结果的操作（压缩）设为 false，失败时用户多半没盯着屏幕。
     * 当前错误卡片一律不自动消失，此标记同时用于「每对话只留最新一条」与重新操作时清旧错误。
     */
    val autoDismiss: Boolean = true,
) {
    /** 不属于任何对话的错误在哪个对话里都显示 */
    fun isVisibleIn(id: Uuid): Boolean = conversationId == null || conversationId == id
}

enum class ChatErrorSolution {
    CheckTitleModelSettings,

    /** 模型已不可用（供应商被删/改名）：给一个直接跳到模型设置的入口。 */
    SelectModel,
}


internal val inputTransformers by lazy {
    listOf(
        // 结构修复排最前：先把历史里未执行的工具补成合法终态，再做语义类转换
        ToolPairingRepairTransformer,
        // 媒体来源规范化：content:// 读成 data URL、http(s) 图片下载后编码，失败给明确占位（见 P103/P104/P105）
        MediaSourceNormalizeTransformer,
        TimeReminderTransformer,
        PromptInjectionTransformer,
        PlaceholderTransformer,
        OcrTransformer,
        DocumentAsPromptTransformer,
    )
}

internal val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
    )
}

/** Aux-generation kind tracked by [AuxJobRegistry]. */
internal enum class AuxJobKind { TITLE, SUGGESTION }

/**
 * Tracks the in-flight title/suggestion job per (conversation, kind) so a burst of aux
 * generations can't pile up against the same local server slot and evict the main
 * conversation's cached prompt prefix. [launch] cancels-and-replaces any previous job
 * registered for the same key; [cancelAll] cancels every job for one conversation without
 * touching another conversation's. Jobs deregister themselves on completion (success,
 * failure, or cancellation) so the map never accumulates entries for finished work.
 * Extracted as a small dependency-free class so this is unit-testable without an Android
 * runtime or a constructed [ChatService].
 */
internal class AuxJobRegistry {
    private val trackedJobs = ConcurrentHashMap<Pair<Uuid, AuxJobKind>, Job>()

    fun launch(
        scope: CoroutineScope,
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job {
        val key = conversationId to kind
        trackedJobs[key]?.cancel()
        // LAZY-start + register-before-start (mirrors ConversationSession.setJob) so the
        // completion handler below can never fire before the job is in the map.
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        job.invokeOnCompletion { trackedJobs.remove(key, job) }
        trackedJobs[key] = job
        job.start()
        return job
    }

    fun cancelAll(conversationId: Uuid) {
        trackedJobs.keys
            .filter { it.first == conversationId }
            .forEach { key -> trackedJobs[key]?.cancel() }
    }

    suspend fun cancelAllAndJoin(conversationId: Uuid) {
        val jobs = trackedJobs.entries
            .filter { it.key.first == conversationId }
            .map { it.value }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
    }

    /** True while a job is registered for this key. Test-observability hook for the
     *  deregister-on-completion guarantee [launch] documents. */
    internal fun isTracked(conversationId: Uuid, kind: AuxJobKind): Boolean =
        trackedJobs.containsKey(conversationId to kind)
}

/**
 * 会话与生成的中枢：会话状态装配、消息发送与排队、生成调度、工具审批与清理。
 *
 * 本文件很长（2500+ 行）。**阅读时请按下面的段落名检索符号，不要依赖行号**（行号会随改动漂移）：
 *  - 会话与状态：[getOrCreateSession] / [ensureHydrated] / [persistSnapshotBeforeEvict] / [removeSession] / [dropSession]
 *  - 错误提示：[addError] / [dismissError] / [clearAllErrors]
 *  - 发送与排队：[sendMessage]（忙则入队）/ [sendMessageNow]（真正发起）/ [dispatchNextQueuedMessage]（本轮结束派发队首）/ [messageQueueState]
 *  - 生成装配：generate 系列 + 工具面装配（调用 [me.rerere.rikkahub.data.ai.tools.ChatToolFactory]）
 *  - 审批与停止：工具批准流程 / stopGeneration / 取消与重放安全
 *  - 引用计数与清理：[addConversationReference] / [removeConversationReference] / [launchAuxJob] / [cleanup]
 *
 * 相关文件：工具装配 `data/ai/tools/ChatToolFactory.kt`；生成循环 `data/ai/GenerationLoop.kt`。
 */
class ChatService(
    internal val context: Application,
    internal val appScope: AppScope,
    internal val appEventBus: AppEventBus,
    internal val settingsStore: SettingsStore,
    internal val conversationRepo: ConversationRepository,
    internal val memoryRepository: MemoryRepository,
    internal val generationLoop: GenerationLoop,
    internal val chatToolFactory: ChatToolFactory,
    internal val templateTransformer: TemplateTransformer,
    internal val providerManager: ProviderManager,
    internal val localTools: LocalTools,
    val mcpManager: McpManager,
    internal val filesManager: FilesManager,
    internal val skillManager: SkillManager,
    internal val toolApprovalPreferences: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences,
    internal val workspaceRepository: WorkspaceRepository,
    internal val folderRepository: FolderRepository,
    internal val compressedArchiveDao: me.rerere.rikkahub.data.db.dao.CompressedArchiveDao,
    internal val draftStore: ChatDraftStore,
) {
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    internal val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository, context.filesDir)

    // 统一会话管理
    internal val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    private val _sessionsVersion = MutableStateFlow(0L)

    // Title/suggestion aux-generation jobs, keyed per conversation - see AuxJobRegistry.
    internal val auxJobs = AuxJobRegistry()
    internal val titleFailureLock = Any()
    internal val titleFailureReportedAtMs = mutableMapOf<Uuid, Long>()

    /**
     * Per-conversation mutex serialising state-mutating operations: handleToolApproval,
     * stopGeneration, the chunk-handling save path, and explicit DB writes. Without this
     * the audit reports identified multiple write races where a fresh approval mutation
     * gets clobbered by a concurrent write from a stale snapshot. Generation chunks
     * themselves are NOT held under this mutex — only the persist boundaries.
     */
    private val sessionMutexes = ConcurrentHashMap<Uuid, Mutex>()
    private val conversationWriteMutexes = ConcurrentHashMap<Uuid, Mutex>()
    internal val clearingConversations = ConcurrentHashMap.newKeySet<Uuid>()

    /**
     * 统一锁序（同一会话内，禁止逆序获取）：
     * 1. 发送锁（同步锁）：只护发送准入的判定、入队与 setJob 这一小段非挂起临界区；
     * 2. 初始化门（ConversationSession.initMutex）：护首次水合/初始化的读库与状态发布；
     * 3. 会话锁（[mutexFor]）：护编辑、删除、建议写回等状态变更的落盘边界；
     * 4. 完整快照写入锁：串行化会话快照写入；与会话锁同时持有时必须后者先获取。
     * 发送锁内绝不挂起等待其他锁：未水合时先入队，再异步等初始化门后派发。
     * 发送锁条目不随会话回收删除：回收与并发发送若换一把新锁，准入原子性即失效；
     * 每会话仅一个空对象，进程级 [cleanup] 时统一清空。
     */
    private val sendLocks = ConcurrentHashMap<Uuid, Any>()

    internal fun sendLockFor(conversationId: Uuid): Any =
        sendLocks.getOrPut(conversationId) { Any() }

    /** 会话当前是否有活跃生成任务（供 Web 入口在编辑/删消息前拦截）。 */
    fun isConversationGenerating(conversationId: Uuid): Boolean =
        sessions[conversationId]?.isGenerating == true

    internal fun str(id: Int, vararg args: Any): String = if (args.isEmpty()) context.resources.getString(id) else context.resources.getString(id, *args)

    internal fun mutexFor(conversationId: Uuid): Mutex = sessionMutexes.getOrPut(conversationId) { Mutex() }

    internal fun writeMutexFor(conversationId: Uuid): Mutex =
        conversationWriteMutexes.getOrPut(conversationId) { Mutex() }

    internal fun isClearingConversation(conversationId: Uuid): Boolean =
        conversationId in clearingConversations

    /**
     * Hydrate the in-memory session for [conversationId] from disk if it's currently
     * blank. Used by entry points (callback handlers, approval handlers) that may be hit
     * after a process restart with an empty session map — without this they read an
     * empty Conversation, mutate it, and `saveConversation` then OVERWRITES the persisted
     * state with empty content (silent data loss). Idempotent and cheap when the session
     * is already populated.
     */
    suspend fun ensureHydrated(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        // 与 initializeConversation 共用初始化门串行化：两个入口并发读库时，
        // 后完成者不得用旧快照覆盖先完成者已发布的状态。
        session.initMutex.withLock {
            if (session.isInitialized) return@withLock
            if (session.state.value.messageNodes.isNotEmpty()) {
                session.markInitialized()
                return@withLock
            }
            val fromDb = conversationRepo.getConversationById(conversationId) ?: return@withLock
            // 整份快照发布（标题、助手/文件夹归属、会话设置都在内），不只消息节点；
            // 否则首发会把空壳的元数据整对象写回库里。
            session.state.value =
                if (session.isGenerating) fromDb else closeOrphanedReasoningParts(fromDb)
            session.markInitialized()
        }
    }

    /**
     * 未水合会话的排队消息派发：等初始化门释放后补一次初始化再派发队首。
     * 调用方必须已把消息入队；本函数只负责异步唤醒，不阻塞发送锁。
     */
    internal fun scheduleDispatchAfterHydration(conversationId: Uuid, session: ConversationSession) {
        appScope.launch {
            awaitConversationInitialization(session)
            initializeConversation(conversationId)
            dispatchNextQueuedMessage(conversationId)
        }
    }

    // 错误状态
    private val errorHelper = ChatErrorHelper()
    val errors: StateFlow<List<ChatError>> = errorHelper.errors

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
        autoDismiss: Boolean = true,
    ) = errorHelper.addError(error, conversationId, title, solution, autoDismiss)

    fun dismissError(id: Uuid) = errorHelper.dismissError(id)

    /** 清掉该对话上次长任务失败留下的持久错误（重新压缩前调用）。 */
    fun clearPersistentErrors(conversationId: Uuid) = errorHelper.clearPersistentErrors(conversationId)

    fun clearErrorsForConversation(conversationId: Uuid) = errorHelper.clearErrorsForConversation(conversationId)

    fun clearAllErrors() = errorHelper.clearAllErrors()

    // 每会话待发送队列：生成中再次发送时消息排队，当前生成结束后按序自动发出
    // （详见 MessageQueue 的语义说明）。
    internal val messageQueues = ConcurrentHashMap<Uuid, MessageQueue>()

    // 每会话当前轮次的发起来源：发送/重新生成派发时写入，审批后
    // 续跑沿用原轮次来源。进程重启后为空，续跑按外部处理（不预审）。
    internal val runOrigins = ConcurrentHashMap<Uuid, ConversationOrigin>()

    /** 供 UI 观察某会话的待发送队列。 */
    fun messageQueueState(conversationId: Uuid): StateFlow<MessageQueueState> =
        messageQueues.getOrPut(conversationId) { MessageQueue() }.state

    /**
     * 语音模式：投递一条语音消息到聊天队列，返回「本轮助手回复文本」的等待句柄。
     *
     * 与普通发送的两点不同：① 即使当前空闲也先入队，保证语音的提交顺序与朗读顺序一致；
     * ② 本轮结束后把回复文本交给调用方（由语音去朗读），不再发普通自动播报事件，避免重复。
     */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val reply = CompletableDeferred<String?>()
        synchronized(sendLockFor(conversationId)) {
            if (isClearingConversation(conversationId)) {
                reply.complete(null)
                return@synchronized
            }
            val session = getOrCreateSession(conversationId)
            messageQueues.getOrPut(conversationId) { MessageQueue() }
                .enqueue(listOf(UIMessagePart.Text(text)), answer = true, reply = reply, origin = ConversationOrigin.APP)
            if (session.isInitialized) {
                dispatchNextQueuedMessage(conversationId)
            } else {
                // 冷启动未水合时先排队保序，水合完成后再统一派发，避免多条语音竞速生成。
                scheduleDispatchAfterHydration(conversationId, session)
            }
        }
        return reply
    }

    /** 取最近一条助手回复文本（语音朗读用）；无回复时返回 null。 */
    internal fun collectAssistantReply(conversationId: Uuid): String? =
        getConversationFlow(conversationId).value.currentMessages
            .lastOrNull { it.role == MessageRole.ASSISTANT }
            ?.toText()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** 撤销一条待发送消息，并清理它独占的附件。 */
    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        messageQueues[conversationId]?.remove(messageId)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    /** 把一条待发送消息取回输入框编辑（编辑期间该条目不派发）。 */
    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        messageQueues[conversationId]?.beginEdit(messageId)

    /** 结束编辑：[parts] 为 null 表示放弃编辑（仅释放占位）。 */
    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null,
    ) {
        messageQueues[conversationId]?.finishEdit(messageId, parts)?.let(::cleanupQueuedAttachments)
        dispatchNextQueuedMessage(conversationId)
    }

    /** 恢复被暂停的队列（生成失败/主动停止后由用户确认继续发送）。 */
    fun resumeMessageQueue(conversationId: Uuid) {
        messageQueues[conversationId]?.resume()
        dispatchNextQueuedMessage(conversationId)
    }

    /**
     * 撤销或改写排队消息后，清理它独占的本地附件。
     *
     * 三重确认后才删：① 内存中的会话与队列都不再引用；② 数据库里任何会话都查不到引用
     * （未打开的会话、未选中的分支也可能引用同一附件）；③ 查询挂起期间重新读一次内存。
     * 任何一步无法确认都保留文件 —— 宁可留垃圾，也不误删用户数据。
     */
    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = sessions.values.map { it.state.value },
                    pendingMessages = messageQueues.values.flatMap { it.state.value.messages },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "cleanupQueuedAttachments failed, keep files", e)
            }
        }
    }

    // 生成完成流
    internal val _generationDoneFlow = MutableSharedFlow<Uuid>()
    val generationDoneFlow: SharedFlow<Uuid> = _generationDoneFlow.asSharedFlow()

    // 后台期间正在刷新的进度通知所属会话；回到前台时统一清掉，避免通知栏残留与页面对不上的旧内容
    private val liveNotificationConversations = ConcurrentHashMap.newKeySet<Uuid>()

    internal val notificationHelper =
        ChatNotificationHelper(
            context = context,
            getConversation = { getConversationFlow(it).value },
            liveConversations = liveNotificationConversations,
        )

    // 前台状态管理
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()

    private val lifecycleObserver =
        LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    _isForeground.value = true
                    // 用户已回到界面：清掉后台期间的进度通知，否则它会带着停止更新时的旧内容
                    // 一直留在通知栏，与页面上的最新内容不一致。
                    notificationHelper.cancelAllLiveNotifications()
                }

                Lifecycle.Event.ON_STOP -> {
                    _isForeground.value = false
                }

                else -> {}
            }
        }

    private val floatingOverlayController by lazy(LazyThreadSafetyMode.NONE) {
        ChatFloatingOverlayController(context, appScope, settingsStore, this)
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            Handler(Looper.getMainLooper()).post(block)
        }
    }

    init {
        runOnMainThread {
            ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        }
        floatingOverlayController.start()
    }

    fun cleanup() =
        runCatching {
            runOnMainThread {
                ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
            }
            floatingOverlayController.close()
            sessions.values.forEach { it.cleanup() }
            sessions.clear()
            sessionMutexes.clear()
            conversationWriteMutexes.clear()
            clearingConversations.clear()
            sendLocks.clear()
            // Only the in-memory view is dropped here; the persisted unlocked-tool set is kept
            // on purpose so a process restart cannot regress a cold tool back to an empty schema
            // (that would invalidate the provider's prefix cache for the whole conversation).
            me.rerere.rikkahub.data.ai.tools.ToolSurfaceSession.clearAllInMemory()
        }.onFailure {
            // Don't let a teardown hiccup escape, but don't swallow it silently either —
            // a failure here can leave the lifecycle observer registered (slow leak).
            AppLog.w(TAG, "cleanup failed", it)
        }

    // ---- Session 管理 ----

    internal fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        var isNew = false
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            ConversationSession(
                id = id,
                initial =
                    Conversation.ofId(
                        id = id,
                        assistantId = settings.getCurrentAssistant().id,
                    ),
                scope = appScope,
                onIdle = { removeSession(it) },
            ).also {
                isNew = true
                // 深挖-R1：创建时即调度一次 idle check——只读路径创建的 session 既不加引用
                // 也不产生 job，原先没有任何回收触发点，会在进程生命周期内常驻内存。
                // check 5 秒后才跑且重验 refCount/isGenerating，已被 acquire 或正在生成的
                // 会话不受影响（acquire 会取消待检查）。
                it.scheduleIdleCheck()
                AppLog.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }.also {
            // 版本信号必须在新会话已写入 sessions 之后再发：getConversationJobs
            // 在版本号变化时快照 sessions，信号先于数据会让订阅方看到空表，
            // 且版本号不再变化、订阅方永不纠正，后台悬浮窗因此收不到运行中的任务。
            if (isNew) _sessionsVersion.value++
        }
    }

    /**
     * 会话被回收前，把内存中的最新快照落盘。
     *
     * 生成期间的落盘是 8 秒节流的（见 STREAM_PERSIST_INTERVAL_MS）；若生成刚结束就发生
     * idle 回收（切走会话 → 引用归零 → 5 秒宽限 → 回收），最后一次节流之后的内容只存在于
     * 内存会话里，会随回收一起消失（表现为「切走再回来内容变少」）。这里在移除前补一次
     * NonCancellable 落盘，保证内存与磁盘一致。
     *
     * 三条纪律（P2-lite）：
     * 1. **互斥在启动协程之前取**：`removeSession` 紧接着会 `sessionMutexes.remove(id)`，
     *    若等协程真跑起来再 `mutexFor()`，拿到的是另一个新 Mutex 实例，与并发写入者互不串行
     *    （旧快照仍能盖掉新写）；
     * 2. **拒绝旧写**：快照是「回收那一刻」抓的，可能已落后于刚落库的版本。写库前比
     *    `Conversation.updateAt`（每轮收尾才刷新一次），落库版本更新就跳过，不覆盖；
     * 3. **不把会话建回来**：`saveConversation` 默认会同步内存（`updateConversation` →
     *    `getOrCreateSession`），而回收路径此刻刚把会话移出 map，同步会把它重建成一个空会话
     *    （随后又触发一次 idle 回收），故这里传 `syncMemory = false`。
     */
    private fun persistSnapshotBeforeEvict(conversationId: Uuid, session: ConversationSession) {
        val snapshot = session.state.value
        if (snapshot.isTemporary) return
        // 必须在 removeSession / dropSession 清掉 map 条目之前拿到互斥量（纪律 1）
        val mutex = mutexFor(conversationId)
        appScope.launch {
            withContext(NonCancellable) {
                runCatching {
                    mutex.withLock {
                        val stored = conversationRepo.getConversationById(conversationId)
                        if (stored == null) {
                            // 库里已无此行（已删除，或从未落库的空会话）：回收落盘不得
                            // 把已删会话重新插回去。
                            AppLog.i(
                                TAG,
                                "persist before evict skipped (not stored): $conversationId",
                            )
                            return@withLock
                        }
                        if (stored.updateAt > snapshot.updateAt) {
                            AppLog.i(
                                TAG,
                                "persist before evict skipped (stored is newer): $conversationId " +
                                    "stored=${stored.updateAt} snapshot=${snapshot.updateAt}",
                            )
                            return@withLock
                        }
                        saveConversation(conversationId, snapshot, syncMemory = false)
                    }
                }.onFailure { AppLog.w(TAG, "persist before evict failed: $conversationId", it) }
            }
        }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        val hasQueued = messageQueues[conversationId]?.state?.value?.messages?.isNotEmpty() == true
        if (session.isInUse || hasQueued) {
            AppLog.d(TAG, "removeSession: skipped $conversationId (still in use or queued)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            persistSnapshotBeforeEvict(conversationId, session)
            session.cleanup()
            // Evict the per-conversation mutex so it doesn't accumulate forever.
            // dropSession() already removes it; removeSession() (idle eviction path)
            // was previously missing this cleanup, causing a slow leak on heavy-use
            // sessions where many conversations cycle in and out of memory.
            sessionMutexes.remove(conversationId)
            // Deliberately NOT clearing ToolSurfaceSession here: idle eviction is not a reset.
            // Dropping the unlocked-tool set would shrink cold tools' schemas on the next visit,
            // breaking the provider prefix cache and re-pricing the entire history.
            _sessionsVersion.value++
            AppLog.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    /**
     * Force-drop the in-memory session for [conversationId] regardless of refcount /
     * generation status. Used by /new in TelegramBotService to make sure a straggler
     * coroutine writing back to the session can't resurrect the conversation after the
     * user reset it. Safe to call when no session exists — no-op.
     */
    fun dropSession(conversationId: Uuid, persistBeforeDrop: Boolean = true) {
        // 深挖-C3：会话删除/重置时排队语音条目的 reply 若无人 complete，VoiceSessionController
        // 的 await() 会永久挂起——先清队列（残留 reply 全部 complete(null)），再丢会话。
        // removeSession（idle 回收）不需要这一步：它在队列非空时直接跳过回收。
        // 即使会话已不存在也要清队列：队列与会话是两张独立的表，残留条目不能留着。
        messageQueues.remove(conversationId)?.clear()
        val session = sessions.remove(conversationId) ?: return
        if (persistBeforeDrop) {
            persistSnapshotBeforeEvict(conversationId, session)
        }
        session.cleanup()
        sessionMutexes.remove(conversationId)
        // Unlike idle eviction (removeSession), /new genuinely resets the conversation content,
        // so the cached prefix is rebuilt anyway — clearing the unlocked-tool set here only
        // frees memory and cannot cause a cache regression.
        me.rerere.rikkahub.data.ai.tools.ToolSurfaceSession.clear(conversationId.toString())
        // 会话结束/重置：未到期的 vault 明文导出也一并删（TTL 只是兜底）。
        me.rerere.rikkahub.data.vault.VaultExportCleanup.clearAll()
        _sessionsVersion.value++
        AppLog.i(TAG, "dropSession: $conversationId (remaining: ${sessions.size})")
    }

    /**
     * 删除会话的统一入口：先停生成（含通知接入服务端取消），再在会话锁内丢弃
     * 内存会话态并删库。历史页、删助手、Web 端删除都必须走这里，不得直删库。
     *
     * 顺序与加锁不可颠倒：先停生成并等其收尾；在会话锁内删除可确保在途的回收
     * 落盘、消息编辑、建议写回先完成，且删除本身不触发异步落盘把会话插回库里。
     * 接入路径尤其必须停远端会话，否则服务端会继续跑并把内容写回。
     */
    suspend fun deleteConversation(conversationId: Uuid) {
        runCatching { stopGeneration(conversationId) }
            .onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "deleteConversation: stopGeneration failed for $conversationId", it)
            }
        mutexFor(conversationId).withLock {
            dropSession(conversationId, persistBeforeDrop = false)
            conversationRepo.getConversationById(conversationId)
                ?.let { conversationRepo.deleteConversation(it) }
            draftStore.discard(conversationId)
        }
        _conversationDeletedFlow.emit(conversationId)
    }

    /**
     * Clear the visible context while retaining the conversation entity and all of its settings.
     * Lock order: briefly close send admission; cancel/join generation and auxiliary work; hydrate
     * through initMutex and release it; then acquire sessionMutex followed by the snapshot-write
     * mutex. Queue/draft/cache state is cleared only after the Room transaction commits.
     * Local attachment files are intentionally retained: this path cannot prove that every file
     * referenced by removed branches is not shared by another conversation or concurrent writer.
     */
    suspend fun clearConversationContext(conversationId: Uuid) =
        clearConversationContextImpl(conversationId)

    /**
     * 删除指定助手下的全部会话：逐一走 [deleteConversation] 停生成、清内存与
     * 草稿，最后按助手兜底清理残留行。
     */
    suspend fun deleteConversationsOfAssistant(assistantId: Uuid) {
        val ids = buildSet {
            conversationRepo.getConversationsOfAssistant(assistantId).first()
                .forEach { add(it.id) }
            sessions.values
                .filter { it.state.value.assistantId == assistantId }
                .forEach { add(it.id) }
        }
        ids.forEach { deleteConversation(it) }
        conversationRepo.deleteConversationOfAssistant(assistantId)
    }

    // 会话被删除后发出，还开着这个会话的页面据此清空输入框（草稿和附件已经删掉了）
    private val _conversationDeletedFlow = MutableSharedFlow<Uuid>(extraBufferCapacity = 16)
    val conversationDeletedFlow: SharedFlow<Uuid> = _conversationDeletedFlow.asSharedFlow()

    /**
     * 会话是否已经落库。
     *
     * 先看进程内记录（落库成功的点会 mark），未命中再查库 —— 两层都要，
     * 单靠 isInitialized 会把新建未发消息的会话也算成已落库。
     */
    suspend fun isConversationPersisted(conversationId: Uuid): Boolean =
        persistedConversations.isPersisted(conversationId) ||
            conversationRepo.existsConversationById(conversationId)

    private val persistedConversations = PersistedConversationTracker()

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    /**
     * Launches a title/suggestion (aux) job through [auxJobs]: launching the same [kind] for
     * [conversationId] again cancels-and-replaces the previous one, and a new main generation
     * can cancel every aux job for that conversation via [AuxJobRegistry.cancelAll]. Keeps the
     * same conversation-reference accounting the other launched jobs use.
     */
    internal fun launchAuxJob(
        conversationId: Uuid,
        kind: AuxJobKind,
        block: suspend () -> Unit,
    ): Job {
        return synchronized(sendLockFor(conversationId)) {
            if (isClearingConversation(conversationId)) return@synchronized Job().apply { complete() }
            auxJobs.launch(appScope, conversationId, kind) {
                addConversationReference(conversationId)
                try {
                    block()
                } finally {
                    removeConversationReference(conversationId)
                }
            }
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> = getOrCreateSession(conversationId).state

    /** Reacquired overlay sessions may have been evicted while permission was absent. */
    internal suspend fun hydrateFloatingConversation(conversationId: Uuid) {
        ensureHydrated(conversationId)
    }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> =
        getOrCreateSession(conversationId).generationJob

    /** 用户已点停止但任务还在收尾的窗口，UI 生成态据此立即停转。 */
    fun getStoppingFlow(conversationId: Uuid): StateFlow<Boolean> =
        getOrCreateSession(conversationId).stopping

    fun isStopping(conversationId: Uuid): Boolean =
        sessions[conversationId]?.stopping?.value == true

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> =
        getOrCreateSession(conversationId).processingStatus

    fun getFloatingReplyMessageIdFlow(conversationId: Uuid): StateFlow<Uuid?> =
        getOrCreateSession(conversationId).floatingReplyMessageId

    fun getFloatingGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> =
        getOrCreateSession(conversationId).floatingGenerationStartedAt

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> =
        _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(
                    currentSessions.map { s ->
                        combine(s.generationJob, s.stopping) { job, stopping ->
                            s.id to job?.takeUnless { stopping }
                        }
                    },
                ) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }

    // ---- 初始化对话 ----

    suspend fun initializeConversation(
        conversationId: Uuid,
        assistantId: Uuid? = null,
        isTemporary: Boolean = false,
    ) {
        val session = getOrCreateSession(conversationId)
        session.initMutex.withLock {
            if (session.isInitialized || session.isGenerating || session.state.value.messageNodes.isNotEmpty()) {
                session.markInitialized()
                settingsStore.updateAssistant(session.state.value.assistantId)
                return@withLock
            }
            val conversation = if (isTemporary) null else conversationRepo.getConversationById(conversationId)
            if (conversation != null) {
                val sanitized =
                    if (session.isGenerating) conversation else closeOrphanedReasoningParts(conversation)
                updateConversation(conversationId, sanitized)
                session.markInitialized()
                settingsStore.updateAssistant(sanitized.assistantId)
            } else {
                // 新建对话, 并添加预设消息
                val currentSettings = settingsStore.settingsFlowRaw.first()
                // An explicit assistant (picked on the IM home page) wins over
                // the global current one without pre-switching it, so a
                // concurrent switch cannot steal the new conversation.
                val assistant = resolveNewConversationAssistant(
                    assistants = currentSettings.assistants,
                    currentAssistantId = currentSettings.assistantId,
                    requestedAssistantId = assistantId,
                )
                if (assistant.id != currentSettings.assistantId) {
                    settingsStore.updateAssistant(assistant.id)
                }
                val newConversation =
                    Conversation
                        .ofId(
                            id = conversationId,
                            assistantId = assistant.id,
                            newConversation = true,
                        ).copy(isTemporary = isTemporary)
                        .updateCurrentMessages(assistant.presetMessages)
                updateConversation(conversationId, newConversation)
                session.markInitialized()
            }
        }
    }

    // ---- 发送消息 ----

    fun sendMessage(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        origin: ConversationOrigin = ConversationOrigin.EXTERNAL,
    ) {
        if (content.isEmptyInputMessage()) return

        // 判忙闲、入队与直发 setJob 在同一把会话发送锁内原子完成：双入口（应用内、
        // Web、悬浮窗）在空闲态并发发送时，后到者必然看到先到者的生成任务并入队，
        // 不会两个直发互相取消对方未入库的消息。锁内不挂起、不读库。
        synchronized(sendLockFor(conversationId)) {
            if (isClearingConversation(conversationId)) return@synchronized
            val session = getOrCreateSession(conversationId)
            // 已取消的 job 不再算正在生成：取消后 job 仍会跑一小段收尾（isActive 仍为
            // true），若把它算作忙，用户打断后立刻重发会被送进队列而不是直接发出。
            val activeGeneration = session.getJob()?.takeIf { it.isActive && !it.isCancelled }
            val hasPendingTools = session.state.value.messageNodes.any { node ->
                node.currentMessage.getTools().any { it.isPending }
            }
            when (
                decideSendAdmission(
                    isInitialized = session.isInitialized,
                    isGenerating = activeGeneration != null,
                    hasPendingTools = hasPendingTools,
                )
            ) {
                SendAdmission.QUEUE_FOR_HYDRATION -> {
                    // 冷启动水合未完成：先入队保序，绝不对空壳会话直发并整对象落盘；
                    // 初始化完成后由派发器按序发出。
                    val queue = messageQueues.getOrPut(conversationId) { MessageQueue() }
                    queue.enqueue(content, answer, origin = origin)
                    AppLog.i(TAG, "msg-queued-hydration conv=$conversationId pending=${queue.size}")
                    scheduleDispatchAfterHydration(conversationId, session)
                }

                SendAdmission.QUEUE_BUSY -> {
                    // 生成中再次发送：入队而不是打断当前生成，待本轮结束后按序发出。
                    val queue = messageQueues.getOrPut(conversationId) { MessageQueue() }
                    queue.enqueue(content, answer, origin = origin)
                    AppLog.i(TAG, "msg-queued conv=$conversationId pending=${queue.size}")
                    // The finishing job may have checked an empty queue just before
                    // enqueue(). Retry dispatch after that job fully completes so this
                    // message cannot be stranded in the completion race.
                    if (activeGeneration != null) {
                        scheduleQueueDispatchAfter(activeGeneration, appScope) {
                            dispatchNextQueuedMessage(conversationId)
                        }
                    }
                }

                SendAdmission.SEND_NOW -> sendMessageNow(conversationId, content, answer, origin = origin)
            }
        }
    }

    internal fun dispatchNextQueuedMessage(
        conversationId: Uuid,
        fromJob: Job? = null,
    ) {
        // 出队与直发同样在发送锁内：并发派发不得各取一条再互相取消。
        synchronized(sendLockFor(conversationId)) {
            if (isClearingConversation(conversationId)) return@synchronized
            dispatchNextQueuedMessageImpl(conversationId, fromJob)
        }
    }

    internal fun sendMessageNow(
        conversationId: Uuid,
        content: List<UIMessagePart>,
        answer: Boolean = true,
        reply: CompletableDeferred<String?>? = null,
        requeueOnFailure: QueuedMessage? = null,
        origin: ConversationOrigin = ConversationOrigin.EXTERNAL,
    ) {
        synchronized(sendLockFor(conversationId)) {
            if (isClearingConversation(conversationId)) {
                reply?.complete(null)
                return@synchronized
            }
            val session = getOrCreateSession(conversationId)
            if (session.isInitialized) {
                sendMessageNowImpl(conversationId, content, answer, reply, requeueOnFailure, origin)
            } else {
                // 绕过 sendMessage 准入的内部调用方同样受水合门约束：保留队列位置
                // 与语音回复句柄，初始化完成后再派发。
                val queue = messageQueues.getOrPut(conversationId) { MessageQueue() }
                if (requeueOnFailure != null) {
                    queue.requeueFront(requeueOnFailure, pause = false)
                } else {
                    queue.enqueue(content, answer, reply, origin)
                }
                scheduleDispatchAfterHydration(conversationId, session)
            }
        }
    }

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true,
        origin: ConversationOrigin = ConversationOrigin.EXTERNAL,
    ) {
        // 重新生成的 setJob 与发送准入共用发送锁，避免并发入口互相取消未入库回合。
        synchronized(sendLockFor(conversationId)) {
            if (isClearingConversation(conversationId)) return@synchronized
            regenerateAtMessageImpl(conversationId, message, regenerateAssistantMsg, origin)
        }
    }

    /**
     * 错误卡片「重试」入口：按会话重发最后一条用户消息。复用 [regenerateAtMessage]
     * 的截断到该消息后重新生成逻辑，因此正在进行的生成会被取消、队首排队消息按
     * 既有规则处理。会话里没有用户消息时静默跳过，不报错。
     */
    fun retryLastGeneration(
        conversationId: Uuid,
        origin: ConversationOrigin = ConversationOrigin.EXTERNAL,
    ) = retryLastGenerationImpl(conversationId, origin)


    /** Scope of an "approve" decision. Once = this single tool call only. ChatScope =
     *  every future call of the same tool name in this conversation (until /new). Always =
     *  every future call of this tool name across the whole app, persisted to disk. */
    enum class ApprovalScope { Once, ChatScope, Always }

    /**
     * T12 / B5: 保留区消息里工具**输出**与**入参**超过 toolOutputMaxChars 时截断为预览。
     *
     * 入参同样是 token 大头（长文件内容、批量编辑、整段脚本常以入参形式留在历史里），
     * 因此与输出用同一上限分别截断。只在“已被压缩、进入保留区”的历史上生效，
     * 不影响当轮实时调用，也不改动缓存可见的请求前缀之外的内容。
     */
    /**
     * 压缩后保留消息的工具输出截断。
     *
     * [compactTools] 为助手级「紧凑输出」名单：命中者用 [compactMaxChars]，其余用 [maxChars] ——
     * 与生成期 `maybeTruncateToolOutput` 的口径保持一致。
     */
    // ---- 对话状态更新 ----

    internal fun updateConversation(
        conversationId: Uuid,
        conversation: Conversation,
    ) {
        if (conversation.id != conversationId || isClearingConversation(conversationId)) return
        val session = getOrCreateSession(conversationId)
        checkFilesDelete(conversation, session.state.value)
        session.state.value = conversation
        if (conversation.messageNodes.isNotEmpty()) {
            session.markInitialized()
        }
    }

    fun updateConversationState(
        conversationId: Uuid,
        update: (Conversation) -> Conversation,
    ) {
        if (isClearingConversation(conversationId)) return
        // Atomic compare-and-set via StateFlow.update so two concurrent writers can't
        // race on read-modify-write (each reading the SAME pre-state and overwriting
        // each other). Also routes through checkFilesDelete so attached files keep
        // being garbage-collected when removed from the conversation.
        val session = getOrCreateSession(conversationId)
        session.state.update { current ->
            val next = update(current)
            if (next.id != conversationId) {
                current
            } else {
                checkFilesDelete(next, current)
                next
            }
        }
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 若该会话当前有活跃 session（正在查看或后台生成），先同步内存态再落库：
     * 否则仅改数据库 folder_id，而内存里那份 Conversation 仍是旧 folderId，
     * 后续任意 saveConversation(id, state.value) 会用整对象把 folder_id 覆盖回旧值，导致移动丢失。
     * 先改内存可确保这段窗口内的整对象保存也带上新 folderId。
     */
    suspend fun moveConversationToFolder(
        conversationId: Uuid,
        folderId: Uuid?,
    ) {
        if (sessions.containsKey(conversationId)) {
            updateConversationState(conversationId) { it.copy(folderId = folderId) }
        }
        conversationRepo.updateConversationFolderId(conversationId, folderId)
    }

    /**
     * 重命名会话：活跃 session 先同步内存态标题，再单列落库。
     *
     * 不能拿列表里的轻量会话（messageNodes 为空）整对象 saveConversation：
     * 保存会先把空快照同步进内存，附件回收会把内存会话的本地文件当成已删除
     * 而物理删除，随后空快照保护又拒绝落库，标题也改不成。单列更新不触碰
     * 节点，会话不在内存时同样能落库。
     */
    suspend fun renameConversation(conversationId: Uuid, title: String) {
        applyConversationMetadata(
            state = sessions[conversationId]?.state,
            update = { it.copy(title = title) },
        ) { conversationRepo.updateConversationTitle(conversationId, title) }
    }

    /** 设置置顶状态：与 [renameConversation] 同理，内存同步 + 单列落库。 */
    suspend fun setConversationPinned(conversationId: Uuid, isPinned: Boolean) {
        applyConversationMetadata(
            state = sessions[conversationId]?.state,
            update = { it.copy(isPinned = isPinned) },
        ) { conversationRepo.updateConversationPinned(conversationId, isPinned) }
    }

    /** 设置归档状态：内存同步 + 单列落库。 */
    suspend fun setConversationArchived(conversationId: Uuid, isArchived: Boolean) {
        applyConversationMetadata(
            state = sessions[conversationId]?.state,
            update = { it.copy(isArchived = isArchived) },
        ) { conversationRepo.updateConversationArchived(conversationId, isArchived) }
    }

    /** 丢弃临时会话：停止生成、清内存会话与草稿，并删除该临时会话的隔离附件。 */
    suspend fun discardTemporaryConversation(conversationId: Uuid) {
        runCatching { stopGeneration(conversationId) }
            .onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "discardTemporaryConversation: stopGeneration failed for $conversationId", it)
            }
        val snapshot = sessions[conversationId]?.state?.value
        mutexFor(conversationId).withLock {
            dropSession(conversationId, persistBeforeDrop = false)
            draftStore.discard(conversationId)
            if (snapshot != null && snapshot.files.isNotEmpty()) {
                runCatching { filesManager.deleteChatFiles(snapshot.files) }
            }
            me.rerere.rikkahub.data.repository.TemporaryChatAttachmentStore
                .deleteConversationFiles(context.cacheDir, conversationId)
        }
    }

    /** 移动会话到另一助手并清空文件夹归属：内存同步 + 单列落库。 */
    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        applyConversationMetadata(
            state = sessions[conversationId]?.state,
            update = { it.copy(assistantId = assistantId, folderId = null) },
        ) { conversationRepo.updateConversationAssistantId(conversationId, assistantId) }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean =
        sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 先把内存中归属该文件夹的活跃 session folderId 置空，再删库：
     * 否则 clearFolder 只改了数据库，而活跃 session 内存态仍指向该文件夹，
     * 后续整对象保存会写回一个已被删除的 folder_id，导致会话在列表中悬空。
     */
    suspend fun deleteFolder(folderId: Uuid) {
        sessions.values
            .filter { it.state.value.folderId == folderId }
            .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
        folderRepository.deleteFolder(folderId)
    }

    suspend fun saveConversation(
        conversationId: Uuid,
        conversation: Conversation,
        syncMemory: Boolean = true,
        syncFts: Boolean = true,
    ) {
        if (isClearingConversation(conversationId)) return
        writeMutexFor(conversationId).withLock {
            if (isClearingConversation(conversationId)) return@withLock
            saveConversationImpl(conversationId, conversation, syncMemory, syncFts)
        }
    }

    suspend fun stopGeneration(conversationId: Uuid) = stopGenerationImpl(conversationId)
}

/**
 * Picks the assistant for a brand-new conversation: an explicitly requested
 * assistant that still exists wins, otherwise the current assistant (falling
 * back to the first one, mirroring Settings.getCurrentAssistant).
 */
/**
 * 元数据更新的统一落点：先把 [update] 应用到活跃 session 的内存态（若有），
 * 再执行单列落库。内存态只改元数据字段、节点原样保留，因此不会触发附件回收；
 * 会话不在内存时 [state] 为 null，仅落库。顺序不可颠倒：先落库的话，窗口内
 * 的整对象保存会用旧内存态把新值覆盖回去。
 */
internal suspend fun applyConversationMetadata(
    state: MutableStateFlow<Conversation>?,
    update: (Conversation) -> Conversation,
    persist: suspend () -> Unit,
) {
    state?.update(update)
    persist()
}

internal fun resolveNewConversationAssistant(
    assistants: List<Assistant>,
    currentAssistantId: Uuid,
    requestedAssistantId: Uuid?,
): Assistant =
    assistants.firstOrNull { it.id == requestedAssistantId }
        ?: assistants.firstOrNull { it.id == currentAssistantId }
        ?: assistants.first()
