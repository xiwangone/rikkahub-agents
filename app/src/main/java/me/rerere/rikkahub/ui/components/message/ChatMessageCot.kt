package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.extractThinkingTitle
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.DurationUnit

internal const val CHART_DISPLAY_TOOL_NAME = "chart_display"

/**
 * 工具输出尾部的审批来源标记行前缀（生成端见 GenerationLoop.appendApprovalProvenance）。
 * 解析工具输出负载前需剔除该行：标记与负载同属一个文本块。
 */
private const val APPROVAL_MARKER_PREFIX = "[approval:"

/**
 * 剔除工具输出尾部的审批来源标记行，返回可解析的负载文本。
 *
 * 解析工具 output 前必须经过本函数：标记与负载同处一个文本块，直接整段解析会失败
 * （chart_display 因此不渲染，表现为工具卡里只有 JSON）。
 */
internal fun stripApprovalProvenance(outputText: String): String =
    outputText.lineSequence()
        .filterNot { it.trim().startsWith(APPROVAL_MARKER_PREFIX) }
        .joinToString("\n")

/**
 * 思考步骤类型，用于分组 Reasoning 和 Tool
 */
sealed interface ThinkingStep {
    data class ReasoningStep(
        val reasoning: UIMessagePart.Reasoning,
    ) : ThinkingStep

    data class ToolStep(
        val tool: UIMessagePart.Tool,
    ) : ThinkingStep

    data class ServerToolStep(
        val tool: UIMessagePart.ServerTool,
    ) : ThinkingStep
}

/**
 * 文本样式下思考链折叠后的一行摘要。
 *
 * 生成中显示正在进行的步骤，带加载动画：思考时显示思考标题和实时计时（没有标题时为"思考了 N 秒"），
 * 运行工具时显示工具标题；
 * 否则汇总思考时长和工具调用次数，例如"思考了 5.2 秒 · 调用了 3 个工具"。
 */
@Composable
fun ThinkingStepsSummary(
    steps: List<ThinkingStep>,
    loading: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeStep = steps.lastOrNull()?.takeIf { loading && it.isRunning() }
    // 只在阶段变化时（换了思考标题、换了工具、进入汇总）播放切换动画；
    // 同一阶段内的更新（计时、流式参数）直接刷新，不触发动画
    AnimatedContent(
        targetState = activeStep,
        contentKey = { step ->
            when (step) {
                is ThinkingStep.ReasoningStep ->
                    "reasoning:${step.reasoning.createdAt}:${step.reasoning.reasoning.extractThinkingTitle()}"

                is ThinkingStep.ToolStep -> "tool:${step.tool.toolCallId}"
                is ThinkingStep.ServerToolStep -> "server_tool:${step.tool.toolCallId}"
                else -> "finished"
            }
        },
        transitionSpec = {
            (slideInVertically { height -> height } + fadeIn())
                .togetherWith(slideOutVertically { height -> -height } + fadeOut())
                .using(SizeTransform(clip = true))
        },
        modifier = modifier,
    ) { step ->
        when (step) {
            is ThinkingStep.ReasoningStep -> ActiveReasoningSummary(reasoning = step.reasoning)

            is ThinkingStep.ToolStep -> {
                val tool = step.tool
                SummaryText(
                    text = ToolUIRegistry.resolve(tool.toolName).title(
                        ToolUIContext(tool = tool, arguments = tool.inputAsJson(), content = null, loading = true)
                    ),
                    loading = true,
                )
            }

            is ThinkingStep.ServerToolStep -> SummaryText(
                text = stringResource(R.string.chat_message_tool_call_generic, step.tool.toolName),
                loading = true,
            )

            else -> SummaryText(text = finishedSummary(steps), loading = false)
        }
    }
}

