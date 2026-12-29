package me.rerere.ai.ui

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.agent.ToolErrorEnvelope
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.util.json
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.uuid.Uuid

// 公共消息抽象, 具体的Provider实现会转换为API接口需要的DTO
@Serializable
data class UIMessage(
    val id: Uuid = Uuid.random(),
    val role: MessageRole,
    val parts: List<UIMessagePart>,
    val annotations: List<UIMessageAnnotation> = emptyList(),
    val createdAt: LocalDateTime = Clock.System.now()
        .toLocalDateTime(TimeZone.currentSystemDefault()),
    val finishedAt: LocalDateTime? = null,
    val modelId: Uuid? = null,
    // Stable display-only provenance; defaults preserve decoding of historical messages.
    val modelSnapshot: ModelSnapshot? = null,
    val usage: TokenUsage? = null,
    // Cumulative time spent generating streamed responses; null keeps historical JSON compatible.
    val generationTimeMs: Long? = null,
    // Per-message cumulative usage across model requests; lastUsage is the latest request only.
    val lastUsage: TokenUsage? = null,
    // Number of model requests in this assistant message; tool count is intentionally unrelated.
    val stepCount: Int = 0,
    // 上报的终止原因（stop/length/tool_calls 等）；null = 流结束但模型端未报告，
    // 多为中途断开被伪装成正常关闭——排查「回复截断」的关键线索
    val finishReason: String? = null,
    // True when the last model stream for this message ended without a protocol
    // terminal marker. Persisted so an incomplete reply (and any tool call cut
    // off with it) stays marked incomplete across restarts instead of reading
    // as a normal completion; cleared when a later step finishes normally.
    val streamTruncated: Boolean = false,
    val translation: String? = null,
    // 上下文压缩检查点：此消息是它之前全部历史的摘要，组装请求时从最后一个检查点开始取
    val isContextCheckpoint: Boolean = false,
    // 系统合成消息（预算提醒、自动续写提示等）：落库保留标记，界面按系统
    // 提示渲染、不冒充用户消息；旧 JSON 无此字段时默认 false。
    val isSynthetic: Boolean = false,
) {
    fun summaryAsText(maxLength: Int = Int.MAX_VALUE): String {
        val text = "[${role.name}]: " + parts.joinToString(separator = "\n") { part ->
            when (part) {
                is UIMessagePart.Text -> part.text
                else -> ""
            }
        }
        return if (text.length > maxLength) text.take(maxLength) + "..." else text
    }

    fun toText() = parts.joinToString(separator = "\n") { part ->
        when (part) {
            is UIMessagePart.Text -> part.text
            else -> ""
        }
    }

    fun getTools() = parts.filterIsInstance<UIMessagePart.Tool>()

    fun isValidToUpload() = parts.any { part ->
        when (part) {
            is UIMessagePart.Text -> part.text.isNotBlank()
            is UIMessagePart.Image -> part.url.isNotBlank()
            is UIMessagePart.Video -> part.url.isNotBlank()
            is UIMessagePart.Audio -> part.url.isNotBlank()
            is UIMessagePart.Document -> part.url.isNotBlank()
            is UIMessagePart.Reasoning -> part.reasoning.isNotBlank()
            else -> true
        }
    }

    inline fun <reified P : UIMessagePart> hasPart(): Boolean {
        return parts.any {
            it is P
        }
    }

    fun hasBase64Part(): Boolean = parts.any {
        it is UIMessagePart.Image && it.url.startsWith("data:")
    }

    /** Latest request usage; old messages (without a recorded model step) fall back to legacy usage. */
    fun lastRequestUsage(): TokenUsage? = lastUsage ?: usage.takeIf { stepCount == 0 }

    /** Prompt plus completion tokens from the most recent request (not cumulative message usage). */
    fun contextTokens(): Int? = lastRequestUsage()?.let { it.promptTokens + it.completionTokens }

    companion object {
        fun system(prompt: String) = UIMessage(
            role = MessageRole.SYSTEM,
            parts = listOf(UIMessagePart.Text(prompt))
        )

        fun user(prompt: String) = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(prompt))
        )

        fun assistant(prompt: String) = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(prompt))
        )
    }
}

