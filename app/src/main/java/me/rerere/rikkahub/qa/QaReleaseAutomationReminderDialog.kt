package me.rerere.rikkahub.qa

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.context.LocalSettings

/**
 * 正式包 AI 自动化模式开启后的冷启动常驻提醒，防开完忘关。
 * 测试包已有冷启动警告，不重复弹；开关关时不渲染；本次启动点确认后不再弹出，重启重弹。
 * 设置页开关行本身已常显启用状态（红色底 + 启用文案），这里补的是正式包缺失的冷启动提醒。
 */
@Composable
fun QaReleaseAutomationReminderDialogHost() {
    val context = LocalContext.current
    val settings = LocalSettings.current
    if (!QaBuildPolicy.shouldShowReleaseReminder(
            isTestBuild = QaBuildPolicy.isTestBuild(context),
            aiAutomationModeEnabled = settings.aiAutomationModeEnabled,
        )
    ) return
    val dismissed by QaBuildPolicy.releaseReminderDismissed.collectAsStateWithLifecycle()
    if (dismissed) return

    @OptIn(ExperimentalComposeUiApi::class)
    AlertDialog(
        onDismissRequest = { /* 必须显式确认 */ },
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.errorContainer,
        titleContentColor = MaterialTheme.colorScheme.error,
        textContentColor = MaterialTheme.colorScheme.onErrorContainer,
        title = {
            Text(
                text = stringResource(R.string.qa_release_automation_reminder_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.error,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.qa_release_automation_reminder_body),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        },
        confirmButton = {
            val confirmDesc = stringResource(R.string.qa_test_build_warning_confirm)
            Button(
                onClick = { QaBuildPolicy.dismissReleaseReminder() },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                modifier =
                    Modifier
                        .testTag("qa_release_automation_reminder_confirm")
                        .semantics { contentDescription = confirmDesc },
            ) {
                Text(
                    text = confirmDesc,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
    )
}
