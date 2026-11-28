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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R

/**
 * debug / FLAG_TEST_ONLY 构建的冷启动大字红字警告弹窗。
 * 普通正式包不渲染此弹窗；自动化脚本可通过 `qa_test_warning_confirm` 或
 * `QaBridgeProvider` 的 `dismiss_test_warning` 方法关闭。
 */
@Composable
fun QaTestBuildWarningDialogHost() {
    val context = LocalContext.current
    if (!QaBuildPolicy.isTestBuild(context)) return
    val dismissed by QaBuildPolicy.testWarningDismissed.collectAsStateWithLifecycle()
    if (dismissed) return

    @OptIn(ExperimentalComposeUiApi::class)
    AlertDialog(
        onDismissRequest = { /* 必须显式确认或通过桥接关闭 */ },
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.errorContainer,
        titleContentColor = MaterialTheme.colorScheme.error,
        textContentColor = MaterialTheme.colorScheme.onErrorContainer,
        title = {
            Text(
                text = stringResource(R.string.qa_test_build_warning_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.ExtraBold,
                color = MaterialTheme.colorScheme.error,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.qa_test_build_warning_body),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        },
        confirmButton = {
            val confirmDesc = stringResource(R.string.qa_test_build_warning_confirm)
            Button(
                onClick = { QaBuildPolicy.dismissTestWarning() },
                colors =
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                modifier = Modifier.testTag("qa_test_warning_confirm").semantics { contentDescription = confirmDesc },
            ) {
                Text(
                    text = confirmDesc,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
    )
}
