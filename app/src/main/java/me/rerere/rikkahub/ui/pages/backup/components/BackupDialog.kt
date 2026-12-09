package me.rerere.rikkahub.ui.pages.backup.components

import android.content.Context
import android.content.Intent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.ui.activity.RestartTrampolineActivity
import kotlin.system.exitProcess

private const val TAG = "BackupDialog"

@Composable
fun BackupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_page_restart_app)) },
        text = { Text(stringResource(R.string.backup_page_restart_desc)) },
        confirmButton = {
            Button(
                onClick = {
                    restartApp(context)
                },
            ) {
                Text(stringResource(R.string.backup_page_restart_app))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

/**
 * 重启 App：拉起跑在独立 `:restart` 进程里的 [RestartTrampolineActivity]，由它杀掉主进程
 * 再拉起启动页。只 exitProcess 不安排拉起时，进程死后停在桌面，必须手动点图标才能回来。
 *
 * 不能用 AlarmManager 安排拉起：闹钟触发时主进程已死、App 没有可见窗口，后台启动 Activity
 * 的限制（BAL）会把拉起拦掉（普通闹钟与 setAlarmClock 两种安排都会落到 BAL_BLOCK
 * 被拦，新进程空转、界面回不到前台）。跳板是前台 Activity，从它拉起属于前台启动，不受限。
 * 跳板拉不起时退回直接退出（不比旧行为更差），只记日志。
 */
private fun restartApp(context: Context) {
    runCatching {
        val intent =
            Intent(context, RestartTrampolineActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }.onFailure {
        AppLog.w(TAG, "failed to start restart trampoline, exiting without relaunch", it)
        exitProcess(0)
    }
}
