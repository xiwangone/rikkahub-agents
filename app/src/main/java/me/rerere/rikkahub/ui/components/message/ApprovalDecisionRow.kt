package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChat
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Infinity01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R

/** 审批决策（与来源无关）：允许一次 / 本会话允许 / 总是允许 / 拒绝。 */
internal enum class ApprovalDecision { Once, ChatScope, Always, Deny }

/** 按钮内图标尺寸：够看清，又不挤压文案。 */
private val APPROVAL_ICON_SIZE = 14.dp

/**
 * 判断审批按钮组是否应切为均衡两行布局：
 * - 中文等短文案（最长 <= 6 字符）且可用宽度充足（>= 300dp）时保持紧凑单行；
 * - 英文 / 俄文等较长文案（如 "Allow in this chat"）或窄屏下切为 2+2（或 1+2）均衡两行，
 *   避免中间按钮在 1/4 宽度内截断成省略号，同时避免单按钮孤立居中。
 */
internal fun shouldUseTwoRowApprovalLayout(
    labels: List<String>,
    availableWidthDp: Int,
): Boolean {
    if (labels.size <= 2) return false
    val maxLen = labels.maxOfOrNull { it.length } ?: 0
    if (availableWidthDp < 300) return true
    if (labels.size >= 4 && maxLen >= 8 && availableWidthDp < 480) return true
    if (labels.size == 3 && maxLen >= 12 && availableWidthDp < 400) return true
    return false
}

/**
 * 审批决策按钮组（**与来源解耦**）：本地工具卡与远端审批卡共用同一套按钮、尺寸与文案，
 * 避免两处各写一遍导致能力与外观漂移。
 */
@Composable
internal fun ApprovalDecisionRow(
    inFlight: Boolean,
    onDecision: (ApprovalDecision) -> Unit,
    modifier: Modifier = Modifier,
    showAlwaysAllow: Boolean = true,
    showChatScope: Boolean = true,
    chatScopeLabel: String? = null,
) {
    val enabled = !inFlight
    val compactPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
    val denyLabel = stringResource(R.string.chat_message_tool_deny)
    val chatLabel = chatScopeLabel ?: stringResource(R.string.chat_message_tool_approve_chat)
    val alwaysLabel = stringResource(R.string.chat_message_tool_approve_always)
    val onceLabel = stringResource(R.string.chat_message_tool_approve_once)
    val visibleLabels = buildList {
        add(denyLabel)
        if (showChatScope) add(chatLabel)
        if (showAlwaysAllow) add(alwaysLabel)
        add(onceLabel)
    }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val useTwoRows =
            shouldUseTwoRowApprovalLayout(
                labels = visibleLabels,
                availableWidthDp = maxWidth.value.toInt(),
            )
        if (useTwoRows) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (showChatScope) {
                        FilledTonalButton(
                            onClick = { if (enabled) onDecision(ApprovalDecision.ChatScope) },
                            enabled = enabled,
                            contentPadding = compactPadding,
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .testTag("approval_btn_chat")
                                    .semantics { contentDescription = chatLabel },
                        ) {
                            Icon(
                                imageVector = HugeIcons.BubbleChat,
                                contentDescription = null,
                                modifier = Modifier.size(APPROVAL_ICON_SIZE),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = chatLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    if (showAlwaysAllow) {
                        FilledTonalButton(
                            onClick = { if (enabled) onDecision(ApprovalDecision.Always) },
                            enabled = enabled,
                            contentPadding = compactPadding,
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .testTag("approval_btn_always")
                                    .semantics { contentDescription = alwaysLabel },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Infinity01,
                                contentDescription = null,
                                modifier = Modifier.size(APPROVAL_ICON_SIZE),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = alwaysLabel,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TextButton(
                        onClick = { if (enabled) onDecision(ApprovalDecision.Deny) },
                        enabled = enabled,
                        contentPadding = compactPadding,
                        colors =
                            ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        modifier =
                            Modifier
                                .weight(1f)
                                .height(40.dp)
                                .testTag("approval_btn_deny")
                                .semantics { contentDescription = denyLabel },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = null,
                            modifier = Modifier.size(APPROVAL_ICON_SIZE),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = denyLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Button(
                        onClick = { if (enabled) onDecision(ApprovalDecision.Once) },
                        enabled = enabled,
                        contentPadding = compactPadding,
                        colors = ButtonDefaults.buttonColors(),
                        modifier =
                            Modifier
                                .weight(1f)
                                .height(40.dp)
                                .testTag("approval_btn_once")
                                .semantics { contentDescription = onceLabel },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(APPROVAL_ICON_SIZE),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = onceLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TextButton(
                    onClick = { if (enabled) onDecision(ApprovalDecision.Deny) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    colors =
                        ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    modifier =
                        Modifier
                            .weight(0.8f)
                            .height(40.dp)
                            .testTag("approval_btn_deny")
                            .semantics { contentDescription = denyLabel },
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = null,
                        modifier = Modifier.size(APPROVAL_ICON_SIZE),
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = denyLabel,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (showChatScope) {
                    FilledTonalButton(
                        onClick = { if (enabled) onDecision(ApprovalDecision.ChatScope) },
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier =
                            Modifier
                                .weight(1.1f)
                                .height(40.dp)
                                .testTag("approval_btn_chat")
                                .semantics { contentDescription = chatLabel },
                    ) {
                        Icon(
                            imageVector = HugeIcons.BubbleChat,
                            contentDescription = null,
                            modifier = Modifier.size(APPROVAL_ICON_SIZE),
                        )
                        Spacer(Modifier.width(2.dp))
                        Text(
                            text = chatLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                if (showAlwaysAllow) {
                    FilledTonalButton(
                        onClick = { if (enabled) onDecision(ApprovalDecision.Always) },
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier =
                            Modifier
                                .weight(1.1f)
                                .height(40.dp)
                                .testTag("approval_btn_always")
                                .semantics { contentDescription = alwaysLabel },
                    ) {
                        Icon(
                            imageVector = HugeIcons.Infinity01,
                            contentDescription = null,
                            modifier = Modifier.size(APPROVAL_ICON_SIZE),
                        )
                        Spacer(Modifier.width(2.dp))
                        Text(
                            text = alwaysLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                Button(
                    onClick = { if (enabled) onDecision(ApprovalDecision.Once) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    colors = ButtonDefaults.buttonColors(),
                    modifier =
                        Modifier
                            .weight(1.1f)
                            .height(40.dp)
                            .testTag("approval_btn_once")
                            .semantics { contentDescription = onceLabel },
                ) {
                    Icon(
                        imageVector = HugeIcons.Tick01,
                        contentDescription = null,
                        modifier = Modifier.size(APPROVAL_ICON_SIZE),
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = onceLabel,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}