/**
 * 判断这个消息是否有有任何用户**可输入内容**
 *
 * 例如: 文本，图片, 文档
 */
fun List<UIMessagePart>.isEmptyInputMessage(): Boolean {
    if (this.isEmpty()) return true
    return this.all { message ->
        when (message) {
            is UIMessagePart.Text -> message.text.isBlank()
            is UIMessagePart.Image -> message.url.isBlank()
            is UIMessagePart.Document -> message.url.isBlank()
            is UIMessagePart.Video -> message.url.isBlank()
            is UIMessagePart.Audio -> message.url.isBlank()
            else -> true
        }
    }
}

/**
 * 判断这个消息在UI上是否显示任何内容
 */
fun List<UIMessagePart>.isEmptyUIMessage(): Boolean {
    if (this.isEmpty()) return true
    return this.all { message ->
        when (message) {
            is UIMessagePart.Text -> message.text.isBlank()
            is UIMessagePart.Image -> message.url.isBlank()
            is UIMessagePart.Document -> message.url.isBlank()
            is UIMessagePart.Reasoning -> message.reasoning.isBlank()
            is UIMessagePart.Video -> message.url.isBlank()
            is UIMessagePart.Audio -> message.url.isBlank()
            is UIMessagePart.Tool,
            is UIMessagePart.ServerTool,
                -> false
            else -> true
        }
    }
}

/**
 * 截断后保留的消息条数占上限的比例
 *
 * 越小则截断点前进的步幅越大, 连续命中缓存的轮数越多, 但一次丢弃的上下文也越多
 */
private const val CONTEXT_KEEP_RATIO = 0.5f

/**
 * 截取实际发送给模型的上下文
 *
 * 先丢弃最后一个压缩检查点之前的消息（它们只保留给用户查看），再按 [limit] 限制条数。
 * 检查点本身是被压缩历史的唯一来源，始终保留，条数限制只作用于它之后的消息。
 *
 * @param limit 触发截断的消息条数上限，小于等于 0 表示不限制
 */
fun List<UIMessage>.limitContext(limit: Int): List<UIMessage> {
    val checkpointIndex = indexOfLast { it.isContextCheckpoint }
    if (checkpointIndex < 0) return limitMessageCount(limit)
    return listOf(this[checkpointIndex]) + subList(checkpointIndex + 1, size).limitMessageCount(limit)
}

/**
 * 按阶梯式(滞回)策略限制上下文消息数量
 *
 * 与每轮平移一条的滑动窗口不同, 截断点只在消息数越过 [limit] 时才前进一大步,
 * 在此之后的连续多轮里保持不动, 使请求前缀保持稳定, 从而命中提示词缓存。
 * 截断点仅由消息条数推导, 不需要额外持久化状态, 且对追加消息天然稳定。
 *
 * 保留的条数始终落在 `[limit * CONTEXT_KEEP_RATIO, limit)` 区间内。
 *
 * @param limit 触发截断的消息条数上限, 小于等于 0 表示不限制
 */
fun List<UIMessage>.limitMessageCount(limit: Int): List<UIMessage> {
    if (limit <= 0 || this.size <= limit) return this

    // 截断后回落到的目标条数, 以及两次截断之间截断点前进的步幅
    // limit 为 1 时无法构造滞回(步幅至少为 1), 此时退化为逐条平移的滑动窗口
    val target = (limit * CONTEXT_KEEP_RATIO).roundToInt().coerceIn(1, limit)
    val stride = (limit - target).coerceAtLeast(1)

    // 每越过一级台阶, 截断点前进 stride 条; 台阶之内截断点不动
    // 上界兜底保证至少保留一条消息, 正常路径(limit >= 2)不会触发
    val startIndex = (((this.size - limit) / stride + 1) * stride).coerceAtMost(this.size - 1)

    return this.subList(alignContextStart(startIndex), this.size)
}

/**
 * 将截断起点回退到安全边界, 避免把 tool call 与其结果拆散, 或让上下文从半截的工具调用开始
 *
 * 只会向前(下标减小)调整, 因此不会破坏 [limitMessageCount] 保留条数的下界。
 * 调整只依赖 `[0, startIndex]` 区间内的消息, 这部分在追加新消息时不会变化, 结果因此保持稳定。
 */
