package me.rerere.rikkahub.qa

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.LocalNavController

/**
 * 聊天空态一键测试卡片：仅在 debug / FLAG_TEST_ONLY 构建或用户显式开启
 * 「AI 自动化模式（实验）」时渲染；普通正式包默认完全隐藏。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QaChatQuickCard(
    aiAutomationModeEnabled: Boolean,
    onSendPrompt: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val visible = QaBuildPolicy.isWriteAllowed(QaBuildPolicy.isTestBuild(context), aiAutomationModeEnabled)
    if (!visible) return

    val navController = LocalNavController.current
    val cardTitle = stringResource(R.string.qa_chat_quick_card_title)
    val cardSubtitle = stringResource(R.string.qa_chat_quick_card_subtitle)
    val approvalLabel = stringResource(R.string.qa_chat_quick_action_approval)
    val approvalPrompt = stringResource(R.string.qa_chat_quick_prompt_approval)
    val hardlineLabel = stringResource(R.string.qa_chat_quick_action_hardline)
    val hardlinePrompt = stringResource(R.string.qa_chat_quick_prompt_hardline)
    val workspaceLabel = stringResource(R.string.qa_chat_quick_action_workspace)
    val workspacePrompt = stringResource(R.string.qa_chat_quick_prompt_workspace)
    val openApprovalsLabel = stringResource(R.string.qa_chat_quick_action_open_approvals)

    ElevatedCard(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag("qa_chat_quick_card")
                .semantics { contentDescription = cardTitle },
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = cardTitle,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = cardSubtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalButton(
                    onClick = { onSendPrompt(approvalPrompt) },
                    modifier =
                        Modifier
                            .testTag("qa_quick_action_approval")
                            .semantics { contentDescription = approvalLabel },
                ) {
                    Text(approvalLabel)
                }
                FilledTonalButton(
                    onClick = { onSendPrompt(hardlinePrompt) },
                    modifier =
                        Modifier
                            .testTag("qa_quick_action_hardline")
                            .semantics { contentDescription = hardlineLabel },
                ) {
                    Text(hardlineLabel)
                }
                FilledTonalButton(
                    onClick = { onSendPrompt(workspacePrompt) },
                    modifier =
                        Modifier
                            .testTag("qa_quick_action_workspace")
                            .semantics { contentDescription = workspaceLabel },
                ) {
                    Text(workspaceLabel)
                }
                OutlinedButton(
                    onClick = { navController.navigate(Screen.SettingToolApprovals) },
                    modifier =
                        Modifier
                            .testTag("qa_quick_action_open_approvals")
                            .semantics { contentDescription = openApprovalsLabel },
                ) {
                    Text(openApprovalsLabel)
                }
            }
        }
    }
}
