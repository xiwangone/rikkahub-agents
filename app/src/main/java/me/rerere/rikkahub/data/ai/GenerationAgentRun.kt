package me.rerere.rikkahub.data.ai

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.FailureTrackingCollector
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.ApprovalReview
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.RetryPolicy
import me.rerere.ai.agent.StepContext
import me.rerere.ai.agent.StepDecision
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.ToolCallOutcome
import me.rerere.ai.agent.ToolCallScope
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.ReasoningType
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.mergeApprovalProgress
import me.rerere.rikkahub.R
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.qa.QaEventLogger
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputTransformCache
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransformsIncremental
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.perf.RenderProfile
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.utils.NetworkChangeMonitor
import me.rerere.rikkahub.data.vault.AuditContext
import me.rerere.ai.util.redactSecrets
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

private const val TAG = "GenerationAgentRun"

/** 收尾窗口下限：至少给模型 30 秒写总结。 */
private const val MIN_WRAP_UP_GRACE_MS = 30_000L

/** 收尾窗口上限：最多 2 分钟，留够一次无工具总结即可；长预算也不提前禁工具。 */
private const val MAX_WRAP_UP_GRACE_MS = 2 * 60_000L

/**
 * 已启动工具的最小完成窗口。
 *
 * [beforeToolCall] 把工具超时定为 `remaining + grace`：预算耗尽时正在跑的工具会在中途被杀，
 * 工具结果里只剩一条超时包络（界面上是 `exit ?`），模型拿不到任何输出，也就无从收尾。
 * 预算只应决定「还能不能启动新工具」（拦截分支），不应成为已启动工具的死刑。
 */
private const val MIN_TOOL_COMPLETION_MS = 90_000L

/**
 * 收尾轮（预算到点后那次无工具的纯文本请求）的单次流上限。
 *
 * 这一段唯一的产出是一段总结，按 [MAX_STREAM_DURATION_MS] 等满既没有意义，
 * 也会让界面在提醒之后继续转圈很久。
 */
private const val WRAP_UP_STREAM_CAP_MS = 90_000L

/**
 * 收尾阶段仍允许模型调用的**只读**工具。
 *
 * 目的：提醒是从工具结果里回到模型的，但如果同时把工具全清空，模型想「再看一眼状态再总结」也无从下手。
 * 这里只放无副作用的读取类；写类与长任务工具在收尾阶段仍然全部拦掉。
 */
private val WRAP_UP_READ_ONLY_TOOLS: Set<String> = setOf(
    "workspace_read_file",
    "workspace_read_folder",
    "workspace_search_code",
    "read_file",
    "read_document",
    "list_files",
    "file_info",
    "diagnostics",
)

/** 收尾阶段最多再走几步（含总结本身）：超过就结束，避免模型在收尾期无限查下去。 */
private const val MAX_WRAP_UP_STEPS = 2

/**
 * 收尾窗口 = 轮次预算的 20%，夹在 [MIN_WRAP_UP_GRACE_MS, MAX_WRAP_UP_GRACE_MS] 之间。
 * 30 分钟预算 → 2 分钟（上限）；5 分钟预算 → 1 分钟。
 */
internal fun wrapUpGraceMsForBudget(turnBudgetMs: Long): Long =
    (turnBudgetMs / 5).coerceIn(MIN_WRAP_UP_GRACE_MS, MAX_WRAP_UP_GRACE_MS)

/**
 * 流墙钟上限是否已撞上。
 *
 * 收尾轮从首个 chunk 到达起算，不含 prefill/TTFT：长上下文的首包晚到不应直接吃掉
 * 整个总结窗口；首包未到（firstChunkAtMs == 0）时返回 false，首包阶段只由空闲看门狗兜底。
 * 普通轮仍从流开始计时。
 */
internal fun isStreamCapExceeded(
    wrapUpTerminalStep: Boolean,
    nowMs: Long,
    streamStartedAtMs: Long,
    firstChunkAtMs: Long,
): Boolean {
    if (wrapUpTerminalStep && firstChunkAtMs == 0L) return false
    val baselineMs = if (wrapUpTerminalStep) firstChunkAtMs else streamStartedAtMs
    val capMs = if (wrapUpTerminalStep) WRAP_UP_STREAM_CAP_MS else MAX_STREAM_DURATION_MS
    return nowMs - baselineMs > capMs
}

/**
 * 单步流式时钟：15 分钟墙钟上限按步计量，不按每次重试计量（矛盾核查 1-1）。
 *
 * 旧行为：每次重试（[AgentHooks.onStreamAttemptReset]）都把流开始时刻重置，
 * 于是每 attempt 各拿满 [MAX_STREAM_DURATION_MS]；默认 5 次重试 = 6 attempt × 15 分钟，
 * 再加 5 次服务端 Retry-After（单次上限 5 分钟）= 单步最长约 115 分钟。
 * 新行为：开始时刻只在步内首次 attempt（attempt == 0）记一次，之后重试不再重置；
 * 收尾轮首 chunk 时刻同样只记步内首次到达的那个。重试判定与退避等待也以同一
 * 步预算为准（[isBudgetExhausted] / [clampDelayMs]）。
 *
 * 时钟用注入的 nowMs 驱动（生产传 System.currentTimeMillis），便于 JVM 单测。
 */
internal class StepStreamClock {
    /** 步内首次流尝试开始的时刻（0 = 本步尚未开始流式请求，如非流式路径）。 */
    var streamStartedAtMs: Long = 0L
        private set

    /** 步内首个 chunk 到达的时刻（0 = 未到）：收尾轮 90 秒上限的起算点。 */
    var firstChunkAtMs: Long = 0L
        private set

    /**
     * 每 attempt 开始时调一次；只有步内**首次** attempt 记开始时刻、清首 chunk 时刻。
     *
     * 用显式 [isStepStart] 而不是判断 `attempt == 0`：后者把「步内计数」这个约定藏在实现里，
     * 调用方口径一变（如改成全局计数器）就会静默退化成「永不记时 = 上限失效」。
     */
    fun onAttemptStart(isStepStart: Boolean, nowMs: Long) {
        if (isStepStart) {
            streamStartedAtMs = nowMs
            firstChunkAtMs = 0L
        }
    }

    /** 首个 chunk 到达时记下时刻；步内只记首次到达的那个，重试不再重置。 */
    fun onFirstChunk(nowMs: Long) {
        if (firstChunkAtMs == 0L) firstChunkAtMs = nowMs
    }

    /** 步级流预算是否已耗尽：流时钟未启动时（0）永不耗尽，非流式路径不受影响。 */
    fun isBudgetExhausted(nowMs: Long): Boolean =
        streamStartedAtMs != 0L && nowMs - streamStartedAtMs >= MAX_STREAM_DURATION_MS

    /** 把一次重试等待钳制在步预算剩余量内；流时钟未启动时原样返回。 */
    fun clampDelayMs(delayMs: Long, nowMs: Long): Long {
        if (streamStartedAtMs == 0L) return delayMs
        val remainingMs = MAX_STREAM_DURATION_MS - (nowMs - streamStartedAtMs)
        return delayMs.coerceAtMost(remainingMs.coerceAtLeast(0L))
    }
}

/** 收尾总结是否产出了可见文本：只有非空 Text 段才算，纯思考不算。 */
internal fun wrapUpSummaryHasText(parts: List<UIMessagePart>): Boolean =
    parts.any { it is UIMessagePart.Text && it.text.isNotBlank() }

/** 收尾提醒的 Append 必须带 terminalSummary=true，否则总结请求越不过 maxSteps。 */
internal fun terminalSummaryAppend(notice: UIMessage): StepDecision.Append =
    StepDecision.Append(notice, terminalSummary = true)

/**
 * 步边界合成提醒统一走 user 角色。
 *
 * Claude / Google provider 只取第一条 system 消息作系统指令、其余 system
 * 一律过滤，末尾注入的 system 提醒根本进不了模型请求；user 角色各
 * provider 都透传，与工作区/时间提醒、自动续写提示的既有口径一致。
 */
internal fun syntheticNotice(text: String): UIMessage =
    UIMessage.user(text).copy(isSynthetic = true)

/**
 * 本轮正在积累的助手消息。合成提醒注入后它不再是历史末尾（末尾是
 * user 角色提醒），凡是给助手消息盖 finishedAt、定案工具、取本步
 * 结果的地方都必须按角色/id 找它，不能用 messages.last()——那会
 * 拿到提醒，并把提醒当成工作消息继续合并。
 */
internal fun lastAssistantMessage(messages: List<UIMessage>): UIMessage? =
    messages.lastOrNull { it.role == MessageRole.ASSISTANT }

/** 按 id 取回变换后的同一条消息；找不到时回落到变换前的消息。 */
internal fun messageByIdOrFallback(
    messages: List<UIMessage>,
    id: Uuid,
    fallback: UIMessage,
): UIMessage = messages.lastOrNull { it.id == id } ?: fallback

/**
 * 生成失败时把一条消息里仍 Auto/Pending 的工具落成确定性终态。
 *
 * 系统失败（5xx / 解析失败，与用户无关）不再借用 [ToolApprovalState.Denied] 装——
 * 那会把一次与用户无关的失败持久化成「用户拒绝」，续跑时模型还会据此调整后续行为。
 * 改为保留原审批态、补一个 `generation_failed` 信封：工具根本没跑，失败在生成环节，
 * 模型可在下一轮自行决定是否重发同一调用。已有输出的工具不动（它已经执行完了，
 * 再翻成失败是把成功误标成失败）。
 */
internal fun settleGenerationFailedTools(message: UIMessage, cause: Throwable): UIMessage {
    val newParts = message.parts.map { part ->
        if (part is UIMessagePart.Tool && !part.isExecuted) {
            when (part.approvalState) {
                ToolApprovalState.Auto, ToolApprovalState.Pending, is ToolApprovalState.AutoApproved -> part.copy(
                    output = ToolErrors.partsFor(
                        ToolErrors.GENERATION_FAILED,
                        "Generation failed before this tool could run " +
                            "(${cause.javaClass.simpleName}: ${cause.message.orEmpty()}); " +
                            "the tool was not executed.",
                        hint = "The tool itself did not fail; retry the call in a later turn if still needed.",
                    ),
                )
                else -> part
            }
        } else {
            part
        }
    }
    return if (newParts == message.parts) message else message.copy(parts = newParts)
}