private fun List<UIMessage>.alignContextStart(startIndex: Int): Int {
    var adjustedStartIndex = startIndex

    // 循环往前查找, 直到满足所有依赖条件
    var needsAdjustment = true
    val visitedIndices = mutableSetOf<Int>()

    while (needsAdjustment && adjustedStartIndex > 0) {
        needsAdjustment = false

        // 防止无限循环
        if (adjustedStartIndex in visitedIndices) break
        visitedIndices.add(adjustedStartIndex)

        val currentMessage = this[adjustedStartIndex]

        // 如果当前消息包含已执行的tool（有output），往前查找对应的tool call
        if (currentMessage.getTools().any { it.isExecuted }) {
            for (i in adjustedStartIndex - 1 downTo 0) {
                if (this[i].getTools().any { !it.isExecuted }) {
                    adjustedStartIndex = i
                    needsAdjustment = true
                    break
                }
            }
        }

        // 如果当前消息包含未执行的tool call，往前查找对应的用户消息
        if (currentMessage.getTools().any { !it.isExecuted }) {
            for (i in adjustedStartIndex - 1 downTo 0) {
                if (this[i].role == MessageRole.USER) {
                    adjustedStartIndex = i
                    needsAdjustment = true
                    break
                }
            }
        }
    }

    return adjustedStartIndex
}

/**
 * Sort message parts by type priority:
 * - Reasoning (-1): shown first
 * - Text, Tool, ServerTool, ToolCall, ToolResult, Search (0): middle
 * - Image, Video, Audio, Document (1): shown last
 *
 * WARNING: This function is intended for migration only.
 * Do not use for new messages as it may break the semantic order
 * when a message contains multiple Reasoning/Text parts.
 */
@Deprecated(
    message = "Only use for migration. May break semantic order for messages with multiple Reasoning/Text parts.",
    level = DeprecationLevel.WARNING
)
@Suppress("DEPRECATION")  // when must enumerate deprecated UIMessagePart variants for exhaustiveness
fun List<UIMessagePart>.toSortedMessageParts(): List<UIMessagePart> {
    // Skip sorting if multiple Reasoning or Text parts exist to preserve semantic order
    val reasoningCount = count { it is UIMessagePart.Reasoning }
    val textCount = count { it is UIMessagePart.Text }
    if (reasoningCount > 1 || textCount > 1) {
        return this
    }
    return sortedBy { part ->
        when (part) {
            is UIMessagePart.Reasoning -> -1
            is UIMessagePart.Text -> 0
            is UIMessagePart.Tool -> 0
            is UIMessagePart.ServerTool -> 0
            is UIMessagePart.ToolCall -> 0
            is UIMessagePart.ToolResult -> 0
            is UIMessagePart.Search -> 0
            is UIMessagePart.Image -> 1
            is UIMessagePart.Video -> 1
            is UIMessagePart.Audio -> 1
            is UIMessagePart.Document -> 1
        }
    }
}

fun UIMessage.finishReasoning(): UIMessage {
    return copy(
        parts = parts.map { part ->
            when (part) {
                is UIMessagePart.Reasoning -> {
                    if (part.finishedAt == null) {
                        part.copy(
                            finishedAt = Clock.System.now()
                        )
                    } else {
                        part
                    }
                }

                else -> part
            }
        }
    )
}

