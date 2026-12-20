package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.model.Conversation

/**
 * 时间预算撞线的处置判定。
 *
 * 提醒本身不走这里：每一条工具结果由 GenerationAgentRun.attachTurnBudgetHint
 * 附当前剩余时间，进宽限窗后附收尾指令并转入无工具总结步。提示统一带
 * [BUDGET_HINT_PREFIX]/[BUDGET_HINT_SUFFIX] 模板，新一轮开始前由
 * [stripBudgetHints] 剥离，不残留进后续请求。这里只定「步边界发现已超
 * 预算」时该怎么办。
 */

/** 附在工具结果里的预算提示固定前缀（机器标记，不本地化）：用于识别并剥离，旧轮提示不残留到下一轮。 */
internal const val BUDGET_HINT_PREFIX = "[BUDGET] "

/** 预算提示固定后缀：与前缀一起构成完整模板，剥离时整段匹配，避免误删以相同前缀开头的真实工具输出。 */
internal const val BUDGET_HINT_SUFFIX = " [/BUDGET]"

/** 把预算提示正文包装成可识别、可剥离的完整模板。 */
internal fun budgetHintText(body: String): String = BUDGET_HINT_PREFIX + body + BUDGET_HINT_SUFFIX

/**
 * 是否为预算提示模板。只认完整模板（前缀+正文+后缀）；旧版本只有前缀的
 * 单行短提示也认（存量历史剥离），多行或超长文本一律当真实输出保留。
 */
internal fun isBudgetHintText(text: String): Boolean =
    (text.startsWith(BUDGET_HINT_PREFIX) && text.endsWith(BUDGET_HINT_SUFFIX) &&
        text.length > BUDGET_HINT_PREFIX.length + BUDGET_HINT_SUFFIX.length) ||
        (text.startsWith(BUDGET_HINT_PREFIX) && '\n' !in text && text.length <= 320)

/**
 * 只在本轮有效的合成提醒：带可剥离模板标记，新一轮开始前由
 * [stripBudgetHints] 整条去掉，不把上一轮的收尾/续写指令带进后续请求。
 */
internal fun oneTurnNotice(body: String): UIMessage =
    UIMessage.user(budgetHintText(body)).copy(isSynthetic = true)

/**
 * 收尾窗口内被拦工具的持久结果：工具根本没有执行，必须留一条不随预算
 * 提示一起剥掉的确定性结果。否则下一轮剥掉唯一提示后 output 变空，
 * 工具会被当成执行中途中断（状态未知），而不是明确的未执行。
 */
internal fun wrapUpNotExecutedParts(): List<UIMessagePart> =
    ToolErrors.partsFor(
        error = ToolErrors.TURN_BUDGET_EXHAUSTED,
        message = "Tool was not executed: the turn entered its wrap-up window before this call could start.",
        hint = "No side effect happened. Retry the call in a later turn if it is still needed.",
    )

/** 被拦工具的完整 output：持久的未执行结果在前，本轮收尾提示在末尾（下一轮只剥末尾提示）。 */
internal fun wrapUpInterceptToolOutput(noticeBody: String): List<UIMessagePart> =
    wrapUpNotExecutedParts() + UIMessagePart.Text(budgetHintText(noticeBody))

/**
 * 去掉上一轮的预算提示：工具结果只剥末尾连续的提示 part（提示恒附在
 * 末尾），合成提醒消息整条去掉；其余内容原样保留。无提示时原样返回。
 *
 * 工具 output 剥完变空说明它只有提示、从未执行（存量数据）：补一条
 * 未执行结果并清掉执行开始标记，避免被误判为执行中途中断。
 */
internal fun stripBudgetHints(messages: List<UIMessage>): List<UIMessage> =
    messages.mapNotNull { message ->
        val onlyText = message.parts.singleOrNull() as? UIMessagePart.Text
        if (message.isSynthetic && onlyText != null && isBudgetHintText(onlyText.text)) {
            return@mapNotNull null
        }
        if (message.parts.none { it is UIMessagePart.Tool }) return@mapNotNull message
        var changed = false
        val parts =
            message.parts.map { part ->
                if (part is UIMessagePart.Tool) {
                    var output = part.output
                    while (true) {
                        val last = output.lastOrNull() as? UIMessagePart.Text ?: break
                        if (!isBudgetHintText(last.text)) break
                        output = output.dropLast(1)
                    }
                    if (output.size == part.output.size) {
                        part
                    } else {
                        changed = true
                        if (output.isEmpty()) {
                            part.copy(output = wrapUpNotExecutedParts(), executionStartedAt = null)
                        } else {
                            part.copy(output = output)
                        }
                    }
                } else {
                    part
                }
            }
        if (changed) message.copy(parts = parts) else message
    }

