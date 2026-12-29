package me.rerere.ai.agent

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.core.sum
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.abandonUnexecutedTools
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.util.json
import me.rerere.common.log.AppLogger

// 输出为空的工具会被当成没执行过，之后每一步都会再执行一次，所以换成占位文本
private const val EMPTY_TOOL_OUTPUT = "(no output)"
private const val TAG = "AgentLoop"

/** 合并或下游处理失败：不是网络故障，不能重放模型请求 */
internal class StreamChunkHandlingException(override val cause: Throwable) : RuntimeException(cause)

internal class AgentLoop(
    private val request: AgentRequest,
    private val hooks: AgentHooks,
    events: FlowCollector<AgentEvent>,
) {
    private val events = FailureTrackingCollector(events)
    private val retryPolicy = request.retry.copy(
        nonRetryable = { failure -> this.events.failure != null || request.retry.nonRetryable(failure) },
    )
    private val runStartedAt = TimeSource.Monotonic.markNow()
    private val history: MutableList<UIMessage>
    private var workingMessage: UIMessage?

    // 已完成的模型请求次数（maxSteps 的口径）；重发本步同样消耗一次请求额度
    private var steps = 0
    private var activeTools: List<Tool> = request.tools

    init {
        val last = request.messages.lastOrNull()
        if (last?.role == MessageRole.ASSISTANT) {
            history = request.messages.dropLast(1).toMutableList()
            workingMessage = last
        } else {
            history = request.messages.toMutableList()
            workingMessage = null
        }
    }

    // 主循环天然多分支（步前决策 + 工具执行 + 步数/预算门控）；拆开会让时序更难跟，故在此抑制。
    @Suppress("CyclomaticComplexMethod")
    suspend fun run() {
        while (true) {
            var reissueStep = false
            var terminalSummaryAllowed = false
            // 步前注入了新消息（预算/进度提醒等）：即便当前没有待执行工具，也要再生成一步。
            // 否则注入的提醒只进历史、不产生请求，用户看到的就是「提醒之后直接断」。
            var appended = false
            when (val decision = hooks.beforeStep(stepContext())) {
                StepDecision.Continue -> Unit

                is StepDecision.Append -> {
                    history.add(decision.message)
                    appended = true
                    terminalSummaryAllowed = decision.terminalSummary
                }
                is StepDecision.Replace -> applyHistory(decision.messages)
                is StepDecision.RetryCurrentStep -> {
                    decision.inject?.let { history.add(it) }
                    reissueStep = true
                    terminalSummaryAllowed = decision.terminalSummary
                }

                is StepDecision.Stop -> return finish(decision.reason)
            }
            val current = workingMessage
            val pending = current?.getTools()?.filter { !it.isExecuted }.orEmpty()
            // A truncated step must never reach approval or execution: the tool
            // input may be cut mid-JSON, and approving it would run partial
            // arguments. Hooks may reissue the step (auto-continue) instead;
            // otherwise settle the unexecuted calls and end explicitly
            // incomplete rather than as a normal completion.
            // An appended message means another step is about to run and can
            // complete the reply, so only unexecuted tools block that path.
            val truncatedStep = !reissueStep && current != null && current.streamTruncated
            val blocksCompletion = pending.isNotEmpty() || (steps > 0 && !appended)
            if (truncatedStep && blocksCompletion) {
                if (pending.isNotEmpty()) {
                    update(current.abandonUnexecutedTools(
                        "The model stream ended before this tool call was complete; " +
                            "the tool was not executed.",
                    ))
                }
                return finish(AgentFinishReason.StreamTruncated)
            }
            if (!reissueStep && current != null && pending.isNotEmpty()) {
                val awaiting = requestApprovals(current)
                if (awaiting.isNotEmpty()) return finish(AgentFinishReason.AwaitingApproval(awaiting))
                // 审批判定可能已改写这条消息，执行前重新取一次
                executeTools(checkNotNull(workingMessage).getTools().filter { !it.isExecuted })
                // Queue injection is only useful if this run can issue another model request.
                // Otherwise leave queued input for the caller's normal turn-end dispatch.
                // 返回 true = 已挂起收尾（如预算提醒附到了工具结果）：本轮不再生成，
                // 回到循环顶部由 beforeStep 统一给唯一一次无工具总结，避免同一份总结发两次。
                if (steps < request.maxSteps) hooks.afterToolExecution(stepContext())
                // 已挂起收尾（预算提醒附到了工具结果）：本轮不生成，
                // 回到循环顶部由 beforeStep 给唯一一次无工具总结。
                if (steps < request.maxSteps && hooks.deferGeneration()) continue
            } else if (!reissueStep && canFinishTurn(current, steps, appended)) {
                return finish(AgentFinishReason.Completed)
            }
            if (steps >= request.maxSteps && !terminalSummaryAllowed) return finish(AgentFinishReason.StepLimitReached)
            steps += generateStep()
        }
    }

    /**
     * 是否可以就地收尾：有上一条助手消息、已至少发出过一次请求，且本步没有新注入的消息。
     * 注入过消息（[StepDecision.Append]）时必须再生成一步，否则提醒永远不会进入模型请求。
     */
    private fun canFinishTurn(current: UIMessage?, steps: Int, appended: Boolean): Boolean =
        current != null && steps > 0 && !appended

    /**
     * 换掉权威历史；末尾是助手消息时它仍是本轮正在积累的助手消息，
     * 末尾不是助手消息时本轮还没有工作消息，下一步生成时新建。
     * workingMessage 必须与历史末尾同步，否则旧助手消息会被重复拼进请求，
     * 或合成提醒（user 角色）被当成工作消息继续合并。
     */
    private fun applyHistory(messages: List<UIMessage>) {
        val last = messages.lastOrNull()
        history.clear()
        if (last?.role == MessageRole.ASSISTANT) {
            history.addAll(messages.dropLast(1))
            workingMessage = last
        } else {
            history.addAll(messages)
            workingMessage = null
        }
    }

    private fun stepContext(): StepContext {
        val current = workingMessage
        return StepContext(
            stepIndex = steps,
            messages = if (current == null) history.toList() else history + current,
            pendingTools = current?.getTools()?.filter { !it.isExecuted }.orEmpty(),
            elapsed = runStartedAt.elapsedNow(),
            usage = current?.usage,
        )
    }

    // 新的工具调用先冻结审批将展示的参数，再按该参数判断审批；执行也复用消息中冻结的参数。
    private suspend fun requestApprovals(current: UIMessage): Set<String> {
        val updated = current.copy(
            parts = current.parts.map { part ->
                if (part is UIMessagePart.Tool && !part.isExecuted) {
                    val definition = findTool(part.toolName)
                    val originalInput = part.inputAsJson()
                    val preparation = definition?.prepareForApproval?.invoke(originalInput)
                        ?: ToolApprovalPreparation.Prepared(originalInput)
                    when (preparation) {
                        is ToolApprovalPreparation.Failed -> part.copy(output = preparation.output)
                        is ToolApprovalPreparation.Prepared -> {
                            val approvalPart =
                                if (preparation.input == originalInput) part
                                else part.copy(input = preparation.input.toString())
                            val declared = definition?.needsApproval?.invoke(preparation.input) == true
                            val decided = hooks.decideApproval(approvalPart, declared)
                            if (decided == approvalPart.approvalState) approvalPart
                            else approvalPart.copy(approvalState = decided)
                        }
                    }
                } else {
                    part
                }
            },
        )
        if (updated != current) update(updated)
        val pending = updated.getTools().filter { it.isPending }
        if (pending.isEmpty()) return emptySet()
        // 只预审本轮刚翻成 Pending 的调用：此前已在等确认的（预审未放行、或关开关
        // 撤销回来的）不再送审，避免续跑时把人工确认悄悄换成预审放行。
        val priorStates = current.getTools().associate { it.toolCallId to it.approvalState }
        val reviewable = pending.filter { priorStates[it.toolCallId] is ToolApprovalState.Auto }
        if (reviewable.isEmpty()) {
            return pending.mapTo(LinkedHashSet()) { it.toolCallId }
        }
        // 预审只决定「能不能免人工确认」，不改变其余判定：未放行、没有结果、预审抛错
        // 都保持 Pending。放行的改成 AutoApproved（带理由），与用户批准分开记录。
        val reviews = runCatching { hooks.reviewApprovals(updated, reviewable) }
            .getOrElse { e ->
                if (e is CancellationException) throw e
                AppLogger.w(TAG, "approval review failed; keeping ${reviewable.size} call(s) pending", e)
                emptyMap()
            }
        val approvedIds = reviews.filterValues { it.approved }.keys
        if (approvedIds.isEmpty()) {
            return pending.mapTo(LinkedHashSet()) { it.toolCallId }
        }
        val reviewed = updated.copy(
            parts = updated.parts.map { part ->
                if (part is UIMessagePart.Tool && part.isPending && part.toolCallId in approvedIds) {
                    part.copy(
                        approvalState = ToolApprovalState.AutoApproved(
                            reviews.getValue(part.toolCallId).reason.take(300),
                        ),
                    )
                } else {
                    part
                }
            },
        )
        update(reviewed)
        return reviewed.getTools().filter { it.isPending }.mapTo(LinkedHashSet()) { it.toolCallId }
    }

    private suspend fun generateStep(): Int {
        val current = workingMessage
        val step = hooks.prepareStep(if (current == null) history.toList() else history + current)
        // Hooks may disable tools for a terminal summary step, but cannot inject tools.
        val stepTools = if (step.toolsEnabled) request.tools else emptyList()
        activeTools = stepTools
        val params = step.params.copy(tools = stepTools)
        val base = current ?: UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = params.model.id,
        ).also {
            workingMessage = it
            events.emit(AgentEvent.MessageUpdated(it))
        }
        val generated = if (request.stream) {
            stream(step.messages, params, base)
        } else {
            generate(step.messages, params, base)
        }
        val finishedFromHook =
            hooks.finishStep(generated, newPartsFrom = base.parts.size).copy(finishedAt = now())
        // finishStep 必须返回本步的助手消息。若钩子误把历史末尾的合成提醒
        // （user 角色）当成本步结果返回，工作消息会被换成提醒，下一步流式
        // 合并就会在提醒之后再追加助手消息。此时保留生成结果并留日志，
        // 不让错误角色进入工作消息。
        val finished = if (finishedFromHook.role == MessageRole.ASSISTANT) {
            finishedFromHook
        } else {
            AppLogger.w(
                TAG,
                "finishStep returned ${finishedFromHook.role} message; keeping generated assistant message",
            )
            generated.copy(finishedAt = now())
        }
        update(finished)
        return (finished.stepCount - base.stepCount).coerceAtLeast(0)
    }

    // 合并失败保留原有包装；下游投递失败由 events 单独锁存并禁止重试。
    // 外层再解包 throw e.cause!! 抛原始异常（cause 不会丢失）。
    // InstanceOfCheckForException：需要先拿异常对象再判类型（区分“合并失败包装”与原始失败），无法用多 catch 表达。
    @Suppress("TooGenericExceptionCaught", "SwallowedException", "InstanceOfCheckForException")
    private suspend fun stream(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 多轮工具调用共用同一条助手消息，消息上已有的 usage 和耗时来自之前的步骤。
        // 本步从清空的统计开始，再与之前的步骤合并/累加（见 withStepStats）。
        val stepStart = base.copy(
            usage = null,
            lastUsage = null,
            generationTimeMs = null,
            finishedAt = null,
            finishReason = null,
            streamTruncated = false,
        )
        var subscriptions = 0
        return try {
            withRetry(retryPolicy, onRetry = { attempt ->
                currentCoroutineContext().ensureActive()
                events.emit(AgentEvent.Retrying(attempt))
            }) {
                // 每次重试都从本步开始时的消息重新合并，不会把重试的响应接在已经展示的半截回复后面；
                // 各次尝试共用同一个消息 id，调用方直接覆盖即可。
                hooks.onStreamAttemptReset(attempt = subscriptions, isStepStart = subscriptions == 0)
                subscriptions++
                val handler = StreamChunkHandler(params.model)
                var attempt = stepStart
                var lastRequestUsage: TokenUsage? = null
                var sawUsageChunk = false
                var requestCount = 1
                var firstChunk: TimeMark? = null
                hooks.interceptStream(request.provider.streamText(request.providerSetting, messages, params))
                    .collect { chunk ->
                        val mark = firstChunk ?: TimeSource.Monotonic.markNow().also { firstChunk = it }
                        if (chunk is StreamChunk.Usage) {
                            sawUsageChunk = true
                            lastRequestUsage = if (chunk.latestUsageReported) {
                                chunk.lastUsage ?: chunk.usage
                            } else {
                                null
                            }
                            requestCount = maxOf(requestCount, chunk.requestCount)
                        }
                        attempt = try {
                            // handler 的契约是合并进末尾助手消息，末尾不是助手时
                            // 会追加一条空助手消息再合并，返回列表因此可能比入参
                            // 多一条；取末条（合并后的助手消息），不能用 single()。
                            handler.handle(listOf(attempt), chunk).last()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            // 合并失败不是网络故障，不能重放模型请求
                            throw StreamChunkHandlingException(e)
                        }
                        // Delivery failures are latched by events and excluded from retryPolicy.
                        // Never replay a model request to repair a broken downstream collector.
                        // 预览阶段不提交本请求的 usage/stepCount：只有流正常跑完（下面的 withStepStats）才算完成，
                        // 取消/失败/重试中的尝试只算 preview。
                        preview(
                            attempt.copy(
                                usage = base.usage,
                                lastUsage = base.lastUsage,
                                stepCount = base.stepCount,
                                generationTimeMs = (base.generationTimeMs ?: 0L) + mark.elapsedNow().inWholeMilliseconds,
                                finishedAt = base.finishedAt,
                                finishReason = base.finishReason,
                                streamTruncated = base.streamTruncated,
                            ),
                            newPartsFrom = base.parts.size,
                        )
                    }
                events.throwIfFailed()
                attempt.withStepStats(
                    base,
                    firstChunk?.elapsedNow() ?: ZERO,
                    lastRequestUsage = if (sawUsageChunk) lastRequestUsage else attempt.usage,
                    requestCount = requestCount,
                )
            }
        } catch (error: Throwable) {
            // A provider adapter may have caught a downstream cancellation and replaced it
            // with an IOException. Preserve the first delivery failure, not that replacement.
            events.throwIfFailed()
            if (error is StreamChunkHandlingException) throw error.cause
            throw error
        }
    }

    private suspend fun generate(
        messages: List<UIMessage>,
        params: TextGenerationParams,
        base: UIMessage,
    ): UIMessage {
        // 非流式拿不到首 token 时间，只能统计最后一次尝试的整个请求耗时
        var requestMark = TimeSource.Monotonic.markNow()
        val result = withRetry(retryPolicy, onRetry = { attempt ->
            currentCoroutineContext().ensureActive()
            events.emit(AgentEvent.Retrying(attempt))
        }) {
            requestMark = TimeSource.Monotonic.markNow()
            request.provider.generateText(request.providerSetting, messages, params)
        }
        val requestTime = requestMark.elapsedNow()
        // 和流式一样只追加 part，不并进之前步骤的文本或推理里，否则 newPartsFrom 之后就不全是这一步的内容了。
        // One request contributes one usage snapshot; append its parts without summing the
        // previous cumulative value into this step before withStepStats does the sum.
        val generated = base.copy(
            parts = base.parts + result.message.parts,
            annotations = result.message.annotations.ifEmpty { base.annotations },
            modelId = params.model.id,
            modelSnapshot = ModelSnapshot(params.model.modelId, params.model.displayName),
            finishedAt = now(),
            finishReason = result.finishReason,
            streamTruncated = false,
            usage = result.usage,
            lastUsage = result.lastUsage,
        ).finishReasoning().withStepStats(
            base,
            requestTime,
            lastRequestUsage = result.lastUsage,
            requestCount = result.requestCount,
        )
        preview(generated, newPartsFrom = base.parts.size)
        return generated
    }

    // 按调用顺序逐个执行，每执行完一个就更新一次，中途取消时已经执行的结果不会丢
    private suspend fun executeTools(pending: List<UIMessagePart.Tool>) {
        for (tool in pending) {
            val output = execute(tool)
            val current = checkNotNull(workingMessage)
            update(
                current.copy(
                    parts = current.parts.map { part ->
                        if (part is UIMessagePart.Tool && part.toolCallId == tool.toolCallId) {
                            part.copy(output = output)
                        } else {
                            part
                        }
                    },
                ),
            )
        }
    }

    private suspend fun execute(tool: UIMessagePart.Tool): List<UIMessagePart> =
        when (val state = tool.approvalState) {
            is ToolApprovalState.Denied -> hooks.deniedToolOutput(tool, state.reason)
                ?: errorOutput(
                    error = "permission_denied",
                    message = "Tool execution denied by user. Reason: ${state.reason.ifBlank { "No reason provided" }}",
                    code = ToolErrorEnvelope.SERVER_ERROR,
                    recovery = ToolErrorEnvelope.RECOVERY_ABORT,
                )

            // 已中断的工具是终态（合成结果已补，不应再执行）：到这里说明它还没结果，
            // 只回一个中断信封，绝不重跑——重跑可能重复副作用。
            is ToolApprovalState.Interrupted -> errorOutput(
                error = "interrupted",
                message = state.reason.ifBlank { "Tool execution was interrupted before it completed." },
                code = ToolErrorEnvelope.REQUEST_CANCELLED,
                recovery = ToolErrorEnvelope.RECOVERY_ABORT,
            )

            is ToolApprovalState.Answered -> listOf(UIMessagePart.Text(state.answer))
            ToolApprovalState.Auto, is ToolApprovalState.Approved, is ToolApprovalState.AutoApproved -> guardedRun(tool)
            ToolApprovalState.Pending -> error("Tool ${tool.toolCallId} is still waiting for approval")
        }

    /** 执行前决策：钩子可以拦截、拒绝或放行；放行时按预算限时执行 */
    private suspend fun guardedRun(tool: UIMessagePart.Tool): List<UIMessagePart> {
        val definition = findTool(tool.toolName)
        val args = parseArgs(tool)
        val outcome = hooks.beforeToolCall(tool, args, ToolCallScopeImpl(tool, args))
        if (definition == null) {
            return errorOutput(
                error = "not_found",
                message = "Tool ${tool.toolName} not found",
                code = ToolErrorEnvelope.METHOD_NOT_FOUND,
                recovery = ToolErrorEnvelope.RECOVERY_FIX_PARAM,
                hint = "Check available tools and retry with a valid tool name.",
            )
        }
        return when (outcome) {
            is ToolCallOutcome.Intercept -> outcome.output.ifEmpty { placeholder() }
            is ToolCallOutcome.Reject -> outcome.output.ifEmpty { placeholder() }
            ToolCallOutcome.InvalidArgs -> invalidArgsOutput(tool)
            is ToolCallOutcome.Execute -> when {
                args == null -> invalidArgsOutput(tool)
                else -> runTool(tool, definition, args, outcome.timeout, outcome.context)
            }
        }
    }

    // 有意 catch Throwable：单个工具失败要转成 error 包络回灌给模型，不能让整轮生成崩掉；取消已单独上抛。
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runTool(
        tool: UIMessagePart.Tool,
        definition: Tool,
        args: JsonElement,
        timeout: Duration?,
        context: CoroutineContext,
    ): List<UIMessagePart> {
        val call: suspend () -> List<UIMessagePart> = { definition.execute(args) }
        return try {
            val output = when {
                timeout != null && context != EmptyCoroutineContext ->
                    withContext(context) { withTimeout(timeout) { call() } }

                timeout != null -> withTimeout(timeout) { call() }
                context != EmptyCoroutineContext -> withContext(context) { call() }
                else -> call()
            }
            hooks.processToolOutput(tool, output).ifEmpty { placeholder() }
        } catch (e: TimeoutCancellationException) {
            // 超时由调用方给的预算掐掉，不能当成工具异常，也不能触发网络重试
            hooks.toolFailureOutput(tool, e)
                ?: errorOutput(
                    error = "timeout",
                    message = "Tool ${tool.toolName} timed out after $timeout. It was not completed.",
                    code = ToolErrorEnvelope.SERVER_ERROR,
                    recovery = ToolErrorEnvelope.RECOVERY_RETRY,
                    hint = "Retry or simplify the request parameters.",
                )
        } catch (e: CancellationException) {
            // 取消必须向上传播，否则停止生成会被误报为工具执行错误
            throw e
        } catch (e: Throwable) {
            // 完整堆栈只记日志；回灌给模型的信封只留异常类名 + 首行 message，避免淹没真正的错误信息。
            AppLogger.e(TAG, "Tool ${tool.toolName} failed", e)
            hooks.toolFailureOutput(tool, e)
                ?: errorOutput(
                    error = "tool_failed",
                    message = toolErrorMessage(e),
                    code = ToolErrorEnvelope.INTERNAL_ERROR,
                    recovery = ToolErrorEnvelope.RECOVERY_ABORT,
                    extra = mapOf("exception" to JsonPrimitive(e.javaClass.simpleName)),
                )
        }
    }

    // 最近一次参数解析失败的首行错误（供 invalidArgsOutput 附带说明）；解析成功时为 null。
    private var lastArgsParseError: String? = null

    /** 解析一次，钩子与执行共用；失败返回 null，由 InvalidArgs 分支产出结构化提示 */
    private fun parseArgs(tool: UIMessagePart.Tool): JsonElement? {
        lastArgsParseError = null
        return runCatching {
            json.parseToJsonElement(tool.input.ifBlank { "{}" })
        }.onFailure {
            lastArgsParseError = it.message?.lineSequence()?.firstOrNull()?.trim()?.take(300)
        }.getOrNull()
    }

    private fun invalidArgsOutput(tool: UIMessagePart.Tool): List<UIMessagePart> = errorOutput(
        error = "invalid_argument",
        message = buildString {
            append("Invalid tool arguments JSON for ${tool.toolName}")
            lastArgsParseError?.let { append("; parse error: $it") }
            val rawInput = tool.input.take(500)
            if (rawInput.isNotBlank()) append("; input: $rawInput")
        },
        code = ToolErrorEnvelope.INVALID_PARAMS,
        recovery = ToolErrorEnvelope.RECOVERY_FIX_PARAM,
        hint = "Provide valid JSON matching the tool schema.",
    )

    /** 回灌给模型的工具失败信封：只留异常类名 + 首行 message，完整堆栈见日志。 */
    private fun toolErrorMessage(e: Throwable): String {
        val firstLine = e.message?.lineSequence()?.firstOrNull()?.trim()?.take(500).orEmpty()
        return if (firstLine.isEmpty()) "[${e.javaClass.name}]" else "[${e.javaClass.name}] $firstLine"
    }

    private fun placeholder(): List<UIMessagePart> = listOf(UIMessagePart.Text(EMPTY_TOOL_OUTPUT))

    private fun findTool(name: String) = activeTools.find { it.name == name }

    private suspend fun update(updated: UIMessage) {
        // 不变量：workingMessage 只能是助手消息或 null。非助手消息
        // （如合成提醒）只进 history，绝不能成为下一步合并的基消息。
        if (updated.role != MessageRole.ASSISTANT) {
            AppLogger.w(TAG, "ignoring non-assistant working message update: ${updated.role}")
            return
        }
        workingMessage = updated
        events.emit(AgentEvent.MessageUpdated(updated))
    }

    // 生成中途的内容只发给调用方，这一步结束前循环内部一直基于原始内容合并
    private suspend fun preview(generating: UIMessage, newPartsFrom: Int) {
        events.emitFrom { AgentEvent.MessageUpdated(hooks.previewStep(generating, newPartsFrom)) }
    }

    private suspend fun finish(reason: AgentFinishReason) {
        val current = workingMessage ?: UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        events.emit(AgentEvent.Finished(current, reason))
    }

    /** 钩子可见的执行侧能力面：把「执行中」状态立刻对外发布 */
    private inner class ToolCallScopeImpl(
        private val tool: UIMessagePart.Tool,
        override val arguments: JsonElement?,
    ) : ToolCallScope {
        override val elapsed: Duration get() = runStartedAt.elapsedNow()
        override val usage: TokenUsage? get() = workingMessage?.usage

        override suspend fun publish(tool: UIMessagePart.Tool) {
            val current = checkNotNull(workingMessage)
            update(
                current.copy(
                    parts = current.parts.map { part ->
                        if (part is UIMessagePart.Tool && part.toolCallId == tool.toolCallId) tool else part
                    },
                ),
            )
        }
    }
}

private fun errorOutput(
    error: String,
    message: String,
    code: Int = ToolErrorEnvelope.SERVER_ERROR,
    recovery: String = ToolErrorEnvelope.RECOVERY_ABORT,
    hint: String? = null,
    extra: Map<String, JsonElement> = emptyMap(),
): List<UIMessagePart> = ToolErrorEnvelope.partsFor(
    error = error,
    message = message,
    code = code,
    recovery = recovery,
    hint = hint,
    extra = extra,
)

// 当前 receiver 只含本模型请求的 usage；不同请求累计一次，工具执行不增加 stepCount。
private fun UIMessage.withStepStats(
    stepBase: UIMessage,
    stepTime: Duration,
    lastRequestUsage: TokenUsage? = usage,
    requestCount: Int = 1,
): UIMessage = copy(
    usage = stepBase.usage.sum(usage),
    lastUsage = lastRequestUsage,
    stepCount = stepBase.stepCount + requestCount.coerceAtLeast(1),
    generationTimeMs = (stepBase.generationTimeMs ?: 0L) + stepTime.inWholeMilliseconds,
)

private fun now() = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