// 这里的多个并列条件是「审批状态单调合并」的显式判据（Pending/Approved/已执行/排除 Auto），
// 拆开反而更难核对；故保留写法并显式豁免 ComplexCondition（阈值 4，本处恰为 4 项并列）。
@Suppress("ComplexCondition")
fun UIMessage.finishPendingTools(
    transform: (UIMessagePart.Tool) -> UIMessagePart.Tool
): UIMessage {
    val updatedParts = parts.map { part ->
        // 只改写「用户已表态但尚未执行」的工具：
        // - Pending：等待批准时用户继续对话 = 放弃本次批准窗口 → 记 cancelled；
        // - Approved：用户批准了但工具没跑完（`/stop`）→ 仍应按取消处理。
        // 刻意**排除** Denied/Answered/Interrupted（终态，理由不能被覆盖，例如安全底线拦截的说明），
        // 以及 **Auto**：Auto 表示「用户根本没被问到」（本轮未标记 Pending，或状态被过期
        // 快照回退），把它写成 Interrupted("cancelled by user") 是把「没问过」冤判成「用户取消」，
        // 既误导模型，也污染历史。
        if (part is UIMessagePart.Tool && !part.isExecuted &&
            (part.approvalState is ToolApprovalState.Pending ||
                part.approvalState is ToolApprovalState.Approved ||
                part.approvalState is ToolApprovalState.AutoApproved)
        ) {
            transform(part)
        } else {
            part
        }
    }

    if (updatedParts == parts) {
        return this
    }

    return copy(
        parts = updatedParts,
        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    ).finishReasoning()
}

/**
 * 发送前修复「工具调用配对」：把历史里可能让服务端拒收的结构问题就地规范化。
 *
 * 覆盖两类（都验证过）：
 *  1. **未执行的工具**：结果为空（工具卡住 / 被中断 / 结果被删）时，助手消息会带着没有响应的
 *     `tool_calls` 发出去 → 服务端报 `insufficient tool messages`；[abandonUnexecutedTools]
 *     给它补一个确定性的 envelope，使消息成为合法终态。
 *  2. **独立的 `TOOL` 角色消息**：早期格式把工具结果存成单独消息（`toolCallId` 在 part 里，
 *     消息本身发出去不带 `tool_call_id`）→ 服务端同样无法与 `tool_calls` 关联。数据库迁移只在
 *     升级时跑过一次，之后新产生的这类消息不会被合并；[migrateToolMessages] 把它们并回前一条
 *     助手消息的工具项。
 *
 * ⚠ 只用于**构造请求**：调用方不得把结果写回会话，否则等于为「能发出去」而篡改用户历史。
 *
 * 理由同样按「执行是否开始过」分叉（见 [abandonUnexecutedTools]）：从未开始的工具写 [reason]
 * （"未执行"是事实）；开始过但结果没回来的写 [interruptedAttemptReason]（"状态未知、先核实"）。
 * 已是终态 Denied 的工具保留原理由、只补一个与拒绝口径一致的信封（硬线拦截经
 * [deniedReasonForModel] 去标记后走 `hardline_blocked`，其余走 `permission_denied`）。
 * 默认 [interruptedAttemptReason] = [reason]，不传时行为不变。请求路径的调用方必须传与生成前
 * 清理同文的中断理由，否则补桩会覆盖重放安全通道的定案、把"可能已执行"说成单纯缺结果，诱导
 * 模型重跑同一条命令形成重复副作用。
 */
@Suppress("DEPRECATION")
fun List<UIMessage>.repairToolPairing(
    reason: String,
    interruptedAttemptReason: String = reason,
    deniedReasonForModel: (String) -> String = { it },
    pendingReason: String = reason,
    interruptedAttemptUiReason: String = interruptedAttemptReason,
): List<UIMessage> =
    migrateToolMessages().map { message ->
        if (message.role == MessageRole.ASSISTANT) {
            message.abandonUnexecutedTools(
                reason,
                interruptedAttemptReason,
                deniedReasonForModel,
                pendingReason,
                interruptedAttemptUiReason,
            )
        } else {
            message
        }
    }