/**
 * Conversation 级清理（新轮开始前用）：去掉预算提示，并丢掉剥完变空的
 * node——合成提醒独占一个 node 时，留空 node 会让取当前消息崩溃。
 * 存量空 node 同样丢掉；selectIndex 按选中消息的 id 重新定位，选中分支
 * 被剥掉或下标本身越界时钳制到剩余分支范围内。
 */
internal fun Conversation.withoutBudgetHints(): Conversation =
    copy(
        messageNodes = messageNodes.mapNotNull { node ->
            val cleaned = stripBudgetHints(node.messages)
            if (cleaned.isEmpty()) {
                null
            } else {
                val selectedId = node.messages.getOrNull(node.selectIndex)?.id
                val selectedIndex = cleaned.indexOfFirst { it.id == selectedId }
                node.copy(
                    messages = cleaned,
                    selectIndex = if (selectedIndex >= 0) {
                        selectedIndex
                    } else {
                        node.selectIndex.coerceIn(0, cleaned.lastIndex)
                    },
                )
            }
        },
    )

/**
 * 清理预算提示并同步修正按 node 下标给出的消息范围（重新生成用）：
 * 范围是在清理前按 node 下标算的，清理丢掉范围内的空 node 后，
 * 起止下标都要减去被丢掉的个数，否则会多带一条本应排除的消息。
 */
internal fun Conversation.withoutBudgetHintsAdjustingRange(
    range: ClosedRange<Int>?,
): Pair<Conversation, ClosedRange<Int>?> {
    val cleaned = withoutBudgetHints()
    if (range == null) return cleaned to null
    val droppedIndices = messageNodes.indices.filter { index ->
        stripBudgetHints(messageNodes[index].messages).isEmpty()
    }
    val droppedBeforeStart = droppedIndices.count { it < range.start }
    val droppedThroughEnd = droppedIndices.count { it <= range.endInclusive }
    return cleaned to (range.start - droppedBeforeStart)..(range.endInclusive - droppedThroughEnd)
}

/** 预算撞线（step 边界发现 elapsed 已超预算）时的处置。 */
enum class BudgetExhaustedAction {
    /** 收尾提醒还没发过：补发收尾提醒，走一次终端总结。 */
    INJECT_WRAP_UP_NOTICE,

    /** 收尾已触发：终端总结步无工具，本轮按正常收尾结束，不再标成超时中断。 */
    END_AS_COMPLETED,

    /** 收尾已触发却不在收尾态（按现有调用关系到不了，防御性保留）：硬停并标超时。 */
    HARD_STOP_TIMEOUT,
}

/**
 * 预算撞线时该怎么处置。
 *
 * 旧行为的漏洞：边界发现预算已超、且收尾提醒已发过时直接硬停并标 TIMEOUT。
 * 但收尾提醒已发即意味着收尾终端步已经（或即将）跑过——总结已产出、或零文本兜底
 * 已补行说明。此时再标“超时中断”，用户看到的是“总结在眼前、轮次却显示被掐断”，
 * 与工具派发路径（收尾总结步后正常结束）表现不一致，这正是“有时正常收尾、有时
 * 直连打断”交替出现的一半原因。改成按正常收尾结束；模型若在终端步继续幻觉调
 * 工具，由收尾步数上限兜底，仍会结束。
 */
internal fun budgetExhaustedAction(
    wrapUpInjected: Boolean,
    wrapUpTerminalStep: Boolean,
): BudgetExhaustedAction =
    when {
        !wrapUpInjected -> BudgetExhaustedAction.INJECT_WRAP_UP_NOTICE
        wrapUpTerminalStep -> BudgetExhaustedAction.END_AS_COMPLETED
        else -> BudgetExhaustedAction.HARD_STOP_TIMEOUT
    }
