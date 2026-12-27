package me.rerere.rikkahub.utils

import android.content.Context
import androidx.core.content.edit
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "CrashHandler"
private const val PREFS_NAME = "crash_handler"
private const val KEY_CRASHED = "crashed"
private const val KEY_STACKTRACE = "stacktrace"
private const val MAX_STACKTRACE_LENGTH = 8000

object CrashHandler {
    fun install(context: Context) {
        val appContext = context.applicationContext
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (isEngineBindFailure(throwable)) {
                // ktor CIO 引擎协程里的端口占用：调用方（DebugApiManager / LocalMcpServerManager /
                // WebServerManager）对同一次失败已各自拿到受控结果并复位状态，这里只留痕不杀进程 ——
                // 否则一次端口冲突 = 启动即崩循环（崩溃快照实证）
                AppLog.e(TAG, "ignored engine bind failure on thread ${thread.name}: ${throwable.message}")
                return@setDefaultUncaughtExceptionHandler
            }
            AppLog.e(TAG, "Uncaught exception on thread ${thread.name}", throwable)
            markCrashed(appContext, thread, throwable)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    /**
     * 判据要窄：异常本身是 [java.net.BindException]，且栈帧来自 ktor CIO 服务端引擎（R8 保留
     * 库类名，故 className 前缀可核对）。其余绑定失败（如文件描述符、其它组件）照旧当崩溃处理。
     */
    private fun isEngineBindFailure(throwable: Throwable): Boolean {
        if (throwable !is java.net.BindException) return false
        return throwable.stackTrace.any { it.className.startsWith("io.ktor.server.cio.") }
    }

    fun hasCrashed(context: Context): Boolean =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CRASHED, false)

    fun getStackTrace(context: Context): String? =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STACKTRACE, null)

    fun clearCrashed(context: Context) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { remove(KEY_CRASHED).remove(KEY_STACKTRACE) }
    }

    private fun markCrashed(
        context: Context,
        thread: Thread,
        throwable: Throwable,
    ) {
        val stackTrace =
            LogRedactor.maskText(
                buildString {
                    appendLine("Thread: ${thread.name}")
                    appendLine(throwable.stackTraceToString())
                },
            ).take(MAX_STACKTRACE_LENGTH)
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit(commit = true) {
                putBoolean(KEY_CRASHED, true)
                putString(KEY_STACKTRACE, stackTrace)
            } // commit() 同步写入，确保崩溃前写完

        // 崩溃快照：堆栈 + 应用日志尾部 + 请求日志尾部，写带时间戳的归档文件（尽力同步，崩溃时不再开线程）
        persistCrashSnapshot(context, thread, throwable)
    }

    private fun persistCrashSnapshot(
        context: Context,
        thread: Thread,
        throwable: Throwable,
    ) {
        val dir = context.getDir("crash", Context.MODE_PRIVATE)
        dir.mkdirs()
        val appLogTail = me.rerere.rikkahub.data.log.AppLog.getLogs().take(50).asReversed().joinToString("\n") {
            java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS", java.util.Locale.getDefault()).withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(it.timestamp)) +
                " ${it.level} ${it.tag}: ${it.message}"
        }
        val requestTail = me.rerere.common.android.Logging.getRecentLogs().filterIsInstance<me.rerere.common.android.LogEntry.RequestLog>().take(20).joinToString("\n") {
            "[HTTP] ${it.method} ${it.url} code=${it.responseCode} dur=${it.durationMs}ms err=${it.error ?: "-"}"
        }
        val lifecycleTail = me.rerere.rikkahub.data.log.FileLogSink.recentLines(
            me.rerere.rikkahub.data.log.FileLogSink.KIND_LIFECYCLE,
            30,
        )
        val content =
            buildString {
                appendLine("=== Crash Snapshot ${java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.now())} ===")
                appendLine("Thread: ${thread.name}")
                appendLine()
                // Stack traces carry exception messages that may embed URLs, file
                // paths or credentials: redact like the two tails below.
                appendLine(me.rerere.rikkahub.utils.LogRedactor.maskText(throwable.stackTraceToString()))
                appendLine()
                appendLine("--- AppLog tail (50) ---")
                appendLine(me.rerere.rikkahub.utils.LogRedactor.maskText(appLogTail))
                appendLine()
                appendLine("--- Request tail (20) ---")
                appendLine(me.rerere.rikkahub.utils.LogRedactor.maskText(requestTail))
                appendLine()
                appendLine("--- Lifecycle tail (30) ---")
                appendLine(lifecycleTail)
            }
        runCatching {
            // 快照按时间归档：crash-<时间戳>.txt，便于按日期回溯多起崩溃现场；
            // 清理 7 天前的旧快照，避免目录无限增长
            val stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", java.util.Locale.US)
                .withZone(java.time.ZoneId.systemDefault())
                .format(java.time.Instant.now())
            val file = java.io.File(dir, "crash-$stamp.txt")
            val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
            dir.listFiles { f -> f.name.startsWith("crash-") && f.lastModified() < cutoff }
                ?.forEach { it.delete() }
            file.writeText(content, Charsets.UTF_8)
        }
        me.rerere.rikkahub.data.log.FileLogSink.flush()
    }
}