/**
 * 把消息里「尚未执行」的工具定案为合法终态：[UIMessagePart.Tool.output] 补一个合成的
 * v2 信封（[ToolErrorEnvelope]，JSON-RPC 2.0 形状），其余 part 与消息本体保留。
 *
 * 与 [finishPendingTools] 的分工：后者只改写「用户已表态」的 `Pending`/`Approved`，并刻意放过
 * `Auto`（Auto 可能只是过期快照回退，写成终态会把「从未被问到」冤判成「用户取消/拒绝」）。本函数
 * 用于生成开始前的遗留清理 —— 此时状态已稳定、不会再被旧快照回退，凡是「未执行」的工具都确定
 * 不会执行了（含自动批准后被中断的 `Auto`）。
 *
 * 之所以补结果而非丢弃整条消息：整条删除会连带丢掉本轮已生成的 AI 文本与工具调用记录，用户与
 * 模型都失去这段上下文（模型以为什么都没发生，可能重复执行同一副作用）。补一个确定的 envelope
 * 后，消息成为合法终态（`isExecuted == true`），可安全进入后续上下文。
 *
 * 定案按工具状态三路分叉（[UIMessagePart.Tool.executionStartedAt] 有值即开始过）：
 *  - 已是 [ToolApprovalState.Denied] 且从未开始 → 保留原理由（终态理由不能被覆盖，与
 *    [finishPendingTools] 同款原则），只补一个与拒绝口径一致的信封：[deniedReasonForModel]
 *    去标记后仍有变化的是硬线拦截（`hardline_blocked` / abort），其余走 `permission_denied` /
 *    abort。审批态本身不动；
 *  - 开始过但结果没回来 → 审批态 [ToolApprovalState.Interrupted]（界面按
 *    `executionStartedAt` 有值显示「已打断」），信封用 [interruptedAttemptReason]
 *    （"状态未知、先核实"），`interrupted` / REQUEST_CANCELLED / abort。此时副作用可能已发生
 *    （shell 跑完才被杀、进程回收前结果没落库），告知"未执行"会诱导模型重跑同一条命令形成
 *    重复副作用。默认 [interruptedAttemptReason] = [reason]，调用方不传时行为不变；
 *    界面文案另用 [interruptedAttemptUiReason]（默认与 [interruptedAttemptReason] 同文）；
 *  - 从未开始 → 审批态 [ToolApprovalState.Interrupted]（界面显示「已中断」），
 *    [reason]（"未执行"是事实），信封 `interrupted` / REQUEST_CANCELLED / retry
 *    （什么都没发生，重试安全）。等审批的工具另用 [pendingReason]（"未及审批"），
 *    默认与 [reason] 同文。
 *  中断两路的信封在 `data` 里保留 `status: "interrupted"`，供按旧扁平形状
 *  `{"status":"interrupted",...}` 读状态的消费方过渡。
 *
 * 无未执行工具时返回自身（保持引用相等，避免无谓重组与落盘）。
 */
fun UIMessage.abandonUnexecutedTools(
    reason: String,
    interruptedAttemptReason: String = reason,
    deniedReasonForModel: (String) -> String = { it },
    pendingReason: String = reason,
    interruptedAttemptUiReason: String = interruptedAttemptReason,
): UIMessage {
    var changed = false
    val newParts =
        parts.map { part ->
            if (part is UIMessagePart.Tool && !part.isExecuted) {
                changed = true
                val existingDenied = part.approvalState as? ToolApprovalState.Denied
                if (existingDenied != null && part.executionStartedAt == null) {
                    // 已是终态 Denied：只补结果，不改写审批态与理由。
                    val modelReason = deniedReasonForModel(existingDenied.reason)
                    val isHardline = modelReason != existingDenied.reason
                    part.copy(
                        output =
                            ToolErrorEnvelope.partsFor(
                                error = if (isHardline) "hardline_blocked" else "permission_denied",
                                message =
                                    if (isHardline) {
                                        modelReason
                                    } else {
                                        "Tool execution denied by user. Reason: " +
                                            existingDenied.reason.ifBlank { "No reason provided" }
                                    },
                                code = ToolErrorEnvelope.SERVER_ERROR,
                                recovery = ToolErrorEnvelope.RECOVERY_ABORT,
                            ),
                    )
                } else {
                    val started = part.executionStartedAt != null
                    val isPending = part.approvalState is ToolApprovalState.Pending
                    val envelopeReason =
                        when {
                            started -> interruptedAttemptReason
                            isPending -> pendingReason
                            else -> reason
                        }
                    val uiReason =
                        when {
                            started -> interruptedAttemptUiReason
                            isPending -> pendingReason
                            else -> reason
                        }
                    val recovery =
                        if (started) ToolErrorEnvelope.RECOVERY_ABORT
                        else ToolErrorEnvelope.RECOVERY_RETRY
                    part.copy(
                        output =
                            ToolErrorEnvelope.partsFor(
                                error = "interrupted",
                                message = envelopeReason,
                                code = ToolErrorEnvelope.REQUEST_CANCELLED,
                                recovery = recovery,
                                extra = mapOf("status" to JsonPrimitive("interrupted")),
                            ),
                        approvalState = ToolApprovalState.Interrupted(uiReason),
                    )
                }
            } else {
                part
            }
        }
    return if (!changed) this else copy(parts = newParts).finishReasoning()
}