@Composable
private fun SummaryText(text: String, loading: Boolean) {
    Text(
        text = text,
        style = summaryTextStyle(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.shimmer(isLoading = loading),
    )
}

/** 正在思考：有思考标题时显示"标题 3.2s"，否则显示"思考了 3.2 秒"，计时实时刷新 */
@Composable
private fun ActiveReasoningSummary(
    reasoning: UIMessagePart.Reasoning,
    modifier: Modifier = Modifier,
) {
    val duration by produceState(Clock.System.now() - reasoning.createdAt, reasoning.createdAt) {
        while (true) {
            value = Clock.System.now() - reasoning.createdAt
            delay(100)
        }
    }
    val title = reasoning.reasoning.extractThinkingTitle()
    val textStyle = summaryTextStyle()
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.shimmer(isLoading = true),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title ?: stringResource(
                R.string.deep_thinking_seconds,
                duration.toDouble(DurationUnit.SECONDS).toFloat()
            ),
            style = textStyle,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        // 标题可能很长，计时单独放一个 Text，不会被省略号截掉
        if (title != null) {
            Text(
                text = duration.toString(DurationUnit.SECONDS, 1),
                style = textStyle,
                color = color,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun summaryTextStyle(): TextStyle =
    MaterialTheme.typography.bodyMedium.copy(fontFamily = LocalTextStyle.current.fontFamily)

@Composable
private fun finishedSummary(steps: List<ThinkingStep>): String {
    val thinkingDuration = steps.fold(Duration.ZERO) { acc, step ->
        val reasoning = (step as? ThinkingStep.ReasoningStep)?.reasoning ?: return@fold acc
        val finishedAt = reasoning.finishedAt ?: return@fold acc
        acc + (finishedAt - reasoning.createdAt)
    }
    val hasReasoning = steps.any { it is ThinkingStep.ReasoningStep }
    val toolCount = steps.count { it is ThinkingStep.ToolStep || it is ThinkingStep.ServerToolStep }

    val parts = buildList {
        if (hasReasoning) {
            add(
                stringResource(
                    R.string.deep_thinking_seconds,
                    thinkingDuration.toDouble(DurationUnit.SECONDS).toFloat()
                )
            )
        }
        // 文案写成"Tools used: N"这种与单复数无关的形式，不用 plurals
        if (toolCount > 0) {
            add(stringResource(R.string.chain_of_thought_summary_tools, toolCount))
        }
    }
    return parts.joinToString(" · ").ifEmpty {
        stringResource(R.string.chain_of_thought_summary_steps, steps.size)
    }
}

/** 步骤是否还在进行中；等待审批的工具不算，它会单独显示出来 */
private fun ThinkingStep.isRunning(): Boolean = when (this) {
    is ThinkingStep.ReasoningStep -> reasoning.finishedAt == null
    is ThinkingStep.ToolStep -> !tool.isExecuted && !tool.isPending
    is ThinkingStep.ServerToolStep -> !tool.isFinished
}

/** A stable, unique Compose key within one timeline, even for repeated or blank tool IDs. */
internal fun timelineStepComposeKey(index: Int, step: ThinkingStep): String =
    when (step) {
        is ThinkingStep.ReasoningStep -> "reasoning:${step.reasoning.createdAt}:$index"
        is ThinkingStep.ToolStep -> "tool:${step.tool.toolCallId}:$index"
        is ThinkingStep.ServerToolStep -> "server-tool:${step.tool.toolCallId}:$index"
    }

/**
 * 消息部分块类型，用于保持渲染顺序
 */
sealed interface MessagePartBlock {
    data class ThinkingBlock(
        val steps: List<ThinkingStep>,
        /** Original message-part position, stable as streamed parts are appended. */
        val startIndex: Int,
    ) : MessagePartBlock

    data class ContentBlock(
        val part: UIMessagePart,
        val index: Int,
    ) : MessagePartBlock

    /** 成功执行的 chart_display 工具调用, 在正文中以图表卡片展示 */
    data class ChartBlock(
        val tool: UIMessagePart.Tool,
        val index: Int,
    ) : MessagePartBlock
}

/**
 * 将连续的 Reasoning、Tool 和 ServerTool 合并成一个时间线块。普通正文和成功图表
 * 会结束当前块；成功 chart_display 仍在原位置渲染为独立图表卡片。
 */
fun List<UIMessagePart>.groupMessageParts(): List<MessagePartBlock> {
    val result = mutableListOf<MessagePartBlock>()
    var pendingSteps = mutableListOf<ThinkingStep>()
    var pendingStartIndex: Int? = null

    fun appendStep(step: ThinkingStep, partIndex: Int) {
        if (pendingSteps.isEmpty()) pendingStartIndex = partIndex
        pendingSteps.add(step)
    }

    fun flushSteps() {
        if (pendingSteps.isNotEmpty()) {
            result.add(MessagePartBlock.ThinkingBlock(pendingSteps.toList(), pendingStartIndex!!))
            pendingSteps = mutableListOf()
            pendingStartIndex = null
        }
    }

    this.fastForEachIndexed { index, part ->
        when (part) {
            // 接口偶发只发出 ReasoningStart 或空文本的 reasoning delta（reasoning_content 为空串），
            // 会留下没有正文的 Reasoning part；渲染出来就是一张"思考了 N 秒"的空卡片。
            // 数据里保留该 part（回传模型时仍需其 metadata），只是不进入时间线。
            is UIMessagePart.Reasoning ->
                if (part.reasoning.isNotBlank()) {
                    appendStep(ThinkingStep.ReasoningStep(part), index)
                }

            is UIMessagePart.Tool -> {
                if (part.isSuccessfulChartDisplay()) {
                    flushSteps()
                    result.add(MessagePartBlock.ChartBlock(part, index))
                } else {
                    appendStep(ThinkingStep.ToolStep(part), index)
                }
            }

            is UIMessagePart.ServerTool -> appendStep(ThinkingStep.ServerToolStep(part), index)

            // 只承载 thoughtSignature 等元数据的空文本不显示，也不打断思考块
            is UIMessagePart.Text if part.text.isEmpty() -> Unit

            else -> {
                flushSteps()
                result.add(MessagePartBlock.ContentBlock(part, index))
            }
        }
    }
    flushSteps()
    return result
}

private fun UIMessagePart.Tool.isSuccessfulChartDisplay(): Boolean {
    if (toolName != CHART_DISPLAY_TOOL_NAME || !isExecuted) return false
    val outputText = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    // 工具输出尾部会追加审批来源标记行（如 [approval: auto]），与负载同处一个文本块；
    // 不剔除则整段 JSON 解析失败 → 图表不渲染。
    val payload = stripApprovalProvenance(outputText)
    val result = runCatching { JsonInstant.parseToJsonElement(payload) }.getOrNull() as? JsonObject
    return (result?.get("success") as? JsonPrimitive)?.booleanOrNull == true
}
