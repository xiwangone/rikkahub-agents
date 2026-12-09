package me.rerere.rikkahub.ui.activity

import android.app.ActivityManager
import android.content.Context
import android.os.Process

/**
 * 重启跳板进程的判定：是否跑在重启跳板进程里（进程名 = 包名 + ":restart"，见
 * [RestartTrampolineActivity]）。
 * minSdk 26 拿不到 Application.getProcessName()（API 28+），用 ActivityManager 按 pid 查。
 */
object RestartTrampoline {
    fun isRestartProcess(context: Context): Boolean {
        val myPid = Process.myPid()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return am.runningAppProcesses?.any {
            it.pid == myPid && it.processName == "${context.packageName}:restart"
        } == true
    }
}
