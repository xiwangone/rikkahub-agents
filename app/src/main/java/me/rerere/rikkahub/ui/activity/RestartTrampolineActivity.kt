package me.rerere.rikkahub.ui.activity

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.util.Log
import androidx.activity.ComponentActivity

/**
 * 重启跳板：跑在独立的 `:restart` 进程里，负责杀掉主进程再拉起启动页。
 * 由 [me.rerere.rikkahub.ui.pages.backup.components.BackupDialog] 在前台直接拉起。
 *
 * 不能用 AlarmManager 安排拉起：闹钟触发时主进程已死、App 没有可见窗口，后台启动 Activity
 * 的限制（BAL）会把拉起拦掉（普通闹钟与 setAlarmClock 两种安排都会落到 BAL_BLOCK
 * 被拦，新进程空转、界面回不到前台）。跳板是前台可见的 Activity（半透明、无界面），
 * 从它拉起启动页属于前台启动，不受 BAL 限制；它又和主进程不在同一个进程，杀主进程不会
 * 连自己一起杀。
 *
 * 本进程在 [me.rerere.rikkahub.RikkaHubApp.attachBaseContext] 里跳过待还原应用、在
 * [me.rerere.rikkahub.RikkaHubApp.onCreate] 里跳过重初始化，只做杀与拉这两件事：
 * 待还原（PendingDatabaseRestore）会拒绝“已有其他 App 进程在跑”时再起一个进程，跳板
 * 不跳过它的话连 Application 都建不起来；跳板本就不碰数据库，待还原留给随后重启的
 * 主进程在启动时应用。
 */
class RestartTrampolineActivity : ComponentActivity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 不设界面：半透明主题，主进程死前下面还是备份页。
    }

    override fun onResume() {
        super.onResume()
        if (handled) return
        handled = true
        runCatching {
            killMainProcess()
            val launchIntent =
                packageManager.getLaunchIntentForPackage(packageName)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            if (launchIntent != null) {
                startActivity(launchIntent)
            } else {
                Log.w(TAG, "no launch intent for $packageName, cannot relaunch")
            }
        }.onFailure {
            Log.w(TAG, "restart trampoline failed", it)
        }
        finish()
        // 光 finish() 不够：Activity 销毁后进程还会以空进程缓存着，而待还原
        // （PendingDatabaseRestore）会拒绝“已有其他 App 进程在跑”时启动新主进程——
        // 不把自己彻底杀掉，新主进程会在 Application 创建时被同一个拒绝拦死。
        // startActivity 的请求已经进了系统队列，杀自己不会取消它。
        Process.killProcess(Process.myPid())
    }

    /**
     * 杀掉主进程（进程名就是包名）；本进程名是包名 + ":restart"，不会误杀自己。
     * 主进程已经死了就什么都不做。
     */
    private fun killMainProcess() {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mainPid =
            am.runningAppProcesses?.firstOrNull { it.processName == packageName }?.pid
                ?: return
        if (mainPid != Process.myPid()) {
            Process.killProcess(mainPid)
        }
    }

    companion object {
        private const val TAG = "RestartTrampoline"
    }
}