/** Whether a step part is user-visible output (reasoning alone does not count). */
private fun UIMessagePart.isVisibleStepContent(): Boolean = when (this) {
    is UIMessagePart.Text -> text.isNotBlank()
    is UIMessagePart.Tool -> true
    is UIMessagePart.ServerTool -> true
    is UIMessagePart.Image -> url.isNotBlank()
    else -> false
}

/** What a step whose stream ended without a terminal marker needs next. */
internal enum class TruncatedStreamAction { NONE, AUTO_CONTINUE, MARK_INCOMPLETE }

/**
 * Truncation decision for one finished step (pure, unit-testable).
 *
 * A step is truncated when the decoder reported a clean EOF without a protocol
 * terminal marker ([UIMessage.streamTruncated]), or - for producers that emit
 * no Finish chunk at all - when it produced content but no finish reason.
 * Content includes reasoning-only and tool-call steps, not just text: a reply
 * cut off while thinking or while streaming tool arguments is just as
 * incomplete as one cut off mid-sentence, and an empty truncated reply must
 * continue or fail explicitly instead of being recorded as success.
 */
internal fun truncatedStreamAction(
    message: UIMessage,
    newPartsFrom: Int,
    autoContinueCount: Int,
    maxAutoContinue: Int = MAX_AUTO_CONTINUE,
): TruncatedStreamAction {
    val newParts = message.parts.drop(newPartsFrom.coerceIn(0, message.parts.size))
    val hasContent = newParts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            is UIMessagePart.Tool -> true
            is UIMessagePart.ServerTool -> true
            is UIMessagePart.Image -> part.url.isNotBlank()
            else -> false
        }
    }
    // finishReason 为空的兜底不适用于带工具调用的步（恢复旧 truncatedNoFinish 语义）：
    // 部分提供商正常结束也不报 finishReason，带工具的步若因此判断流，工具会被定案为中断、永不执行。
    // 真正的断流由 streamTruncated 标出，仍按截断处理。
    val hasTool = newParts.any { it is UIMessagePart.Tool }
    // 正常 finishReason 却无可见产出（空回复、或只有思考）：同样不能静默记成功，
    // 走自动续写兜底，续写仍空则标未完成。带工具调用的步不算空。
    val hasVisible = newParts.any { it.isVisibleStepContent() }
    val emptyReply = message.finishReason != null && !hasVisible
    val truncated = message.streamTruncated ||
        (message.finishReason == null && hasContent && !hasTool) || emptyReply
    return when {
        !truncated -> TruncatedStreamAction.NONE
        autoContinueCount < maxAutoContinue -> TruncatedStreamAction.AUTO_CONTINUE
        else -> TruncatedStreamAction.MARK_INCOMPLETE
    }
}

/**
 * Settle tool calls from a truncated step as interrupted without executing
 * them: their input may be cut mid-JSON, so they must never reach approval or
 * execution with partial arguments. Only the named calls are touched; tools
 * from earlier steps keep their state.
 */
internal fun settleTruncatedStreamTools(message: UIMessage, toolCallIds: Set<String>): UIMessage {
    if (toolCallIds.isEmpty()) return message
    var changed = false
    val newParts = message.parts.map { part ->
        if (part is UIMessagePart.Tool && part.toolCallId in toolCallIds && !part.isExecuted) {
            changed = true
            part.copy(
                output = ToolErrors.partsFor(
                    ToolErrors.INTERRUPTED,
                    "The model stream ended before this tool call was complete; " +
                        "the tool was not executed.",
                    hint = "Re-issue the tool call with complete arguments if it is still needed.",
                ),
                approvalState = ToolApprovalState.Interrupted(
                    "The model stream ended before this tool call was complete.",
                ),
            )
        } else {
            part
        }
    }
    return if (!changed) message else message.copy(parts = newParts)
}

/**
 * 拒绝输出的分流：只有硬线拦截（安全底线）才返回信封，其余拒绝返回 null 走默认
 * `permission_denied`。
 *
 * 硬线 Denied 的理由里带 UI 用的内部标记（`hardline-ui:v1:<code>|…`）：直接发给模型
 * 会泄漏内部标记、还会被说成「用户拒绝」。此处先过
 * [HardlineCommandGuard.modelFacingReason] 去标记，再以 `hardline_blocked` / abort
 * 成信封，并把稳定分类码放进 `data` 供 UI 识别；无有效标记时原样返回 null。
 */
internal fun deniedToolOutputFor(reason: String): List<UIMessagePart>? {
    val modelReason = HardlineCommandGuard.modelFacingReason(reason)
    if (modelReason == reason) return null
    val code = HardlineCommandGuard.uiReasonCodeFromEncoded(reason)
    return ToolErrors.partsFor(
        ToolErrors.HARDLINE_BLOCKED,
        modelReason,
        extra = code?.let {
            ToolErrors.extraOf(HardlineCommandGuard.HARDLINE_REASON_CODE_FIELD to it)
        }.orEmpty(),
    )
}

/**
 * 续跑路径的硬线重查拒绝：与新发起路径（[deniedToolOutputFor]）同一结论。
 *
 * 错误码必须是 `hardline_blocked`（任何授权都越不过的安全底线），不能是
 * `invalid_argument`——后者会教模型「改改参数再试」，而这条命令永远跑不了。
 * hint 同样不能写「改参重试」，改写「不要经 agent 重试、真有需要去终端外跑」。
 */
internal fun hardlineRejectOutput(reason: String): List<UIMessagePart> {
    val reasonCode = HardlineCommandGuard.reasonCodeForMessage(reason)
    return listOf(
        UIMessagePart.Text(
            ToolErrors.textFor(
                error = ToolErrors.HARDLINE_BLOCKED,
                message = "blocked by safety floor (hardline): $reason. " +
                    "This command cannot run via the agent under any circumstances.",
                hint = "Do not retry this command via the agent. " +
                    "If genuinely needed, run it in a terminal outside the agent.",
                extra = reasonCode?.let {
                    ToolErrors.extraOf(HardlineCommandGuard.HARDLINE_REASON_CODE_FIELD to it)
                }.orEmpty(),
            ),
        ),
    )
}

/**
 * 工具失败输出按异常类型分流：墙钟超时（[TimeoutCancellationException]，预算掐掉）
 * 走 `tool_cancelled_wall_clock` / REQUEST_CANCELLED / abort；其余异常走
 * `tool_failed` / INTERNAL_ERROR / abort。两者 recovery 碰巧都是 abort，
 * 区别在归因：预算掐掉的工具被说成「工具内部出错」会误导模型与排障。
 */
internal fun toolFailureParts(error: Throwable): List<UIMessagePart> =
    when (error) {
        is TimeoutCancellationException -> ToolErrors.partsFor(
            ToolErrors.TOOL_CANCELLED_WALL_CLOCK,
            "Tool cancelled: wall-clock budget exceeded.",
            extra = mapOf("exception" to JsonPrimitive(error.javaClass.simpleName)),
        )
        // IllegalArgumentException/IllegalStateException 是工具参数校验的惯用抛出（"x is required" /
        // "unknown action"）：按 invalid_argument + fix_param 回灌，模型改参后重调即可自纠；
        // 归到 tool_failed/abort 会把「少传参数」说成「工具内部错误」，误导 recovery 决策。
        is IllegalArgumentException, is IllegalStateException -> ToolErrors.partsFor(
            ToolErrors.INVALID_ARGUMENT,
            (error.message ?: error.javaClass.simpleName).take(500),
            extra = mapOf("exception" to JsonPrimitive(error.javaClass.simpleName)),
        )
        else -> ToolErrors.partsFor(
            ToolErrors.TOOL_FAILED,
            (error.message ?: error.javaClass.simpleName).take(500),
            extra = mapOf("exception" to JsonPrimitive(error.javaClass.simpleName)),
        )
    }

/**
 * 一次生成轮回的执行体：把「请求模型 → 审批 → 执行工具 → 回灌」的排序交给 `me.rerere.ai.agent` 的循环，
 * 本类只保留这一层需要的东西 —— 请求组装、输出变换与投递节流、执行前的守卫判定、预算处置与归因计数。
 *
 * 每轮生成一个实例（可变状态都是本轮的）。
 */
// 装配类：参数随执行上下文增长（模型/会话/工具/钩子），拆构造只会把装配关系割裂到多处（同 ChatToolFactory 口径）。
@Suppress("LargeClass", "LongParameterList")
private const val LOOP_HEADLESS_WINDOW = 30

