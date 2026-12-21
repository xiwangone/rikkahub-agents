package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Re-schedules every enabled cron job after device reboot or app upgrade. Also:
 *  - applies catchup policy for windows missed during downtime
 *  - flips stranded run rows (started_at_ms in the past with no finished_at_ms) to
 *    'process_killed_replay' so get_job_history shows the truth
 */
class CronBootReceiver :
    BroadcastReceiver(),
    KoinComponent {
    private val scheduler: CronJobScheduler by inject()
    private val repo: ScheduledJobRepository by inject()
    private val runRepo: ScheduledJobRunRepository by inject()
    private val telegramPrefs: me.rerere.rikkahub.data.telegram.TelegramBotPreferences by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Suppress("TooGenericExceptionCaught") // 开机读偏好尽力而为：IOException 之外的解码类 RuntimeException 也降级；刻意不接 Error
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        val pending = goAsync()
        // Boot workflows only fire on a real boot. MY_PACKAGE_REPLACED is an app
        // update, not a boot: firing boot workflows there would run them on every
        // update. Some devices also deliver BOOT_COMPLETED and QUICKBOOT_POWERON
        // for the same boot, so a second onBoot inside the dedup window is dropped.
        val fireBootWorkflows =
            shouldFireBootWorkflows(action, System.currentTimeMillis(), lastBootWorkflowsFiredMs)
        if (fireBootWorkflows) lastBootWorkflowsFiredMs = System.currentTimeMillis()
        scope.launch {
            try {
                sweepStrandedRunRows(context)
                applyCatchupAndSchedule(context)

                // Re-start Telegram bot if it was enabled (existing behavior) AND
                // re-arm the periodic health probe. Both are idempotent — the probe uses
                // ExistingPeriodicWorkPolicy.KEEP so re-arming on every boot is harmless.
                val cfg =
                    try {
                        telegramPrefs.current()
                    } catch (_: IOException) {
                        // 读盘失败与损坏解码（CorruptionException、InvalidProtocolBufferException
                        // 都是 IOException 子类）→ 尽力而为降级
                        null
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // IOException 分支罩不住的解码类 RuntimeException：同名键类型漂移
                        // （ClassCastException）、DataStore 状态异常（IllegalStateException）等。
                        // 开机读偏好本就是尽力而为：降为 null（不启动 bot），而不是让异常从
                        // :49 的 try/finally（无 catch）逃逸成未捕获崩溃。刻意不接 Error——
                        // OOM 级别的问题应当响亮地死。
                        null
                    }
                if (cfg != null && cfg.isUsable) {
                    me.rerere.rikkahub.service.TelegramBotService
                        .start(context)
                    me.rerere.rikkahub.service.TelegramBotHealthWorker
                        .schedule(context)
                }

                // Phase 12 — fire any boot-completed workflows. The dispatcher reads the
                // boot trigger family which has been bound to current matching workflows
                // by TriggerRegistry.start().
                if (fireBootWorkflows) {
                    runCatching {
                        me.rerere.rikkahub.workflow.trigger.WorkflowBootDispatcher
                            .onBoot()
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun sweepStrandedRunRows(context: Context) {
        val cutoff = System.currentTimeMillis() - 30L * 60_000L
        val stranded = runRepo.getStranded(stalenessMs = cutoff)
        if (stranded.isEmpty()) return

        for (row in stranded) {
            runRepo.update(
                row.copy(
                    finishedAtMs = System.currentTimeMillis(),
                    outcome = "process_killed_replay",
                    errorMessage = "worker terminated mid-execute",
                ),
            )
        }

        // Single aggregate notification per boot rather than one per stranded row.
        val jobNames =
            stranded
                .mapNotNull { row -> repo.getById(row.jobId)?.name }
                .distinct()
        val title =
            if (stranded.size == 1) {
                "Scheduled job interrupted"
            } else {
                "${stranded.size} scheduled jobs interrupted"
            }
        val text =
            if (jobNames.size <= 3) {
                jobNames.joinToString(", ")
            } else {
                jobNames.take(3).joinToString(", ") + ", and ${jobNames.size - 3} others"
            }
        postFailureNotification(context, title, text)
    }

    private fun postFailureNotification(
        ctx: Context,
        title: String,
        text: String,
    ) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (nm.getNotificationChannel(CronJobWorker.CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    CronJobWorker.CHANNEL_ID,
                    "Scheduled jobs",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val builder =
            androidx.core.app.NotificationCompat
                .Builder(ctx, CronJobWorker.CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(
                    androidx.core.app.NotificationCompat
                        .BigTextStyle()
                        .bigText(text),
                ).setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
                .setAutoCancel(true)
        try {
            // Fixed notification ID so subsequent boots replace the prior aggregate
            // notification rather than stacking up.
            val aggregateNotifId = Int.MAX_VALUE - 100
            androidx.core.app.NotificationManagerCompat
                .from(ctx)
                .notify(aggregateNotifId, builder.build())
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted — fine
        }
    }

    private suspend fun applyCatchupAndSchedule(context: Context) {
        val nowMs = System.currentTimeMillis()
        val wm = WorkManager.getInstance(context)
        for (job in repo.getEnabled()) {
            // Compute catchup plan based on the job's last fire vs now.
            val plan = CatchupPlanner.plan(job, lastRunMs = job.lastRunAtMs, nowMs = nowMs)

            // Enqueue catchup fires FIRST, then write skipped rows.
            // Write-order matters: if the process dies between enqueue and DB write,
            // no orphan skipped_catchup rows exist for fires that never had a chance.
            for ((idx, delayMs) in plan.fireDelaysMs.withIndex()) {
                val slotMs = plan.fireSlotsMs.getOrNull(idx) ?: job.nextRunAtMs ?: nowMs
                val req =
                    OneTimeWorkRequestBuilder<CronJobWorker>()
                        .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                        .setBackoffCriteria(
                            androidx.work.BackoffPolicy.EXPONENTIAL,
                            30L,
                            TimeUnit.SECONDS,
                        )
                        .setInputData(
                            Data.Builder()
                                .putString(CronJobWorker.KEY_JOB_ID, job.id)
                                .putLong(CronJobWorker.KEY_SCHEDULED_AT_MS, slotMs)
                                .build(),
                        )
                        .build()
                // 原始窗口时间作稳定唯一名：重复开机广播以 KEEP 幂等入队，
                // 不替换已排队的同一窗口补发。
                wm.enqueueUniqueWork(
                    "cron_job_${job.id}_catchup_$slotMs",
                    ExistingWorkPolicy.KEEP,
                    req,
                )
            }

            // Record skipped_catchup rows for windows we deliberately drop (after enqueue).
            for (i in 0 until plan.skippedCatchupCount) {
                val skippedSlotMs = plan.skippedSlotsMs.getOrNull(i) ?: nowMs
                runRepo.insert(
                    ScheduledJobRunEntity(
                        id =
                            kotlin.uuid.Uuid
                                .random()
                                .toString(),
                        jobId = job.id,
                        mode = job.mode,
                        scheduledAtMs = skippedSlotMs,
                        startedAtMs = nowMs,
                        finishedAtMs = nowMs,
                        outcome = "skipped_catchup",
                        conversationId = null,
                        errorMessage = null,
                    ),
                )
            }

            // Schedule the next REGULAR fire (does not interfere with catchups above).
            scheduler.schedule(job)
        }
    }

    companion object {
        /**
         * Window inside which a second boot broadcast for the same boot is ignored.
         * Some devices deliver both BOOT_COMPLETED and QUICKBOOT_POWERON; a genuine
         * second boot is always further apart than a reboot cycle.
         */
        internal const val BOOT_WORKFLOW_DEDUP_WINDOW_MS = 60_000L

        @Volatile private var lastBootWorkflowsFiredMs = 0L

        /**
         * Whether this broadcast should fire boot-completed workflows: only a real
         * boot action, and only if no boot workflows fired recently in this process.
         * MY_PACKAGE_REPLACED (app update) must not fire them.
         */
        internal fun shouldFireBootWorkflows(
            action: String?,
            nowMs: Long,
            lastFiredMs: Long,
        ): Boolean {
            if (action != Intent.ACTION_BOOT_COMPLETED &&
                action != "android.intent.action.QUICKBOOT_POWERON"
            ) {
                return false
            }
            // 0 是"从未触发过"的初始值：第一次开机必然触发，不受去重窗口限制。
            // 不加这支，nowMs 小于窗口时（例如单元测试用小时间）首次开机也会被误拦。
            if (lastFiredMs == 0L) return true
            return nowMs - lastFiredMs >= BOOT_WORKFLOW_DEDUP_WINDOW_MS
        }
    }
}
