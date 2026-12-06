package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Remove01
import androidx.compose.foundation.layout.heightIn

/**
 * 聚焦时把字段滚进可视范围（键盘弹出后不被遮挡）。
 */
@Composable
private fun rememberBringIntoViewModifier(): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    return Modifier
        .bringIntoViewRequester(requester)
        .onFocusChanged { state ->
            if (state.isFocused) scope.launch { requester.bringIntoView() }
        }
}

@Composable
fun CompressContextDialog(
    onDismiss: () -> Unit,
    onConfirm: (additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int) -> Unit,
    // 当前对话消息总数：保留条数不得超过 total - 1，否则压缩必抛错。
    totalMessages: Int = Int.MAX_VALUE,
) {
    var additionalPrompt by remember { mutableStateOf("") }
    var selectedTokens by remember { mutableIntStateOf(2000) }
    // 上限 = total - 1（至少留一条可压缩）；total 未知时沿用旧默认 32。
    val maxKeepRecent = maxOf(totalMessages - 1, 0)
    var keepRecentMessages by remember(totalMessages) { mutableIntStateOf(minOf(32, maxKeepRecent)) }
    val tokenOptions = listOf(500, 1000, 2000, 4000)

    // 确认后压缩在后台进行，弹窗直接关掉：聊天页显示压缩中，完成/失败由聊天页反馈
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.chat_page_compress_context_title))
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 380.dp)
                    .imePadding()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(stringResource(R.string.chat_page_compress_context_desc))

                // Token size selector
                Text(
                    text = stringResource(R.string.chat_page_compress_target_tokens),
                    style = MaterialTheme.typography.labelMedium,
                )
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    tokenOptions.forEachIndexed { index, tokens ->
                        SegmentedButton(
                            selected = selectedTokens == tokens,
                            onClick = { selectedTokens = tokens },
                            shape =
                                SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = tokenOptions.size,
                                ),
                        ) {
                            Text("$tokens")
                        }
                    }
                }

                // Keep recent messages stepper (avoids keyboard pop-up and negative/empty input states)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.chat_page_compress_keep_recent),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalIconButton(
                        onClick = { if (keepRecentMessages > 0) keepRecentMessages-- },
                        enabled = keepRecentMessages > 0,
                    ) {
                        Icon(HugeIcons.Remove01, contentDescription = null)
                    }
                    Text(
                        text = keepRecentMessages.toString(),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(min = 40.dp),
                    )
                    FilledTonalIconButton(
                        onClick = { if (keepRecentMessages < maxKeepRecent) keepRecentMessages++ },
                        enabled = keepRecentMessages < maxKeepRecent,
                    ) {
                        Icon(HugeIcons.Add01, contentDescription = null)
                    }
                }

                // Additional context input
                OutlinedTextField(
                    value = additionalPrompt,
                    onValueChange = { additionalPrompt = it },
                    label = {
                        Text(stringResource(R.string.chat_page_compress_additional_prompt))
                    },
                    placeholder = {
                        Text(stringResource(R.string.chat_page_compress_additional_prompt_hint))
                    },
                    modifier = Modifier.fillMaxWidth().then(rememberBringIntoViewModifier()),
                    maxLines = 4,
                )

                // Warning text
                Text(
                    text = stringResource(R.string.chat_page_compress_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(additionalPrompt, selectedTokens, keepRecentMessages)
                    onDismiss()
                },
                // 空对话无事可压：禁用确认，避免发起必定失败的压缩。
                enabled = totalMessages > 0,
            ) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