internal class GenerationAgentRun(
    private val context: Context,
    private val json: Json,
    private val toolOutputProcessor: ToolOutputProcessor,
    private val aiLoggingManager: AILoggingManager,
    private val systemPromptBuilder: SystemPromptBuilder,
    private val conversationRepo: ConversationRepository,
    emitter: FlowCollector<GenerationChunk>,
    private val runCtx: GenerationRunContext,
    private val settings: Settings,
    private val model: Model,
    private val execModel: Model,
    private val provider: ProviderSetting,
    private val providerImpl: Provider<ProviderSetting>,
    private val assistant: Assistant,
    private val initialMessages: List<UIMessage>,
    private val memories: List<AssistantMemory>,
    private val tools: List<Tool>,
    private val inputTransformers: List<MessageTransformer>,
    private val outputTransformers: List<OutputMessageTransformer>,
    private val maxSteps: Int,
    private val renderProfile: RenderProfile,
    private val processingStatus: kotlinx.coroutines.flow.MutableStateFlow<String?>,
    private val onRetryDiagnosed: ((FailureDiagnosis) -> Unit)?,
    private val onAfterToolExecution: suspend (List<UIMessage>) -> List<UIMessage>?,
    private val onBeforeModelRequest: suspend () -> Unit,
    /** 用户在生成期间是否排了补充消息（只查不取：消费必须由 turn-end 派发统一做，否则消息会丢）。 */
    private val hasQueuedMessages: () -> Boolean = { false },
    private val isToolAutoApproved: suspend (String, String) -> Boolean,
    private val isToolAutoApprovalEnabled: () -> Boolean = { false },
    private val reviewToolApprovals: suspend (
        history: List<UIMessage>,
        calls: List<UIMessagePart.Tool>,
        tools: List<Tool>,
    ) -> Map<String, ApprovalReview> = { _, _, _ -> emptyMap() },
    private val systemAddendum: String?,
    private val conversationSystemPrompt: String?,
    private val conversationId: Uuid?,
    private val conversationModeInjectionIds: Set<Uuid>,
    private val conversationLorebookIds: Set<Uuid>,
    private val workspaceCwd: String?,
    private val conversationExtraWorkspaceIds: Set<Uuid> = emptySet(),
) : AgentHooks {

    private val emitter = FailureTrackingCollector(emitter)

    private var messages: List<UIMessage> = initialMessages

    private val turnStartMs = android.os.SystemClock.elapsedRealtime()
    private val turnToolOutputChars = java.util.concurrent.atomic.AtomicInteger(0)
    private val outputTransformCache = OutputTransformCache()

    private var lastOutputFlushAtMs = 0L
    private val pendingOutputFlush = PendingOutputFlush<List<UIMessage>>()
    // All persisted assistant messages are baselines, including history before a new user turn.
    private val usageLedger = me.rerere.rikkahub.costguards.CompletedUsageLedger(initialMessages)

    private var loopGuardTripCount = 0
    private var wrapUpInjected = false


    /** 收尾提醒已安排但最终请求尚未开始（工具结果附提醒或步边界注入）。 */
    private var wrapUpFinalRequestPending = false

    /** 最终纯文本总结请求已发出；下一步边界结束本轮。 */
    private var wrapUpFinalRequestInFlight = false

    /**
     * 预算耗尽后进入的收尾轮：不向模型挂任何工具，只能产出一段文字总结。
     * 否则模型可能在这一轮再次发起工具调用（长任务尤其容易），下一次步边界就被硬 Stop，
     * 用户依旧拿不到任何收尾文字。
     */
    private var wrapUpTerminalStep = false

    /** 收尾阶段已经走过的步数（上限 [MAX_WRAP_UP_STEPS]）。 */
    private var wrapUpSteps = 0
    /** 收尾总结请求已发出（prepareStep 里置位）：步边界据此判断总结是否已完成。 */
    private var wrapUpSummaryIssued = false
    /** 收尾总结本步是否产出了可见文本（finishStep 里按本步新段判定）。 */
    private var wrapUpSummaryProducedText = false
    private var tokenBudgetWarnInjected = false
    private var autoContinueCount = 0
    private var imageDowngradeApplied = false

    private var pendingAutoContinue = false

    private val maxStreamRetries = if (settings.enableAutoRetry) settings.responseStreamMaxRetries else 0

    // 本次（重）订阅的状态：与逐块投递判定一一对应
    private var streamAttempt = 0
    private val streamProgress = GenerationStreamProgress()
    /** 单步流式时钟：上限按步计量，重试不再重置（见 [StepStreamClock]）。 */
    private val stepStreamClock = StepStreamClock()
    private var lastStreamApplyAtMs = 0L
    private val pendingStreamChunks = mutableListOf<StreamChunk>()
    // 早止点已判定，但要等「下一条」增量到手才真的结束流（收尾见 guardStopAfterCurrentChunk）
    private var streamGuardStopRequested = false
    private var textRepetitionDetector = OutputRepetitionDetector()
    private var summaryRepetitionDetector = OutputRepetitionDetector()
    private var reasoningRepetitionDetector = newReasoningRepetitionDetector()
    /** 思考流的一次「软信号」额度：首次命中只提醒并重置检测器，二次命中才真正掉流。 */
    private var reasoningRepetitionSoftSignaled = false

    private val retryPolicy = RetryPolicy(
        maxRetries = maxStreamRetries,
        // 只重试「传输类」失败：已收到有意义输出、内容风控、上下文超限、客户端 4xx、取消都不重放
        retryOn = { failure ->
            shouldRetryGenerationStreamFailure(
                failure = failure,
                retryAttempt = streamAttempt.toLong(),
                maxRetries = maxStreamRetries,
                receivedMeaningfulOutput = streamProgress.receivedMeaningfulOutput,
            ) && !stepStreamClock.isBudgetExhausted(System.currentTimeMillis())
        },
        // 重试等待不得把单步总时长推过 15 分钟步预算（服务端 Retry-After 同样钳制）。
        delayFor = { retry ->
            stepStreamClock.clampDelayMs(
                generationStreamRetryDelayMs((retry - 1).toLong()),
                System.currentTimeMillis(),
            ).milliseconds
        },
        // 服务端 Retry-After 优先：失败里带了就按它等，而不是固定退避。
        delayForFailure = { retry, failure ->
            stepStreamClock.clampDelayMs(
                generationStreamRetryDelayMs((retry - 1).toLong(), failure),
                System.currentTimeMillis(),
            ).milliseconds
        },
    )

    private val request: AgentRequest
        get() = AgentRequest(
            provider = providerImpl,
            providerSetting = provider,
            messages = messages,
            tools = tools,
            stream = assistant.streamOutput,
            // 预算收尾最多额外保留一次无工具总结请求；普通轮次仍由 beforeStep 限制在 maxSteps。
            maxSteps = maxSteps + 1,
            retry = retryPolicy,
        )

    /**
     * 驱动一次生成轮回。图片不匹配的失败驱动降级只允许一次：降级后重跑整轮（[messages] 已被剥图，
     * 循环会从同一条助手消息继续）。其余失败按原路径向外抛出，由调用方（生成流程外壳）收尾。
     */
    // 有意 catch Throwable：降级/重试要按失败原因分流；取消用类型判断单独上抛（降级判定本身需要先拿到异常对象，
    // 无法用多 catch 表达顺序）。
    // CyclomaticComplexMethod/NestedBlockDepth：单轮生成的分支由协议差异与降级策略共同决定，拆函数会让同一次失败被多处裁定；
    // ThrowingExceptionFromFinally：收尾阶段必须把已锁存的投递失败上抛，否则会被静默吞掉。
    @Suppress(
        "TooGenericExceptionCaught",
        "InstanceOfCheckForException",
        "CyclomaticComplexMethod",
        "NestedBlockDepth",
        "ThrowingExceptionFromFinally",
    )
    suspend fun start() {
        // 断网时连接要等 connectTimeout（20 秒）才失败、重试提示更晚，期间只有
        // 转圈，用户分不清是排队还是断网。开跑即给可见状态；不拦截请求，
        // 本机/局域网端点无外网时仍照常尝试，首包/重试状态会覆盖这条提示。
        if (!NetworkChangeMonitor.hasUsableNetwork(context)) {
            processingStatus.value = context.getString(R.string.chat_page_offline_sending)
        }
        while (true) {
            val requestStartedAtMs = android.os.SystemClock.elapsedRealtime()
            var skipFinalDelivery = false
            var completedNormally = false
            // 本轮重试计数：每轮 while 迭代开始时重置；失败汇总在 catch 块末尾只记 1 条。
            var retryCount = 0
            var lastRetryCause: Throwable? = null
            try {
                runAgent(request, this).collect { event ->
                    when (event) {
                        is AgentEvent.MessageUpdated -> onMessages(listOf(event.message))
                        is AgentEvent.Retrying -> {
                            processingStatus.value = retryStatusText(
                                context = context,
                                retryNumber = event.attempt.retry.toLong(),
                                maxRetries = maxStreamRetries,
                                failure = event.attempt.cause,
                            )
                            // 每 attempt 不再记 1 条 w：只计数，失败汇总在 catch 块末尾记 1 条。
                            retryCount++
                            lastRetryCause = event.attempt.cause
                            onRetryDiagnosed?.invoke(diagnoseFailure(context, event.attempt.cause))
                        }

                        is AgentEvent.Finished -> {
                            accountCompletedUsage(event.message)
                            runCtx.finishReason = event.message.finishReason ?: runCtx.finishReason
                            if ((event.reason is AgentFinishReason.StreamTruncated ||
                                    event.message.streamTruncated) &&
                                runCtx.abortReason == null
                            ) {
                                runCtx.abortReason = GenerationOutcome.STREAM_TRUNCATED
                            }
                        }
                    }
                }
                completedNormally = true
                return
            } catch (t: Throwable) {
                skipFinalDelivery = emitter.failure != null || t is Error ||
                    isCancellationFailure(t) || t.isFlowTransparencyViolation()
                emitter.throwIfFailed()
                if (t is Error || isCancellationFailure(t)) throw t
                if (t.isFlowTransparencyViolation()) {
                    // Do not attempt recovery emissions on a collector that violated transparency.
                    AppLog.e(TAG, "streamText: event sink broken (flow transparency violation), generation aborted", t)
                    throw t
                }
                runCtx.modelMs += android.os.SystemClock.elapsedRealtime() - requestStartedAtMs
                if (!imageDowngradeApplied &&
                    shouldDowngradeImagesOnFailure(t, t.message.orEmpty()) &&
                    messages.any { msg -> msg.parts.any { part -> part is UIMessagePart.Image } }
                ) {
                    imageDowngradeApplied = true
                    val stripped = stripImagePartsForUnsupportedModel(messages)
                    messages = stripped.messages
                    AppLog.w(
                        TAG,
                        "generateText: model reported images unsupported; retrying once without " +
                            "${stripped.replaced} image part(s)",
                    )
                    processingStatus.value = context.getString(R.string.error_kind_image_unsupported)
                    emitter.emit(GenerationChunk.Messages(messages))
                    continue
                }
                // 服务 5xx、JSON 解析失败、分块合并期异常等：把仍处在 Auto/Pending 的工具落成确定性
                // 的 generation_failed 包络，否则下一轮回放会拿到半截状态的工具 part。审批态保留、
                // 只补输出——借用 Denied 会把系统失败说成「用户拒绝」（见 settleGenerationFailedTools）。
                // 失败定案落在最后一条助手消息上：合成提醒在末尾时
                // messages.last() 是提醒，工具定案会落空。
                val assistantIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
                if (assistantIndex >= 0) {
                    messages = messages.subList(0, assistantIndex) +
                        settleGenerationFailedTools(messages[assistantIndex], t) +
                        messages.subList(assistantIndex + 1, messages.size)
                    emitter.emit(GenerationChunk.Messages(messages))
                }
                // 失败信封已是终态：清掉合并窗口里的旧 pending 快照，否则 finally 的
                // 补齐投递会把比失败信封更旧的消息再发一遍（skipFinalDelivery 只覆盖
                // emitter 已失败/取消/Error 的情况，普通 5xx 不触发）。
                pendingOutputFlush.clear()
                // 本轮重试汇总：只在真重试过时记 1 条（含次数 + 最后错误），
                // 替代原来每 attempt 1 条 w；未重试过的单次失败不另记（调用方
                // ChatServiceSendOps 的 msg-fail 行已留痕）。
                if (retryCount > 0) {
                    AppLog.w(
                        TAG,
                        "streamText: failed after $retryCount ${if (retryCount == 1) "retry" else "retries"} " +
                            "(last error: ${lastRetryCause?.message ?: t.message})",
                        t,
                    )
                }
                throw t
            } finally {
                // 收尾投递：合并窗口里被跳过的最后一批快照补上（审批状态单调回贴）
                if (skipFinalDelivery || emitter.failure != null) pendingOutputFlush.clear()
                try {
                    flushPendingOutput()
                } catch (error: Throwable) {
                    emitter.throwIfFailed()
                    if (error is Error || isCancellationFailure(error)) throw error
                    if (completedNormally) {
                        // 正常结束路径下收尾投递失败 = 最后一批输出丢失：不能按成功收尾，上抛。
                        throw error
                    }
                    // 失败路径下不掩盖原始异常，只记日志（原始异常仍由 catch 块上抛）。
                    AppLog.w(TAG, "flushPendingOutput failed on the failure path", error)
                }
            }
        }
    }

    /** 用户主动停止时的收尾：与正常完成走同一条变换链，让落盘的形状与逐次生成一致 */
    suspend fun finalizeCancellation() {
        // Cancellation can arrive after a request completed but before the loop's
        // next boundary/Finished event accounts it. Partial previews keep the prior
        // stepCount, so this remains idempotent and never bills an interrupted attempt.
        messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let { accountCompletedUsage(it) }
        messages = messages.visualTransformsIncremental(
            transformers = outputTransformers,
            cache = outputTransformCache,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
        )
        messages = messages.onGenerationFinish(
            transformers = outputTransformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
        )
        // finishedAt 盖在最后一条助手消息上，末尾合成提醒不盖。
        val assistantIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (assistantIndex >= 0) {
            messages = messages.subList(0, assistantIndex) + messages[assistantIndex].copy(
                finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
            ) + messages.subList(assistantIndex + 1, messages.size)
        }
        emitter.emit(GenerationChunk.Messages(messages))
    }

    // ── 逐块投递（原 onUpdateMessages）───────────────────────────────────────────

    private suspend fun onMessages(updated: List<UIMessage>) {
        // 循环维护的是本轮的助手消息；历史部分以本层为准
        val last = updated.lastOrNull() ?: return
        val previous = messages
        messages = upsertMessage(previous, last)

        val nowFlushMs = android.os.SystemClock.elapsedRealtime()
        val effectiveFlushWindowMs = (renderProfile.outputFlushIntervalMs * 3L) / 4L
        if (nowFlushMs - lastOutputFlushAtMs >= effectiveFlushWindowMs) {
            lastOutputFlushAtMs = nowFlushMs
            pendingOutputFlush.clear()
            messages = messages
                .transforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                ).mergeApprovalProgress(previous)
            emitter.emit(
                GenerationChunk.Messages(
                    messages.visualTransformsIncremental(
                        transformers = outputTransformers,
                        cache = outputTransformCache,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings,
                    ),
                ),
            )
        } else {
            // 合并窗口内：只记录最新快照，跳过的中间帧由下一次投递或 step 边界/结束时补齐。
            // 审批状态单调：该快照不含本轮写入的审批迁移，回灌时必须回贴，
            // 否则会把 Pending 打回 Auto（审批按钮一闪即没）。
            messages = messages.mergeApprovalProgress(previous)
            pendingOutputFlush.set(messages.mergeApprovalProgress(previous))
        }
    }

    /** Deliver the latest coalesced snapshot through the normal transforms and approval merge. */
    private suspend fun flushPendingOutput() {
        pendingOutputFlush.flush { pending ->
            lastOutputFlushAtMs = android.os.SystemClock.elapsedRealtime()
            messages = pending
                .transforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings,
                ).mergeApprovalProgress(messages)
            emitter.emit(
                GenerationChunk.Messages(
                    messages.visualTransformsIncremental(
                        transformers = outputTransformers,
                        cache = outputTransformCache,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings,
                    ),
                ),
            )
        }
    }

    /** Account each completed request delta; [UIMessage.usage] is already cumulative. */
    private suspend fun accountCompletedUsage(message: UIMessage) {
        val incurred = usageLedger.takeDelta(message) ?: return
        // Each request's full prompt is billable even though later prompts overlap prior context.
        val stepPromptTokens = incurred.promptTokens.coerceAtLeast(0)
        runCtx.promptTokens += stepPromptTokens
        runCtx.completionTokens += incurred.completionTokens.coerceAtLeast(0)
        runCtx.cachedTokens += incurred.cachedTokens.coerceIn(0, stepPromptTokens)
        incurred.cost?.let { stepCost ->
            runCtx.cost += stepCost.coerceAtLeast(0.0)
            runCtx.costReported = true
        }
        emitter.emit(GenerationChunk.UsageIncurred(incurred))
    }

    // ── AgentHooks ────────────────────────────────────────────────────────────

    override suspend fun prepareStep(kernelMessages: List<UIMessage>): StepRequest {
        // 步边界：新建助手消息时把三个重复检测档案换成本步的
        if (messages.lastOrNull()?.role != MessageRole.ASSISTANT ||
            messages.lastOrNull()?.parts?.isEmpty() != false
        ) {
            textRepetitionDetector = OutputRepetitionDetector()
            summaryRepetitionDetector = OutputRepetitionDetector()
            reasoningRepetitionDetector = newReasoningRepetitionDetector()
            reasoningRepetitionSoftSignaled = false
        }
        outputTransformCache.clear()
        turnToolOutputChars.set(0)

        // 收尾轮只挂**只读**工具：让模型还能补一次状态确认再总结；写类/长任务工具一律不挂。
        val stepTools = if (wrapUpTerminalStep) {
            tools.filter { it.name in WRAP_UP_READ_ONLY_TOOLS }
        } else {
            tools
        }
        // 标记总结请求已发出：下一轮步边界据此判断总结是否已完成（供零文本兜底用）。
        if (wrapUpTerminalStep) wrapUpSummaryIssued = true

        // Tool execution can finish after beforeStep has already run. Flush at the
        // final boundary before asking the provider for the next step.
        flushPendingOutput()

        // 生成期间排队的消息**不进本轮上下文**：它是「中途插话」，应在本次回合结束后作为
        // 新的一轮发出（turn-end 的 dispatchNextQueuedMessage → sendMessageNow）。
        // 早先的两种做法都踩过坑：放在 afterToolExecution 会无条件 drain（模型随后 stop 时
        // 消息被吞、没有回复）；放在 prepareStep 虽然能进上下文，但回复并进当前 assistant
        // 消息，UI 上表现为「转圈后停下、没有独立回复」。

        // 清零点：丢弃上一次请求（异常/取消路径可能）遗留的引用命中，避免归属串档
        ProviderKeyAudit.reset()
        val internalMessages = buildList {
            val allowConversationPrompt = assistant.allowConversationSystemPrompt ||
                (conversationId != null && HeadlessConversations.isHeadless(conversationId))
            val effectiveSystemPrompt =
                if (allowConversationPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                    conversationSystemPrompt
                } else {
                    assistant.systemPrompt
                }
            val memoryPrompt = if (assistant.enableMemory) {
                buildMemoryPrompt(memories = memories)
            } else {
                ""
            }
            val recentChatsPrompt = if (assistant.enableRecentChatsReference) {
                buildRecentChatsPrompt(assistant, conversationRepo)
            } else {
                ""
            }
            val toolPrompts = stepTools.map { tool -> tool.systemPrompt(model, messages) }
            val (stableSystem, volatileSystem) = systemPromptBuilder.buildSections(
                assistantPrompt = effectiveSystemPrompt,
                memoryPrompt = memoryPrompt,
                recentChatsPrompt = recentChatsPrompt,
                toolPrompts = toolPrompts,
                systemAddendum = systemAddendum,
                toolNames = stepTools.map { it.name },
            )
            ContextLedger.record(
                context,
                ContextLedgerSnapshot(
                    assistantPrompt = effectiveSystemPrompt.length,
                    memory = memoryPrompt.length,
                    recentChats = recentChatsPrompt.length,
                    toolPrompts = toolPrompts.sumOf { prompt -> prompt.length },
                    addendum = systemAddendum?.length ?: 0,
                    stable = stableSystem.length,
                    volatile = volatileSystem.length,
                    toolCount = stepTools.size,
                    atMs = System.currentTimeMillis(),
                ),
            )
            val systemParts = buildList {
                if (stableSystem.isNotBlank()) add(UIMessagePart.Text(stableSystem))
                if (volatileSystem.isNotBlank()) add(UIMessagePart.Text(volatileSystem))
            }
            if (systemParts.isNotEmpty()) {
                add(UIMessage(role = MessageRole.SYSTEM, parts = systemParts))
            }
            addAll(
                messages
                    .limitContext(assistant.contextMessageLimit)
                    .ageOldToolImages()
                    .withCheckpointCalibration()
                    .mergeCheckpointIntoUserTurn(),
            )
        }.transforms(
            transformers = inputTransformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
            conversationModeInjectionIds = conversationModeInjectionIds,
            conversationLorebookIds = conversationLorebookIds,
            processingStatus = processingStatus,
            workspaceCwd = workspaceCwd,
            conversationExtraWorkspaceIds = conversationExtraWorkspaceIds,
            hasReadableFileTool = stepTools.any { it.name in FILE_READ_TOOL_NAMES }, canReadDocuments = stepTools.any { it.name == "read_document" },
        )

        val params = TextGenerationParams(
            model = if (assistant.streamOutput) model else execModel,
            temperature = assistant.temperature,
            topP = assistant.topP,
            frequencyPenalty = assistant.frequencyPenalty,
            presencePenalty = assistant.presencePenalty,
            maxTokens = assistant.maxTokens,
            maxStreamRetries = maxStreamRetries,
            tools = stepTools,
            reasoningLevel = assistant.reasoningLevel,
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            sessionId = (conversationId ?: Uuid.random()).toString(),
        )
        aiLoggingManager.addLog(
            AILogging.Generation(
                params = params,
                messages = internalMessages,
                providerSetting = provider,
                stream = assistant.streamOutput,
            ),
        )
        onBeforeModelRequest()
        return StepRequest(internalMessages, params, toolsEnabled = !wrapUpTerminalStep)
    }

    // 三条流各一套检测器 + 窗口合并，分支数由协议复杂度决定；拆开会让同一事件被多次裁定。
    @Suppress("CyclomaticComplexMethod")
    override fun interceptStream(chunks: Flow<StreamChunk>): Flow<StreamChunk> = chunks
        .withIdleWatchdog(
            idleMs = assistant.streamIdleTimeoutMs,
            // 首包等超过 60 秒还没到：处理状态从通用“生成中”换成阶段提示，让用户分清
            // 是在排队/prefill 还是卡死；首个 chunk 一到就清除。
            onWaitingFirstChunk = {
                processingStatus.value = context.getString(R.string.chat_page_waiting_first_chunk)
            },
            onFirstChunk = { clearRetryStatus(processingStatus) },
        )
        .trackGenerationStreamProgress(
            progress = streamProgress,
            onMeaningfulOutput = { clearRetryStatus(processingStatus) },
            onNonMeaningfulCompletion = {
                AppLog.w(
                    TAG,
                    "streamText: stream closed after chunks arrived but none contained " +
                        "parseable parts; ending without retry",
                )
            },
        ).takeWhile { chunk ->
            // 守卫在上一条已判定结束：本条起全部丢弃，并让 takeWhile 掐断连接（失控的流不能继续烧 token）
            if (streamGuardStopRequested) return@takeWhile false
            // 墙钟上限：永不结束的流（无限「思考」）只能在这里掐掉，重复检测对它无感。
            // 收尾轮（预算到点后的纯文本总结）单独收紧：这一段没有任何工具，唯一产出是
            // 一段文字，按 15min 上限等下去只会让界面一直转圈。
            // 收尾轮的上限从首个 chunk 到达起算，不含 prefill/TTFT（见 isStreamCapExceeded）。
            // 两个起算时刻都按步计量：重试不再重置（见 StepStreamClock）。
            val nowMs = System.currentTimeMillis()
            stepStreamClock.onFirstChunk(nowMs)
            if (isStreamCapExceeded(wrapUpTerminalStep, nowMs, stepStreamClock.streamStartedAtMs, stepStreamClock.firstChunkAtMs)) {
                AppLog.w(TAG, "streamText: stream exceeded max duration; ending this turn's stream early")
                guardStopAfterCurrentChunk(GenerationOutcome.TIMEOUT)
                return@takeWhile true
            }
            // 输出重复检测：三条轨各自判定；正常结束流（不抛异常）→ 不进重试策略
            val deltaText = when (chunk) {
                is StreamChunk.TextDelta -> chunk.text
                is StreamChunk.ReasoningDelta -> chunk.text
                else -> null
            }
            val detector = when (chunk) {
                is StreamChunk.TextDelta -> textRepetitionDetector
                is StreamChunk.ReasoningDelta ->
                    if (chunk.reasoningType == ReasoningType.SUMMARY_TEXT) summaryRepetitionDetector else reasoningRepetitionDetector
                else -> null
            }
            if (deltaText != null && detector != null && detector.feed(deltaText)) {
                val streamKind = when (detector) {
                    reasoningRepetitionDetector -> "reasoning"
                    summaryRepetitionDetector -> "summary"
                    else -> "text"
                }
                // tripDetail = 匹配到的「片段长度 × 重复次数」：真失控与长上下文里反复引用同一固定短语
                // （误触发）只有这个数能分开，光一句「检测到重复」没法复盘。
                val detail = detector.tripDetail()
                if (detector === reasoningRepetitionDetector && !reasoningRepetitionSoftSignaled) {
                    // 思考流首次命中只记软信号并重置检测器：正常思考引用同一片段极常见，
                    // 直接掉流会让整条回复提前结束。二次命中才按失控处理。
                    reasoningRepetitionSoftSignaled = true
                    reasoningRepetitionDetector = newReasoningRepetitionDetector()
                    AppLog.w(
                        TAG,
                        "streamText: repetition suspected in reasoning stream ($detail); " +
                            "soft signal, stream continues",
                    )
                } else {
                    AppLog.w(
                        TAG,
                        "streamText: runaway repetition detected in $streamKind stream " +
                            "($detail); ending this turn's stream early",
                    )
                    guardStopAfterCurrentChunk(GenerationOutcome.LOOP_GUARD)
                }
            }
            true
        }.coalesceStreamDeltas(renderProfile.streamApplyIntervalMs)

    /**
     * 早止点的收尾：登记归因，并把「结束流」推迟到下一条增量。
     *
     * 不在本条就返回 false：takeWhile 会把「判定为 false 的那一条」一起丢掉，而那半截增量是已经收到的
     * 内容 —— 思考卡缺的就是这一条。代价只有一条：下一条（按定义是重复段本身，没有新信息）被丢掉，
     * 连接依旧立刻掐断、不继续烧 token。
     *
     * 归因不覆盖已有值：墙钟 / token 预算 / 工具循环保护先写的那条更贴近本轮真正的终点。
     */
    private fun guardStopAfterCurrentChunk(outcome: GenerationOutcome) {
        streamGuardStopRequested = true
        if (runCtx.abortReason == null) runCtx.abortReason = outcome
    }

    override suspend fun onStreamAttemptReset(attempt: Int, isStepStart: Boolean) {
        // 诊断（只观测）：重试会清空未投递的缓冲 —— 若这里有内容，说明该 attempt 已生成的
        // 内容被丢弃。用户报过「思考开头/正文末尾断掉」，这是最可疑的一处。
        if (pendingStreamChunks.isNotEmpty()) {
            val textChars =
                pendingStreamChunks.filterIsInstance<StreamChunk.TextDelta>().sumOf { it.text.length }
            val reasoningChars =
                pendingStreamChunks.filterIsInstance<StreamChunk.ReasoningDelta>().sumOf { it.text.length }
            AppLog.w(
                TAG,
                "stream-attempt-reset attempt=$attempt dropped=${pendingStreamChunks.size} " +
                    "chunks (text=$textChars chars, reasoning=$reasoningChars chars)",
            )
        } else {
            AppLog.i(TAG, "stream-attempt-reset attempt=$attempt (buffer empty)")
        }
        streamAttempt = attempt
        streamProgress.reset()
        // 步级流时钟只在步内首次 attempt 记时：重试不再重置开始时刻与首 chunk 时刻
        // （见 StepStreamClock），否则每 attempt 各拿满 15 分钟。
        stepStreamClock.onAttemptStart(isStepStart, System.currentTimeMillis())
        lastStreamApplyAtMs = 0L
        pendingStreamChunks.clear()
        streamGuardStopRequested = false
    }

    /**
     * 审批决策：先查硬线（任何授权都越不过），再按声明判定；需要审批且本轮未被「总是允许」
     * 覆盖时翻成 Pending。每次都是**新鲜**读取，避免刚授予的许可被上一刻的快照漏掉。
     */
    override suspend fun decideApproval(tool: UIMessagePart.Tool, declaredApproval: Boolean): ToolApprovalState {
        // 已预审放行但还没执行：等待期间关掉开关（或类别不再可预审）就恢复人工确认。
        // 续跑时每个未执行工具都会重新走到这里，撤销因此不需要额外通道。
        if (tool.approvalState is ToolApprovalState.AutoApproved) {
            // 硬线不因预审放行而豁免：续跑时同样先过硬线（执行前守卫还有一层）
            val hardlineReason = HardlineCommandGuard.checkTool(tool.toolName, tool.input)
            if (hardlineReason != null) {
                AppLog.w(TAG, "hardline-blocked ${tool.toolName}: $hardlineReason")
                val modelMessage =
                    "blocked by safety floor (hardline): $hardlineReason. " +
                        "This command cannot run via the agent under any " +
                        "circumstances. If the user genuinely needs it, they " +
                        "should run it themselves in a terminal outside the agent."
                return ToolApprovalState.Denied(HardlineCommandGuard.encodeUiReason(hardlineReason, modelMessage))
            }
            val revoked = revokeAutoApprovalIfNeeded(tool, isToolAutoApprovalEnabled())
            if (revoked != tool.approvalState) {
                AppLog.i(TAG, "approval-auto-revoked ${tool.toolName}: back to Pending for user confirmation")
            }
            return revoked
        }
        val diagnostic =
            "approval-check ${tool.toolName}: declared=$declaredApproval " +
                "state=${tool.approvalState} available=${tools.size}"
        if (declaredApproval) AppLog.i(TAG, diagnostic) else AppLog.d(TAG, diagnostic)
        val hardlineReason = HardlineCommandGuard.checkTool(tool.toolName, tool.input)
        if (hardlineReason != null && tool.approvalState is ToolApprovalState.Auto) {
            AppLog.w(TAG, "hardline-blocked ${tool.toolName}: $hardlineReason")
            QaEventLogger.emit(
                event = "hardline_blocked",
                fields = mapOf("tool" to tool.toolName, "stage" to "decide", "reason" to hardlineReason),
            )
            val modelMessage =
                "blocked by safety floor (hardline): $hardlineReason. " +
                    "This command cannot run via the agent under any " +
                    "circumstances. If the user genuinely needs it, they " +
                    "should run it themselves in a terminal outside the agent."
            return ToolApprovalState.Denied(HardlineCommandGuard.encodeUiReason(hardlineReason, modelMessage))
        }
        if (declaredApproval && tool.approvalState is ToolApprovalState.Auto) {
            if (isSafeToolOutputRead(tool.toolName, tool.input)) {
                AppLog.i(TAG, "approval-auto ${tool.toolName}: safe /tool_outputs/ read auto-approved")
                return ToolApprovalState.Auto
            }
            return if (isToolAutoApproved(tool.toolName, tool.input)) {
                AppLog.i(TAG, "approval-auto ${tool.toolName}: auto-approved, running without prompt")
                ToolApprovalState.Auto
            } else {
                AppLog.i(TAG, "approval-pending ${tool.toolName}: marked Pending, waiting for user")
                QaEventLogger.emit(
                    event = "approval_pending",
                    fields = mapOf("tool" to tool.toolName, "declared_approval" to declaredApproval),
                )
                ToolApprovalState.Pending
            }
        }
        return tool.approvalState
    }

    /**
     * 快速模型预审：只送可预审类别（见 isToolApprovalReviewEligible），
     * 其余直接留给人工确认。预审失败/超时由注入方收敛为「未放行」，这里再兜一层，
     * 保证任何异常都只是多一次人工确认，不打断生成。
     */
    override suspend fun reviewApprovals(
        message: UIMessage,
        calls: List<UIMessagePart.Tool>,
    ): Map<String, ApprovalReview> {
        if (!isToolAutoApprovalEnabled()) return emptyMap()
        val eligible = calls.filter {
            me.rerere.rikkahub.data.ai.tools.isToolApprovalReviewEligible(it.toolName, it.input)
        }
        if (eligible.isEmpty()) return emptyMap()
        processingStatus.value = context.getString(R.string.chat_page_tool_auto_approval_reviewing)
        return try {
            // 历史以本层为准（含本轮助手消息的最新形态），与 onMessages 的口径一致
            val history = messages.filter { it.id != message.id } + message
            runCatching { reviewToolApprovals(history, eligible, tools) }
                .getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    AppLog.w(TAG, "tool approval review failed; keeping calls pending", e)
                    emptyMap()
                }
        } finally {
            processingStatus.value = null
        }
    }

    /**
     * 执行前守卫：循环签名（键序/空白归一后比对）→ 参数解析 → 工具可用性 → 面包屑 → 墙钟预算。
     * 判定必须发生在执行之前，拦截时注入结构化包络让模型改道。
     */
    override suspend fun beforeToolCall(
        tool: UIMessagePart.Tool,
        parsedArgs: JsonElement?,
        scope: ToolCallScope,
    ): ToolCallOutcome {
        // 续跑路径也要再过一次硬线：老库里持久化成 Approved 的调用不能绕过安全底线
        val resumeHardlineReason = HardlineCommandGuard.checkTool(tool.toolName, tool.input)
        if (resumeHardlineReason != null) {
            AppLog.w(TAG, "generateText: resume-path hardline re-check blocked ${tool.toolName}: $resumeHardlineReason")
            QaEventLogger.emit(
                event = "hardline_blocked",
                fields = mapOf("tool" to tool.toolName, "stage" to "resume", "reason" to resumeHardlineReason),
            )
            return ToolCallOutcome.Reject(hardlineRejectOutput(resumeHardlineReason))
        }
        // 用户/硬线拒绝的包络在循环之外已成型（Denied/Answered 分支），这里只处理要执行的那些
        val signature = LoopGuard.signature(toolName = tool.toolName, input = tool.input, parsedArgs = parsedArgs)
        val turnStartIndex = messages.indexOfLast { it.role == MessageRole.USER && !it.isSynthetic }
        // 无真实 user 消息（headless/自动任务，历史里只有 synthetic 注入）时 turnStartIndex=-1，
        // subList(0,size) 会把全部历史算进「本轮」→ 3 次即误报 loop_detected。
        // 改为只取最近 LOOP_HEADLESS_WINDOW 条：保留近程死循环保护，又不受全历史污染。
        val turnSlice = if (turnStartIndex < 0) {
            messages.takeLast(LOOP_HEADLESS_WINDOW)
        } else {
            messages.subList(turnStartIndex + 1, messages.size)
        }
        val priorCalls = turnSlice.flatMap { msg ->
            val epochMs = (msg.finishedAt ?: msg.createdAt)
                .toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
            msg.parts.filterIsInstance<UIMessagePart.Tool>()
                .filter { it.isExecuted }
                .map { PriorToolCall(it.toolName, LoopGuard.signatureOf(json, it.toolName, it.input), epochMs) }
        }
        val loopDecision = LoopGuard.evaluate(
            priorCalls = priorCalls,
            toolName = tool.toolName,
            signature = signature,
            nowMs = System.currentTimeMillis(),
        )
        if (loopDecision.block) {
            loopGuardTripCount++
            AppLog.w(
                TAG,
                "generateText: loop-guard tripped on $signature (${loopDecision.priorOccurrences + 1} repeat, " +
                    "trip #$loopGuardTripCount this turn); injecting bail-out envelope",
            )
            return ToolCallOutcome.Intercept(
                listOf(
                    UIMessagePart.Text(
                        json.encodeToString(
                            ToolErrors.envelopeFor(
                                error = "loop_detected",
                                message = "Loop detected: repeated identical tool calls without progress",
                                hint = "You have already called ${tool.toolName} with identical arguments " +
                                    "${loopDecision.priorOccurrences} time(s) in this turn without making progress. " +
                                    "Stop retrying. Either: (a) change the args meaningfully, (b) try a different " +
                                    "tool that addresses the underlying request, or (c) hand back to the user with " +
                                    "what you have so far. Examples: for 'search X in chrome' use " +
                                    "open_url(\"https://www.google.com/search?q=X\") instead of fighting Chrome's " +
                                    "URL bar via set_text; for terminal tasks use termux_run_command instead of " +
                                    "typing into Termux.",
                            ),
                        ),
                    ),
                ),
            )
        }
        if (parsedArgs == null) {
            AppLog.w(TAG, "tool ${tool.toolName} args failed to parse (likely truncated stream)")
            return ToolCallOutcome.InvalidArgs
        }
        val toolDef = tools.find { it.name == tool.toolName }
        if (toolDef == null) {
            AppLog.w(TAG, "tool ${tool.toolName} not found among ${tools.size} tools available this turn")
            return ToolCallOutcome.Intercept(
                listOf(
                    UIMessagePart.Text(
                        json.encodeToString(
                            ToolErrors.envelopeFor(
                                error = "tool_not_found",
                                message = "Tool '${tool.toolName}' was called but is not among the tools available this turn.",
                                hint = "Call get_tool_schema with the exact tool name, then retry.",
                                extra = ToolErrors.extraOf(
                                    "tools_available_this_turn" to JsonPrimitive(
                                        tools.joinToString(", ") { it.name }.take(1500),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }
        if (me.rerere.rikkahub.BuildConfig.DEBUG) {
            AppLog.i(TAG, "generateText: executing tool ${toolDef.name} with args: ${redactSecrets(parsedArgs)}")
        }
        val remainingMs = ToolRuntimeLimits.turnBudgetMs -
            (android.os.SystemClock.elapsedRealtime() - turnStartMs)
        val wrapUpGraceMs = wrapUpGraceMsForBudget(ToolRuntimeLimits.turnBudgetMs)
        if (wrapUpInjected || remainingMs <= wrapUpGraceMs) {
            // 软预算：不再启动新工具。结果里先留一条持久的未执行记录，
            // 收尾提示附在末尾；下一轮剥掉提示后工具仍是明确未执行，
            // 不会被当成执行中途中断。随后 beforeStep 追加无工具总结请求。
            wrapUpInjected = true
            wrapUpTerminalStep = true
            wrapUpFinalRequestPending = true
            AppLog.w(TAG, "generateText: ${toolDef.name} skipped — entering wrap-up window (${remainingMs}ms left)")
            return ToolCallOutcome.Intercept(
                wrapUpInterceptToolOutput(context.resources.getString(R.string.ai_wrap_up_notice)),
            )
        }
        // 真正放行执行前才落「已开始执行」面包屑：被拦截的工具从未开始，
        // 不能带这个标记；进程被杀后重放时靠它识别起过手但无输出的工具。
        scope.publish(tool.copy(executionStartedAt = System.currentTimeMillis()))
        return ToolCallOutcome.Execute(
            // 已开始的工作给足最小完成窗口后必须真正跑完（见 MIN_TOOL_COMPLETION_MS）；超预算后的收尾由 beforeStep 负责。
            timeout = (remainingMs + wrapUpGraceMs).coerceAtLeast(MIN_TOOL_COMPLETION_MS).milliseconds,
            context = AuditContext(
                conversationId = conversationId?.toString(),
                modelId = model.modelId,
                assistantId = assistant.id.toString(),
                source = "ai-tool",
            ),
        )
    }

    /** 工具失败/被墙钟掐掉的包络：错误码 + 截断后的简述，不把整段栈回灌给模型 */
    override suspend fun toolFailureOutput(tool: UIMessagePart.Tool, error: Throwable): List<UIMessagePart> {
        AppLog.w(TAG, "tool ${tool.toolName} threw", error)
        return toolFailureParts(error)
    }

    /**
     * 拒绝输出的分流：硬线拦截（安全底线）走 `hardline_blocked` 信封（去 UI 内部标记），
     * 其余拒绝返回 null、由循环落默认 `permission_denied` 信封。
     */
    override suspend fun deniedToolOutput(tool: UIMessagePart.Tool, reason: String): List<UIMessagePart>? =
        deniedToolOutputFor(reason)

    /** 执行成功、写回之前：脱敏 → 审批出处 → 超限落盘 + 预览/摘要 */
    override suspend fun processToolOutput(
        tool: UIMessagePart.Tool,
        output: List<UIMessagePart>,
    ): List<UIMessagePart> {
        conversationId?.let { convId ->
            me.rerere.rikkahub.data.ai.tools.ExternalWebTaint
                .markIfWebTool(convId, tool.toolName)
        }
        val hasShellAccess = tools.any { it.name == "workspace_shell" }
        val maskedResult = toolOutputProcessor.maskToolOutput(output)
        val turnBudget = (settings.toolOutputMaxChars * 3).coerceAtLeast(24_000)
        val overTurnBudget = turnToolOutputChars.get() >= turnBudget
        val effectiveMaxChars =
            if (overTurnBudget ||
                tool.toolName in assistant.toolOutputCompactTools ||
                tool.toolName in assistant.toolOutputDigestTools
            ) {
                settings.toolOutputCompactMaxChars
            } else {
                settings.toolOutputMaxChars
            }
        val processed = toolOutputProcessor.maybeTruncateToolOutput(
            tool.toolCallId,
            appendApprovalProvenance(maskedResult, tool.approvalState),
            hasShellAccess,
            effectiveMaxChars,
            if (tool.toolName in assistant.toolOutputDigestTools) {
                assistant.toolOutputDigestKeywords
            } else {
                null
            },
            toolName = tool.toolName,
        )
        val addedChars = processed.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length }
        turnToolOutputChars.addAndGet(addedChars)
        return processed
    }

    /**
     * 步边界处置：补齐上一轮流式期间被合并掉的输出变换 → 预算与守卫计数 → 压缩历史与队列消息注入
     * → 断流续写重发。判定顺序与原来一致（先补快照，再判预算，最后决定要不要重发本步）。
     */
    // 步前决策是一条线性清单（预算/续写/循环/注入），拆分会把同一份口径割裂成多段并增加每次请求的往返。
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    override suspend fun beforeStep(step: StepContext): StepDecision {
        // The preceding request (and its tools) has completed before this boundary.
        step.messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let { accountCompletedUsage(it) }
        runCtx.steps = step.stepIndex + 1
        outputTransformCache.clear()
        flushPendingOutput()
        // 收尾总结已发出但零文本：补一行兜底，避免用户只看到提醒、看不到总结。
        appendWrapUpFallbackIfEmpty()

        val elapsedMs = android.os.SystemClock.elapsedRealtime() - turnStartMs

        if (wrapUpFinalRequestInFlight) {
            // 总结那一步已经产出：正常结束。不再标成「被预算砍断」——
            // 否则界面会显示超时中断，而用户实际看到的是完整总结。
            // 总结流本身被截断时例外：仍按未完成收尾，不记成功。
            return StepDecision.Stop(completedOrTruncated(pendingAutoContinue, messages))
        }
        if (wrapUpFinalRequestPending) {
            wrapUpFinalRequestPending = false
            wrapUpFinalRequestInFlight = true
            // 工具结果本身带有提醒；重新发同一步，进入收尾模式（仅只读工具）。
            // terminalSummary=true：即使已经撞上 maxSteps，也放行这一次总结请求。
            return StepDecision.RetryCurrentStep(terminalSummary = true)
        }
        if (wrapUpTerminalStep) {
            // 收尾阶段步数上限：防止模型借着只读工具一直查下去。
            wrapUpSteps += 1
            if (wrapUpSteps > MAX_WRAP_UP_STEPS) {
                AppLog.w(TAG, "generateText: wrap-up step limit ($MAX_WRAP_UP_STEPS) reached; ending turn")
                return StepDecision.Stop(completedOrTruncated(pendingAutoContinue, messages))
            }
        }

        if (step.stepIndex > 0) {
            // 优雅收尾：预算进入宽限窗口时注入一次性收尾指令（合成消息落库展示，
            // 带预算模板标记，新一轮开始前剥离，不残留进后续请求）
            val turnBudgetMs = ToolRuntimeLimits.turnBudgetMs
            val remainingBudgetMs = turnBudgetMs - elapsedMs
            val wrapUpGraceMs = wrapUpGraceMsForBudget(turnBudgetMs)
            if (remainingBudgetMs in 1..wrapUpGraceMs && !wrapUpInjected) {
                AppLog.w(TAG, "generateText: turn budget nearly exhausted (${remainingBudgetMs}ms left); injecting wrap-up reminder")
                return appendWrapUpSystemNotice()
            }
            if (elapsedMs > ToolRuntimeLimits.turnBudgetMs) {
                // 预算已耗尽：步边界是按步采样的，一次长工具执行就可能整段跨过宽限窗口，
                // 此时若直接 Stop，用户看到的是一次没有任何总结的硬切断。这里补一次收尾生成机会，
                // 且整轮只补一次（wrapUpInjected 已置位时不再续命）。
                when (budgetExhaustedAction(wrapUpInjected, wrapUpTerminalStep)) {
                    BudgetExhaustedAction.INJECT_WRAP_UP_NOTICE -> {
                        AppLog.w(TAG, "generateText: turn budget exhausted at step #${step.stepIndex}; injecting wrap-up reminder for a final reply")
                        return appendWrapUpSystemNotice()
                    }
                    BudgetExhaustedAction.END_AS_COMPLETED -> {
                        // 收尾已触发：终端总结步无工具，总结已产出（或零文本兜底已补行说明），
                        // 本轮按正常收尾结束，不再标成超时中断。落到后面的 Continue，由循环
                        // 的 canFinishTurn 正常结束；模型若继续幻觉调工具，由收尾步数上限兜底。
                        AppLog.w(TAG, "generateText: wall-clock cap (${ToolRuntimeLimits.turnBudgetMs}ms) hit at step #${step.stepIndex} after wrap-up; ending as completed")
                    }
                    BudgetExhaustedAction.HARD_STOP_TIMEOUT -> {
                        AppLog.w(TAG, "generateText: wall-clock cap (${ToolRuntimeLimits.turnBudgetMs}ms) hit at step #${step.stepIndex}; force-ending turn")
                        runCtx.abortReason = GenerationOutcome.TIMEOUT
                        return StepDecision.Stop(AgentFinishReason.BudgetExhausted(AgentFinishReason.Kind.WALL_CLOCK))
                    }
                }
            }
            if (assistant.tokenBudgetSoftCap != null || assistant.tokenBudgetHardCap != null) {
                val budgetStatus = TokenBudgetTracker.classify(
                    TokenBudgetTracker.aggregateMessages(messages),
                    assistant.tokenBudgetSoftCap,
                    assistant.tokenBudgetHardCap,
                )
                val overHard = budgetStatus == TokenBudgetTracker.BudgetStatus.OVER_HARD
                val overSoft = budgetStatus == TokenBudgetTracker.BudgetStatus.WARN
                when {
                    (overSoft || overHard) && !tokenBudgetWarnInjected -> {
                        tokenBudgetWarnInjected = true
                        AppLog.w(TAG, "generateText: token budget crossed (overHard=$overHard); injecting wrap-up reminder")
                        // 与时间预算同款：提醒带 terminalSummary，工具禁用，下一边界硬停前
                        // 模型至少有一次无工具总结机会。
                        return appendTerminalSummaryNotice(
                            oneTurnNotice(context.resources.getString(R.string.ai_token_budget_notice)),
                        )
                    }

                    overHard -> {
                        AppLog.w(TAG, "generateText: token budget still over hard cap at step #${step.stepIndex}; force-ending turn")
                        runCtx.abortReason = GenerationOutcome.TOKEN_BUDGET
                        return StepDecision.Stop(AgentFinishReason.BudgetExhausted(AgentFinishReason.Kind.TOKEN_BUDGET))
                    }
                }
            }
            if (loopGuardTripCount >= MAX_LOOP_GUARD_TRIPS_PER_TURN) {
                // 先给一次无工具总结机会，再停；总结已给过时直接停。
                if (!wrapUpInjected) {
                    AppLog.w(TAG, "generateText: loop-guard tripped $loopGuardTripCount times this turn; injecting wrap-up reminder for a final reply")
                    return appendTerminalSummaryNotice(
                        oneTurnNotice(context.resources.getString(R.string.ai_final_summary_notice)),
                    )
                }
                AppLog.w(TAG, "generateText: loop-guard tripped $loopGuardTripCount times this turn; force-ending")
                runCtx.abortReason = GenerationOutcome.LOOP_GUARD
                return StepDecision.Stop(AgentFinishReason.BudgetExhausted(AgentFinishReason.Kind.LOOP_GUARD))
            }
            if (pendingAutoContinue) {
                pendingAutoContinue = false
                autoContinueCount++
                AppLog.w(
                    TAG,
                    "generateText: reply ended without finish reason; auto-continuing ($autoContinueCount/$MAX_AUTO_CONTINUE)",
                )
                val prompt = oneTurnNotice(context.resources.getString(R.string.ai_auto_continue_prompt))
                messages += prompt
                return StepDecision.RetryCurrentStep(inject = prompt)
            }
        }
        // 混合态保护：最后一条消息仍有 Pending 工具、又没有可续跑的调用时，不能再发起生成
        // （否则会把那条助手消息孤立掉，用户审批后无法接上）
        if (step.pendingTools.isEmpty() &&
            messages.lastOrNull()?.parts?.any { p -> p is UIMessagePart.Tool && p.isPending } == true
        ) {
            AppLog.i(TAG, "generateText: last message has Pending tools; waiting for approval, not regenerating")
            return StepDecision.Stop(
                AgentFinishReason.AwaitingApproval(
                    messages.last().getTools().filter { it.isPending }.mapTo(LinkedHashSet()) { it.toolCallId },
                ),
            )
        }
        // 用户在生成期间排队了补充消息：当前 step（工具执行完 / 一步回复完）已到边界。
        // 不再继续下一 step，让 turn-end 的 dispatchNextQueuedMessage 把它作为**新一轮**发出
        // —— 既不等整轮跑完，也不打断正在执行的工具（能走到这个边界时工具都已收尾）。
        // ⚠ 只查不取：这里如果 drain，模型随后 stop 时消息会被吞没、永远没有回复；
        //   消费统一由 turn-end 派发做。
        // ⚠ 必须 `step.pendingTools.isEmpty()`：本轮刚发起的工具还没执行时不能停，
        //   否则它会被标成 interrupted_before_execution（用户侧现象：工具卡「已拒绝 / 有打断提示」）。
        //   未完成不要打断 —— 工具全部跑完才收尾。
        if (step.stepIndex > 0 && step.pendingTools.isEmpty() && hasQueuedMessages()) {
            AppLog.i(
                TAG,
                "generateText: queued message pending at step boundary #${step.stepIndex}; ending turn so it is sent as a new one",
            )
            return StepDecision.Stop(completedOrTruncated(pendingAutoContinue, messages))
        }
        // 步数上限后同样先给一次无工具总结机会，再停；收尾已注入时直接停。
        if (step.stepIndex >= maxSteps && !wrapUpTerminalStep) {
            if (!wrapUpInjected) {
                AppLog.w(TAG, "generateText: step limit reached at step #${step.stepIndex}; injecting wrap-up reminder for a final reply")
                return appendTerminalSummaryNotice(
                    oneTurnNotice(context.resources.getString(R.string.ai_final_summary_notice)),
                )
            }
            return StepDecision.Stop(AgentFinishReason.StepLimitReached)
        }
        return StepDecision.Continue
    }

    /**
     * 通用收尾提醒：把提醒同时写进两份历史（AgentLoop 的 Append 只更新它自己的历史；
     * prepareStep 从本类 messages 构建请求），并标记本轮已进入无工具收尾，
     * 让这次总结请求越过 maxSteps、且不再挂工具。
     */
    private fun appendTerminalSummaryNotice(notice: UIMessage): StepDecision.Append {
        wrapUpInjected = true
        wrapUpTerminalStep = true
        // AgentLoop 的 Append 会更新自己的历史；prepareStep 还会从本类 messages 构建请求，
        // 两份历史都同步才能确保 provider 实际收到收尾提醒。
        messages = messages + notice
        // AgentLoop 会放行这一次带 terminalSummary 标记的收尾请求。
        return terminalSummaryAppend(notice)
    }

    private fun appendWrapUpSystemNotice(): StepDecision.Append =
        appendTerminalSummaryNotice(
            oneTurnNotice(context.resources.getString(R.string.ai_wrap_up_notice)),
        )

    /**
     * 收尾总结零文本时的兜底：总结流可能只产出思考、或在首个文本增量前被掐断，
     * 此时用户只看到提醒、看不到总结。补一行说明，避免静默。
     * 只看总结本步是否产出文本（[wrapUpSummaryProducedText]），不看整条助手消息。
     */
    private suspend fun appendWrapUpFallbackIfEmpty() {
        if (!wrapUpTerminalStep || !wrapUpSummaryIssued || wrapUpSummaryProducedText) return
        val index = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (index < 0) return
        val last = messages[index]
        val fallback = UIMessagePart.Text(context.resources.getString(R.string.ai_wrap_up_empty_fallback))
        messages = messages.subList(0, index) + last.copy(parts = last.parts + fallback) +
            messages.subList(index + 1, messages.size)
        emitter.emit(GenerationChunk.Messages(messages))
    }

    override suspend fun afterToolExecution(step: StepContext) {
        // AgentLoop 调用此边界时，工具结果刚写回助手消息；此时还没有发出下一次模型请求。
        val hasCompletedTool = step.messages.lastOrNull()?.getTools()?.any { it.isExecuted } == true
        if (!hasCompletedTool) return
        outputTransformCache.clear()
        flushPendingOutput()
        attachTurnBudgetHint()
        onAfterToolExecution(messages)?.let { compactedMessages ->
            AppLog.i(TAG, "generateText: replacing request history after tool execution")
            messages = compactedMessages
        }
    }

    /** 收尾提醒已挂起时跳过本轮生成，把唯一一次总结留给下一轮 [beforeStep]。 */
    override fun deferGeneration(): Boolean = wrapUpFinalRequestPending

    /**
     * 工具使用预算提醒：一律附到**最后一次工具结果**里，不插会话消息、不额外发起一步。
     *
     * 文案只看当前剩余时间（无状态、无档位）：
     * - 未进宽限窗：附「预算剩余约 N 分钟」；
     * - 进入宽限窗：附收尾指令并转入无工具总结步（[wrapUpInjected] 去重，整轮一次）。
     * 真正的越界防护是拦新工具的宽限窗与总结步，提醒只是给模型的情报。
     */
    private fun attachTurnBudgetHint() {
        if (wrapUpInjected) return
        val elapsedMs = android.os.SystemClock.elapsedRealtime() - turnStartMs
        val turnBudgetMs = ToolRuntimeLimits.turnBudgetMs
        val remainingMs = (turnBudgetMs - elapsedMs).coerceAtLeast(0L)
        val wrapUpGraceMs = wrapUpGraceMsForBudget(turnBudgetMs)
        val remainingMinutes = (remainingMs / 60_000L).toInt().coerceAtLeast(1)
        val inWrapUp = remainingMs <= wrapUpGraceMs
        val hintText = budgetHintText(
            if (inWrapUp) {
                context.resources.getString(R.string.ai_wrap_up_notice)
            } else {
                context.resources.getString(R.string.ai_budget_remaining_notice, remainingMinutes)
            },
        )
        val hint = UIMessagePart.Text(hintText)
        var attached = false
        messages = messages.mapIndexed { index, message ->
            if (index != messages.lastIndex) return@mapIndexed message
            val parts = message.parts.toMutableList()
            val toolIndex = parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
            if (toolIndex < 0) return@mapIndexed message
            val tool = parts[toolIndex] as UIMessagePart.Tool
            parts[toolIndex] = tool.copy(output = tool.output + hint)
            attached = true
            message.copy(parts = parts)
        }
        if (!attached) return
        if (inWrapUp) {
            wrapUpInjected = true
            wrapUpTerminalStep = true
            wrapUpFinalRequestPending = true
            AppLog.w(TAG, "generateText: turn budget nearly exhausted; hint attached to the last tool result")
        }
    }

    /** 一步生成结束：可视化变换 + 收尾变换 + 断流判定 */
    override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage {
        messages = upsertMessage(messages, message)
        // 记下收尾总结本步是否产出了可见文本：只看本步的新段（newPartsFrom 起），
        // 不看整条助手消息（前面步骤的工具/文本不能算作总结）。
        if (wrapUpTerminalStep) {
            wrapUpSummaryProducedText = message.parts.drop(newPartsFrom)
                .any { it is UIMessagePart.Text && it.text.isNotBlank() }
        }
        messages = messages.visualTransformsIncremental(
            transformers = outputTransformers,
            cache = outputTransformCache,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
        )
        messages = messages.onGenerationFinish(
            transformers = outputTransformers,
            context = context,
            model = model,
            assistant = assistant,
            settings = settings,
        )
        // 断流处置：正文/纯思考/工具调用/空回复截断都走同一判定。先定案本步
        // 未执行的工具（半截参数绝不进审批执行），再决定续写还是标未完成；
        // 续写再截断时 autoContinueCount 已达上限，落 MARK_INCOMPLETE 明确
        // 标未完成并记 STREAM_TRUNCATED 归因，不静默记成功。已有显式中止
        // 归因（墙钟/循环保护）时不再续写，归因也不被覆盖。
        val action = truncatedStreamAction(message, newPartsFrom, autoContinueCount)
        val effectiveAction = when {
            action == TruncatedStreamAction.AUTO_CONTINUE && runCtx.abortReason != null ->
                TruncatedStreamAction.MARK_INCOMPLETE
            else -> action
        }
        val truncatedToolIds = if (effectiveAction == TruncatedStreamAction.NONE) {
            emptySet()
        } else {
            message.parts.drop(newPartsFrom.coerceIn(0, message.parts.size))
                .filterIsInstance<UIMessagePart.Tool>()
                .filter { !it.isExecuted }
                .mapTo(mutableSetOf()) { it.toolCallId }
        }
        // 本步助手消息按 id 取：合成提醒注入后历史末尾是 user 角色提醒，
        // 用 messages.last() 会把 finishedAt/截断标记盖到提醒上，并把
        // 提醒作为本步结果返回，下一步合并随即崩溃。
        val currentAssistant = messageByIdOrFallback(messages, message.id, message)
        val withFinishedAt = settleTruncatedStreamTools(
            currentAssistant.copy(
                finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
                streamTruncated = currentAssistant.streamTruncated ||
                    effectiveAction != TruncatedStreamAction.NONE,
            ),
            truncatedToolIds,
        )
        messages = upsertMessage(messages, withFinishedAt)
        val finished = messageByIdOrFallback(messages, message.id, withFinishedAt)
        emitter.emit(GenerationChunk.Messages(messages))
        pendingOutputFlush.clear()

        when (effectiveAction) {
            TruncatedStreamAction.AUTO_CONTINUE -> pendingAutoContinue = true
            TruncatedStreamAction.MARK_INCOMPLETE -> {
                if (runCtx.abortReason == null) {
                    runCtx.abortReason = GenerationOutcome.STREAM_TRUNCATED
                }
                AppLog.w(
                    TAG,
                    "generateText: stream truncated and auto-continue exhausted " +
                        "($autoContinueCount/$MAX_AUTO_CONTINUE); marking reply incomplete",
                )
            }
            TruncatedStreamAction.NONE -> Unit
        }
        return finished
    }

    /** 本层不额外改写预览内容，投递节奏由 [onMessages] 的窗口决定 */
    override suspend fun previewStep(message: UIMessage, newPartsFrom: Int): UIMessage = message

}

internal fun isSafeToolOutputRead(toolName: String, inputJson: String): Boolean {
    if (toolName != "read_file" && toolName != "file_info") return false
    val raw = runCatching {
        Json.parseToJsonElement(inputJson).jsonObject["path"]?.jsonPrimitive?.contentOrNull?.trim()
    }.getOrNull() ?: return false
    if (raw.isEmpty()) return false
    if (hasEncodedTraversal(raw)) return false
    val segments = raw.split('/').filter { it.isNotEmpty() }
    if (segments.firstOrNull() != "tool_outputs") return false
    if (segments.any { it == "." || it == ".." }) return false
    return raw == "/tool_outputs" || raw.startsWith("/tool_outputs/")
}

/** Rejects NUL, backslash separators and percent-encoded dots before any path check. */
private fun hasEncodedTraversal(raw: String): Boolean =
    '\u0000' in raw || '\\' in raw || raw.contains("%2e", ignoreCase = true)

/** 截断且不再续写时以未完成收尾；其余情况正常完成。 */
private fun completedOrTruncated(
    pendingAutoContinue: Boolean,
    messages: List<UIMessage>,
): AgentFinishReason =
    if (!pendingAutoContinue &&
        messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.streamTruncated == true
    ) {
        AgentFinishReason.StreamTruncated
    } else {
        AgentFinishReason.Completed
    }

/** 按 id 覆盖同一条消息（本轮的助手消息），没有匹配时追加到末尾 */
private fun upsertMessage(list: List<UIMessage>, message: UIMessage): List<UIMessage> {
    val index = list.indexOfLast { it.id == message.id }
    return if (index < 0) list + message else list.subList(0, index) + listOf(message) + list.subList(index + 1, list.size)
}
