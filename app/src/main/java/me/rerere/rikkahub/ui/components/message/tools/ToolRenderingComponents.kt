package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.APPROVAL_SCOPE_ALWAYS
import me.rerere.ai.ui.APPROVAL_SCOPE_CHAT
import me.rerere.rikkahub.R

/** Visual status shared by registered, generic and MCP tool steps. */
enum class ToolStepStatus {
    RUNNING,
    NEEDS_APPROVAL,
    APPROVED_ONCE,
    APPROVED_CHAT,
    APPROVED_ALWAYS,
    /** 快速模型预审放行（未经用户批准），与用户批准的三种范围分开显示。 */
    AUTO_APPROVED,
    COMPLETED,
    FAILED,
    DENIED,
    INTERRUPTED,
    /** 执行已开始、结果没回来就被打断（与从未开始的 [INTERRUPTED] 区分）。 */
    CUT_OFF,
}

/**
 * 失败的分支类型：来自统一错误信封的 `data.recovery`（对齐 gRPC status code）。
 * 只影响 FAILED 徽标的文案与配色，不改变 [ToolStepStatus] 的语义与既有调用点。
 */
enum class ToolFailureKind {
    /** retry：瞬时故障，可退避重试。 */
    RETRYABLE,

    /** fix_param：调用方可修复（改参 / 换标识 / 先修环境），别无脑重试。 */
    NEEDS_FIX_PARAM,

    /** abort：重试无意义（权限 / 未实现 / 内部错误），放弃并上报。 */
    ABORT,
}

/** `data.recovery` → 徽标用的失败分支；取值不认识或缺失时返回 null（保持原 FAILED 外观）。 */
internal fun resolveToolFailureKind(recovery: String?): ToolFailureKind? =
    when (recovery?.trim()?.lowercase()) {
        "retry" -> ToolFailureKind.RETRYABLE
        "fix_param" -> ToolFailureKind.NEEDS_FIX_PARAM
        "abort" -> ToolFailureKind.ABORT
        else -> null
    }

/** 批准范围键 → 徽标/详情用的文案。未知取值一律按「允许一次」处理（旧数据无范围概念）。 */
internal fun approvalScopeStringRes(scope: String): Int =
    when (scope) {
        APPROVAL_SCOPE_ALWAYS -> R.string.chat_message_tool_approve_always
        APPROVAL_SCOPE_CHAT -> R.string.chat_message_tool_approve_chat
        else -> R.string.chat_message_tool_approve_once
    }

/** 中断发生的时机：决定徽标是「已中断」还是「已打断」。 */
enum class ToolInterruptKind {
    /** 从未开始执行就被中断。 */
    BEFORE_EXECUTION,

    /** 已开始执行、结果没回来就被打断。 */
    MID_EXECUTION,
}

/** [resolveToolStepStatus] 的 approvedScope 取此值时表示快速模型预审放行（非用户批准）。 */
internal const val AUTO_APPROVED_MARK = "auto_approved"

/** Pure status mapping: explicit approval state wins, then execution, then result evidence. */
internal fun resolveToolStepStatus(
    isPending: Boolean,
    isDenied: Boolean,
    isExecuted: Boolean,
    success: Boolean?,
    exitCode: String?,
    hasError: Boolean,
    isInterruptedAttempt: Boolean = false,
    approvedScope: String? = null,
    interruptKind: ToolInterruptKind? = null,
): ToolStepStatus =
    when {
        isDenied -> ToolStepStatus.DENIED
        interruptKind == ToolInterruptKind.MID_EXECUTION -> ToolStepStatus.CUT_OFF
        interruptKind == ToolInterruptKind.BEFORE_EXECUTION -> ToolStepStatus.INTERRUPTED
        isPending -> ToolStepStatus.NEEDS_APPROVAL
        // 执行已开始、结果没回来：与「从未开始」区分，显示「已打断」。
        isInterruptedAttempt -> ToolStepStatus.CUT_OFF
        // 已批准但还没执行：徽标显示当时批的范围；执行完成后主状态按执行结果，
        // 范围改由卡片详情里的一行保留（见 ChatMessageToolStep）。
        approvedScope == AUTO_APPROVED_MARK && !isExecuted -> ToolStepStatus.AUTO_APPROVED
        approvedScope != null && !isExecuted ->
            when (approvedScope) {
                APPROVAL_SCOPE_ALWAYS -> ToolStepStatus.APPROVED_ALWAYS
                APPROVAL_SCOPE_CHAT -> ToolStepStatus.APPROVED_CHAT
                else -> ToolStepStatus.APPROVED_ONCE
            }
        !isExecuted -> ToolStepStatus.RUNNING
        success == false || (exitCode != null && exitCode != "0") || hasError -> ToolStepStatus.FAILED
        else -> ToolStepStatus.COMPLETED
    }