/**
 * Migrate legacy ToolCall parts to new Tool type within a single message.
 * This converts ToolCall parts to Tool parts with empty output.
 */
@Suppress("DEPRECATION")
private fun UIMessage.migrateToolParts(): UIMessage {
    val toolCalls = parts.filterIsInstance<UIMessagePart.ToolCall>()
    if (toolCalls.isEmpty()) {
        // Even if no ToolCall migration needed, ensure parts are sorted
        val sortedParts = parts.toSortedMessageParts()
        return if (sortedParts != parts) copy(parts = sortedParts) else this
    }

    val migratedParts = parts.map { part ->
        if (part is UIMessagePart.ToolCall) {
            UIMessagePart.Tool(
                toolCallId = part.toolCallId,
                toolName = part.toolName,
                input = part.arguments,
                output = emptyList(),
                approvalState = part.approvalState,
                metadata = part.metadata
            )
        } else {
            part
        }
    }
    return copy(parts = migratedParts.toSortedMessageParts())
}

/**
 * Migrate TOOL role messages into previous ASSISTANT messages by
 * merging ToolResult parts into corresponding Tool parts.
 * Returns the migrated list with TOOL messages removed.
 */
@Suppress("DEPRECATION")
fun List<UIMessage>.migrateToolMessages(): List<UIMessage> {
    val result = mutableListOf<UIMessage>()
    var i = 0

    while (i < size) {
        val message = this[i]

        // If this is a TOOL role message, merge its results into previous ASSISTANT message
        if (message.role == MessageRole.TOOL) {
            val toolResults = message.parts.filterIsInstance<UIMessagePart.ToolResult>()
            if (result.isNotEmpty() && result.last().role == MessageRole.ASSISTANT) {
                // Find the last ASSISTANT message and update its Tool parts with results
                val lastAssistant = result.removeAt(result.lastIndex)
                val updatedParts = lastAssistant.parts.map { part ->
                    if (part is UIMessagePart.Tool && !part.isExecuted) {
                        val matchingResult = toolResults.find { result -> result.toolCallId == part.toolCallId }
                        if (matchingResult != null) {
                            part.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(matchingResult.content)
                                    )
                                )
                            )
                        } else {
                            part
                        }
                    } else if (part is UIMessagePart.ToolCall) {
                        // Also handle legacy ToolCall parts
                        val matchingResult = toolResults.find { result -> result.toolCallId == part.toolCallId }
                        if (matchingResult != null) {
                            UIMessagePart.Tool(
                                toolCallId = part.toolCallId,
                                toolName = part.toolName,
                                input = part.arguments,
                                output = listOf(
                                    UIMessagePart.Text(
                                        json.encodeToString(matchingResult.content)
                                    )
                                ),
                                approvalState = part.approvalState,
                                metadata = part.metadata
                            )
                        } else {
                            UIMessagePart.Tool(
                                toolCallId = part.toolCallId,
                                toolName = part.toolName,
                                input = part.arguments,
                                output = emptyList(),
                                approvalState = part.approvalState,
                                metadata = part.metadata
                            )
                        }
                    } else {
                        part
                    }
                }
                result.add(lastAssistant.copy(parts = updatedParts.toSortedMessageParts()))
            }
            // Skip the TOOL message (don't add it to result)
            i++
            continue
        }

        // For other messages, migrate their tool parts first
        result.add(message.migrateToolParts())
        i++
    }

    return result
}

