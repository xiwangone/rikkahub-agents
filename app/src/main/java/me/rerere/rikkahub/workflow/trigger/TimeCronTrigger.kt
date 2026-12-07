package me.rerere.rikkahub.workflow.trigger

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.data.log.AppLog

/**
 * Phase 12 — time / cron family.
 *
 * Reuses WorkManager (same backend as scheduled jobs) but with workflow-scoped unique-work
 * names so one workflow's schedule doesn't collide with another's, and so unsync removes
 * exactly the disabled workflow's worker without touching anything else.
 *
 * v1 supports the time_of_day + days_of_week subset. The `cron` field is also accepted
 * (per spec — same dialect as scheduled jobs): `@every Ns`, `@hourly`, `@daily`, `@weekly`
 * map to fixed periods, and arbitrary 5-field cron runs on the one-shot chain with the next
 * fire computed exactly via [me.rerere.rikkahub.service.CronExpressionParser] (shared with
 * scheduled jobs). The validator rejects anything neither path can handle.
 *
 * We use [WorkflowTimeCronWorker] (separate file) which receives the workflow id and
 * dispatches into the engine.
 */
internal class TimeCronTriggerFamily(
    private val context: Context,
    private val scope: CoroutineScope,
) : WorkflowTriggerFamily {
    override val name = "time_cron"

    @Volatile private var lastSnapshot: List<WorkflowDefinition> = emptyList()

    @Volatile private var fireCallback: TriggerFireCallback? = null

    override fun handles(spec: TriggerSpec): Boolean = spec is TriggerSpec.TimeCron

    override suspend fun sync(
        matching: List<WorkflowDefinition>,
        callback: TriggerFireCallback,
    ) {
        fireCallback = callback
        val previous = lastSnapshot.associateBy { it.id }
        val current = matching.associateBy { it.id }
        // Cancel removed
        for (id in previous.keys - current.keys) {
            cancelWork(id)
        }
        // Schedule added or changed
        for ((id, wf) in current) {
            val prev = previous[id]
            if (prev == null) {
                // 冷启动首轮（或本进程内新加入）：lastSnapshot 只在内存里，prev 为空不代表定义变了。
                // 同名任务仍在排队且定义指纹一致就跳过，否则 REPLACE 会把周期计时清零、推迟下一次触发。
                if (!isAlreadyScheduled(wf)) scheduleWork(wf)
            } else if (prev.trigger != wf.trigger ||
                prev.updatedAtMs != wf.updatedAtMs ||
                !prev.enabled
            ) {
                scheduleWork(wf)
            }
        }
        lastSnapshot = matching
    }

    override suspend fun shutdown() {
        for (wf in lastSnapshot) cancelWork(wf.id)
        lastSnapshot = emptyList()
        fireCallback = null
    }

    /** 同名任务是否仍在排队/运行，且带着当前定义的指纹 tag。查询失败按“未排队”处理（照常重排）。 */
    private suspend fun isAlreadyScheduled(wf: WorkflowDefinition): Boolean =
        try {
            val infos =
                withContext(Dispatchers.IO) {
                    WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName(wf.id)).get()
                }
            alreadyScheduled(
                pendingTags = infos.filter { !it.state.isFinished }.map { it.tags },
                fingerprintTag = fingerprintTag(wf),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExecutionException) {
            // WorkManager 内部查询失败：按未排队处理，照常重排。
            AppLog.w(TAG, "time_cron: work info lookup failed for ${wf.id}", e)
            false
        } catch (e: InterruptedException) {
            AppLog.w(TAG, "time_cron: work info lookup failed for ${wf.id}", e)
            false
        } catch (e: IllegalStateException) {
            // WorkManager 未初始化，或查询 Future 已取消：按未排队处理。
            AppLog.w(TAG, "time_cron: work info lookup failed for ${wf.id}", e)
            false
        }

    fun cancelWork(workflowId: String) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(workName(workflowId)) }
            .onFailure { AppLog.w(TAG, "time_cron: cancel work failed for $workflowId", it) }
    }

    private fun scheduleWork(wf: WorkflowDefinition) {
        val spec = wf.trigger as? TriggerSpec.TimeCron ?: return
        val zone = spec.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()

        // Periodic path: time_of_day-based or @every — both reduce to a 24h period for
        // time_of_day, or the parsed N-second period for @every. WorkManager's smallest
        // period is 15 minutes, so very-short cycles fall back to one-shot rescheduling
        // from the worker (worker re-enqueues itself).
        val periodMs = derivePeriodMs(spec)
        if (periodMs != null && periodMs >= 15 * 60 * 1000L) {
            val nextFireMs = computeNextFireMs(spec, zone, System.currentTimeMillis())
            val delay = (nextFireMs - System.currentTimeMillis()).coerceAtLeast(0L)
            val req =
                PeriodicWorkRequestBuilder<WorkflowTimeCronWorker>(periodMs, TimeUnit.MILLISECONDS)
                    .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                    .setInputData(workDataOf(KEY_WORKFLOW_ID to wf.id))
                    .setConstraints(Constraints.NONE)
                    .addTag(fingerprintTag(wf))
                    .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    workName(wf.id),
                    ExistingPeriodicWorkPolicy.REPLACE,
                    req,
                )
            }.onFailure { AppLog.w(TAG, "time_cron: periodic enqueue failed for ${wf.id}", it) }
            return
        }

        // One-shot path: schedule the next fire; the worker re-enqueues itself on completion.
        val nextFireMs = computeNextFireMs(spec, zone, System.currentTimeMillis())
        val delay = (nextFireMs - System.currentTimeMillis()).coerceAtLeast(60_000L)
        val req =
            OneTimeWorkRequestBuilder<WorkflowTimeCronWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_WORKFLOW_ID to wf.id))
                .addTag(fingerprintTag(wf))
                .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(wf.id),
                ExistingWorkPolicy.REPLACE,
                req,
            )
        }.onFailure { AppLog.w(TAG, "time_cron: one-shot enqueue failed for ${wf.id}", it) }
    }

    /** Internal — fires the workflow then re-enqueues if needed. Called from worker. */
    suspend fun onWorkerFired(workflowId: String) {
        // Cold-start race: the callback can still be null when WorkManager restores a
        // worker before TriggerRegistry.start() has synced. Don't bail with `?: return` —
        // that would drop the fire AND kill the one-shot reschedule chain for this
        // workflow forever. Skip only the fire, keep the bookkeeping below.
        val cb = fireCallback
        // Post-boot or post-process-death race: WorkManager wakes the worker before
        // [TriggerRegistry.start] has emitted from the repo's flow, leaving `lastSnapshot`
        // empty. Fall back to a direct repository fetch so the fire isn't silently dropped.
        // The engine still re-checks enabled / cooldown / conditions, so this is safe.
        val wf =
            lastSnapshot.firstOrNull { it.id == workflowId }
                ?: run {
                    val loaded =
                        me.rerere.rikkahub.workflow.trigger.TimeCronWorkerHelper
                            .repositoryLookup(workflowId)
                    if (loaded == null) return
                    if (!loaded.entity.enabled) return
                    loaded.definition
                }
        // days_of_week gate. The time_of_day path runs as a fixed 24h PeriodicWorkRequest
        // which fires every day; the day restriction is only honoured here. Without this
        // gate a "Mondays 09:00" workflow fires daily after its first Monday.
        val spec = wf.trigger as? TriggerSpec.TimeCron
        var skipFire = cb == null
        if (spec != null && !spec.timeOfDay.isNullOrBlank() && spec.daysOfWeek.isNotEmpty()) {
            val zone =
                spec.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                    ?: ZoneId.systemDefault()
            val today = ZonedDateTime.now(zone).dayOfWeek
            if (today !in spec.daysOfWeek.map { isoDow(it) }) {
                AppLog.d(TAG, "time_cron: $workflowId skipped, $today not in days_of_week")
                skipFire = true
            }
        }
        if (!skipFire && cb != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { cb.onFire(wf.id, wf.trigger) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        AppLog.w(TAG, "time_cron: fire callback failed for $workflowId", it)
                    }
            }
        }
        // For one-shot path (period < 15min or null), re-enqueue with the next fire.
        val periodMs = (wf.trigger as? TriggerSpec.TimeCron)?.let { derivePeriodMs(it) }
        if (periodMs == null || periodMs < 15 * 60 * 1000L) {
            scheduleWork(wf)
        }
    }

    companion object {
        private const val TAG = "TimeCronTrigger"
        const val KEY_WORKFLOW_ID = "workflow_id"

        fun workName(workflowId: String) = "wf_timecron_$workflowId"

        /** 定义指纹（trigger + updatedAtMs），写进 WorkRequest 的 tag，冷启动时据此判断排队中的任务是否仍是当前定义。 */
        fun fingerprintTag(wf: WorkflowDefinition): String =
            "wf_timecron_fp:" + Integer.toHexString(wf.trigger.toString().hashCode()) + ":" + wf.updatedAtMs

        /** [pendingTags]：同名任务中未结束（排队/运行/阻塞）的各条 tag 集合。 */
        internal fun alreadyScheduled(pendingTags: List<Set<String>>, fingerprintTag: String): Boolean =
            pendingTags.any { fingerprintTag in it }

        /**
         * Returns null for arbitrary cron (one-shot path) or the period in ms for the
         * supported subset. Daily HH:mm = 24h. @every Ns = N seconds. @hourly = 1h.
         * @daily = 24h. days_of_week with time_of_day still uses 24h period (worker's
         * fire skips when day doesn't match).
         */
        fun derivePeriodMs(spec: TriggerSpec.TimeCron): Long? {
            if (!spec.timeOfDay.isNullOrBlank()) return 24L * 60 * 60 * 1000
            val cron = spec.cron?.trim() ?: return null
            // @every Ns
            val every = Regex("^@every\\s+(\\d+)([smhd])$").find(cron)
            if (every != null) {
                val n = every.groupValues[1].toLong()
                val unit = every.groupValues[2]
                return when (unit) {
                    // Sub-minute intervals are not expressible in this cron dialect: report
                    // "not a periodic form" so validation rejects them, instead of flooring
                    // them to 60s and silently changing the schedule the user asked for.
                    "s" -> if (n >= 60) n * 1000 else null
                    "m" -> n * 60 * 1000
                    "h" -> n * 60 * 60 * 1000
                    "d" -> n * 24 * 60 * 60 * 1000
                    else -> null
                }
            }
            return when (cron) {
                "@hourly" -> 60L * 60 * 1000
                "@daily", "@midnight" -> 24L * 60 * 60 * 1000
                "@weekly" -> 7L * 24 * 60 * 60 * 1000
                else -> null // 5-field cron — fall back to one-shot
            }
        }

        /** Compute the next fire time. For unsupported cron forms, returns now+15 min. */
        fun computeNextFireMs(
            spec: TriggerSpec.TimeCron,
            zone: ZoneId,
            nowMs: Long,
        ): Long {
            val now = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMs), zone)
            // 三段各自可返回 null（不支持 / 解析失败）→ 落到下一段，最后兜底。
            timeOfDayNextMs(spec, zone, now)?.let { return it }
            // 共享解析器先算：@hourly/@daily/@midnight/@weekly 和 5 段 cron 都得到精确时刻（整点/零点/周日零点），
            // 不再是“现在 + 一个周期”。@every 不走这里：解析器把它展开成对齐的 5 段式
            // （如 @every 45m → */45，每小时 :00 和 :45），与按周期入队的语义不同，仍按 derivePeriodMs。
            if (!isEveryAlias(spec.cron)) cronNextMs(spec.cron, now)?.let { return it }
            derivePeriodMs(spec)?.let { return nowMs + it }
            // Fallback for unsupported cron — fire roughly hourly so the user gets
            // something useful even with an exotic schedule. Worker will re-evaluate.
            return nowMs + 60L * 60 * 1000
        }

        /**
         * time_of_day + 可选 days_of_week → 下一次触发的毫秒；不可解析时返回 null。
         * Wrapped in runCatching because the lenient read path (parseStored) can hand us a
         * malformed "09:0" / out-of-range value — an uncaught throw here kills scheduling
         * for the ENTIRE family.
         */
        private fun timeOfDayNextMs(
            spec: TriggerSpec.TimeCron,
            zone: ZoneId,
            now: ZonedDateTime,
        ): Long? {
            if (spec.timeOfDay.isNullOrBlank()) return null
            val parsedTime =
                runCatching {
                    val parts = spec.timeOfDay.split(":")
                    LocalTime.of(parts[0].trim().toInt(), parts[1].trim().toInt())
                }.getOrNull()
            if (parsedTime == null) {
                AppLog.w(TAG, "time_cron: unparseable time_of_day '${spec.timeOfDay}', falling back")
                return null
            }
            var candidate = now.toLocalDate().atTime(parsedTime).atZone(zone)
            if (!candidate.isAfter(now)) candidate = candidate.plusDays(1)
            if (spec.daysOfWeek.isNotEmpty()) {
                val allowed = spec.daysOfWeek.map { isoDow(it) }.toSet()
                var hops = 0
                while (candidate.dayOfWeek !in allowed && hops < 8) {
                    candidate = candidate.plusDays(1)
                    hops++
                }
            }
            return candidate.toInstant().toEpochMilli()
        }

        /**
         * 5-field cron → 下一次触发的毫秒；形式不支持时返回 null。
         * 走共享解析器（与 scheduled jobs 同一方言）——没有它，"0 9 * * 1" 这类表达式
         * 会静默退化成按小时触发。
         */
        private fun cronNextMs(cron: String?, now: ZonedDateTime): Long? {
            val expr = cron?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val parsed = me.rerere.rikkahub.service.CronExpressionParser.parse(expr).getOrNull() ?: return null
            return me.rerere.rikkahub.service.CronExpressionParser.nextExecution(parsed, now)
                ?.toInstant()
                ?.toEpochMilli()
        }

        private fun isEveryAlias(cron: String?): Boolean = cron?.trim()?.startsWith("@every") == true

        private fun isoDow(iso: Int): DayOfWeek =
            when (iso) {
                1 -> DayOfWeek.MONDAY
                2 -> DayOfWeek.TUESDAY
                3 -> DayOfWeek.WEDNESDAY
                4 -> DayOfWeek.THURSDAY
                5 -> DayOfWeek.FRIDAY
                6 -> DayOfWeek.SATURDAY
                else -> DayOfWeek.SUNDAY
            }
    }
}