/** Compact status chip used in every tool step title row. */
@Composable
fun ToolStatusBadge(
    status: ToolStepStatus,
    modifier: Modifier = Modifier,
    failureKind: ToolFailureKind? = null,
) {
    val colorScheme = MaterialTheme.colorScheme
    val (labelRes, containerColor, contentColor) =
        when (status) {
            ToolStepStatus.RUNNING ->
                Triple(
                    R.string.chat_server_tool_in_progress,
                    colorScheme.surfaceContainerHigh,
                    colorScheme.onSurfaceVariant,
                )
            ToolStepStatus.NEEDS_APPROVAL ->
                Triple(
                    R.string.tool_status_needs_approval,
                    colorScheme.primaryContainer,
                    colorScheme.onPrimaryContainer,
                )
            ToolStepStatus.APPROVED_ONCE ->
                Triple(
                    R.string.chat_message_tool_approve_once,
                    colorScheme.tertiaryContainer,
                    colorScheme.onTertiaryContainer,
                )
            ToolStepStatus.APPROVED_CHAT ->
                Triple(
                    R.string.chat_message_tool_approve_chat,
                    colorScheme.tertiaryContainer,
                    colorScheme.onTertiaryContainer,
                )
            ToolStepStatus.APPROVED_ALWAYS ->
                Triple(
                    R.string.chat_message_tool_approve_always,
                    colorScheme.tertiaryContainer,
                    colorScheme.onTertiaryContainer,
                )
            ToolStepStatus.AUTO_APPROVED ->
                Triple(
                    R.string.chat_message_tool_auto_approved,
                    colorScheme.secondaryContainer,
                    colorScheme.onSecondaryContainer,
                )
            ToolStepStatus.COMPLETED ->
                Triple(
                    R.string.chat_server_tool_completed,
                    colorScheme.secondaryContainer,
                    colorScheme.onSecondaryContainer,
                )
            ToolStepStatus.FAILED ->
                when (failureKind) {
                    // 可重试：瞬时故障，用提示色而非错误色，避免用户当成硬失败
                    ToolFailureKind.RETRYABLE ->
                        Triple(
                            R.string.tool_status_failed_retryable,
                            colorScheme.tertiaryContainer,
                            colorScheme.onTertiaryContainer,
                        )
                    ToolFailureKind.NEEDS_FIX_PARAM ->
                        Triple(
                            R.string.tool_status_failed_needs_fix,
                            colorScheme.errorContainer,
                            colorScheme.onErrorContainer,
                        )
                    // 重试无意义：用中性色把「已结束、不用再试」与「参数写错了」区分开
                    ToolFailureKind.ABORT ->
                        Triple(
                            R.string.tool_status_failed_giving_up,
                            colorScheme.surfaceContainerHighest,
                            colorScheme.onSurfaceVariant,
                        )
                    null ->
                        Triple(
                            R.string.chat_server_tool_failed,
                            colorScheme.errorContainer,
                            colorScheme.onErrorContainer,
                        )
                }
            ToolStepStatus.DENIED ->
                Triple(
                    R.string.chat_message_tool_denied,
                    colorScheme.errorContainer,
                    colorScheme.onErrorContainer,
                )
            // 中断与打断共用提示色（tertiaryContainer，仓内「橙色」既定口径，
            // 与可重试失败同款），与红色的「已拒绝」区分；两者靠文案区分。
            ToolStepStatus.INTERRUPTED ->
                Triple(
                    R.string.tool_status_interrupted,
                    colorScheme.tertiaryContainer,
                    colorScheme.onTertiaryContainer,
                )
            ToolStepStatus.CUT_OFF ->
                Triple(
                    R.string.tool_status_cut_off,
                    colorScheme.tertiaryContainer,
                    colorScheme.onTertiaryContainer,
                )
        }
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, contentColor.copy(alpha = 0.12f)),
    ) {
        Text(
            text = stringResource(labelRes),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            style = MaterialTheme.typography.labelSmallEmphasized,
            maxLines = 1,
        )
    }
}

/**
 * Shared inset surface for all inline tool summaries. Tool-specific renderers only supply content;
 * spacing, surface treatment and corner shape stay consistent across output families.
 */
@Composable
fun ToolSummarySurface(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}