/**
 * Migrate legacy TOOL role messages at the MessageNode level.
 * This handles the case where TOOL messages are stored in separate MessageNodes
 * by merging ToolResult parts into the previous ASSISTANT node's Tool parts.
 *
 * @param MessageNode A container holding one or more UIMessages for branching.
 * @return Migrated list with TOOL nodes removed and their results merged into ASSISTANT nodes.
 */
@Suppress("DEPRECATION")
fun <T> List<T>.migrateToolNodes(
    getMessages: (T) -> List<UIMessage>,
    setMessages: (T, List<UIMessage>) -> T
): List<T> {
    val result = mutableListOf<T>()
    var i = 0

    while (i < size) {
        val node = this[i]
        val messages = getMessages(node)

        // Check if this node contains TOOL role messages
        val isToolNode = messages.any { it.role == MessageRole.TOOL }

        if (isToolNode && result.isNotEmpty()) {
            // Find the previous ASSISTANT node
            val lastIndex = result.lastIndex
            val lastNode = result[lastIndex]
            val lastMessages = getMessages(lastNode)
            val isAssistantNode = lastMessages.any { it.role == MessageRole.ASSISTANT }

            if (isAssistantNode) {
                // Collect all ToolResults from the TOOL node
                val toolResults = messages.flatMap { msg ->
                    msg.parts.filterIsInstance<UIMessagePart.ToolResult>()
                }

                // Update the ASSISTANT node's messages by merging ToolResults
                val updatedMessages = lastMessages.map { assistantMsg ->
                    if (assistantMsg.role != MessageRole.ASSISTANT) return@map assistantMsg

                    val updatedParts = assistantMsg.parts.map { part ->
                        when (part) {
                            is UIMessagePart.Tool -> {
                                if (!part.isExecuted) {
                                    val matchingResult = toolResults.find { it.toolCallId == part.toolCallId }
                                    if (matchingResult != null) {
                                        part.copy(
                                            output = listOf(
                                                UIMessagePart.Text(
                                                    json.encodeToString(matchingResult.content)
                                                )
                                            )
                                        )
                                    } else part
                                } else part
                            }

                            is UIMessagePart.ToolCall -> {
                                val matchingResult = toolResults.find { it.toolCallId == part.toolCallId }
                                if (matchingResult != null) {
                                    UIMessagePart.Tool(
                                        toolCallId = part.toolCallId,
                                        toolName = part.toolName,
                                        input = part.arguments,
                                        output = listOf(
                                            UIMessagePart.Text(
                                                json.encodeToString(matchingResult.content)
                                            )
                                        ),
                                        approvalState = part.approvalState,
                                        metadata = part.metadata
                                    )
                                } else {
                                    UIMessagePart.Tool(
                                        toolCallId = part.toolCallId,
                                        toolName = part.toolName,
                                        input = part.arguments,
                                        output = emptyList(),
                                        approvalState = part.approvalState,
                                        metadata = part.metadata
                                    )
                                }
                            }

                            else -> part
                        }
                    }
                    assistantMsg.copy(parts = updatedParts.toSortedMessageParts())
                }

                result[lastIndex] = setMessages(lastNode, updatedMessages)
                // Skip the TOOL node (don't add it to result)
                i++
                continue
            }
        }

        // For non-TOOL nodes, migrate their internal tool parts
        val migratedMessages = messages.migrateToolMessages()
        result.add(setMessages(node, migratedMessages))
        i++
    }

    return result
}

/**
 * Legacy per-event chunk shape, kept only for [me.rerere.ai.provider.providers.google
 * .GoogleProvider.parseStreamCandidates], which the Cloud Code Assist transport (app module)
 * still consumes across the module boundary. New streaming code should use [StreamChunk]
 * instead; do not build new producers or consumers of this type.
 */
@Serializable
data class MessageChunk(
    val id: String,
    val model: String,
    val choices: List<UIMessageChoice>,
    val usage: TokenUsage? = null,
)

@Serializable
data class ModelSnapshot(
    val modelId: String,
    val displayName: String,
)

@Serializable
data class UIMessageChoice(
    val index: Int,
    val delta: UIMessage?,
    val message: UIMessage?,
    val finishReason: String?
)
