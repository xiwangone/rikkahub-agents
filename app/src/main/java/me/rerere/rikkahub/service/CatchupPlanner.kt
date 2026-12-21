package me.rerere.rikkahub.service

import com.cronutils.model.time.ExecutionTime
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import java.time.Instant
import java.time.ZoneId

/**
 * Pure function. Given a job's catchup policy and the last-run / now timestamps,
 * compute (a) how many WorkManager enqueues to issue and at what stagger, and
 * (b) how many run-history rows to write with outcome='skipped_catchup' for the
 * windows we deliberately drop.
 *
 * Lives outside CronBootReceiver so it can be unit-tested without WorkManager.
 */
object CatchupPlanner {
    private const val FIRE_ALL_CAP = 20

    /**
     * Upper bound on the reported skipped-catchup rows. A device that was off for weeks
     * must not queue thousands of history inserts (one per missed window) in the boot
     * receiver, regardless of how long the outage was.
     */
    private const val SKIPPED_CAP = 100
    private const val FIRE_ALL_STAGGER_MS = 2_000L

    data class CatchupPlan(
        /** Delays to pass to OneTimeWorkRequestBuilder.setInitialDelay. */
        val fireDelaysMs: List<Long>,
        /** Number of windows we deliberately did NOT fire (record as 'skipped_catchup'). */
        val skippedCatchupCount: Int,
        /** Original scheduled window for each fire, aligned with [fireDelaysMs]. */
        val fireSlotsMs: List<Long> = emptyList(),
        /** Original scheduled windows dropped, capped at the skipped-row limit. */
        val skippedSlotsMs: List<Long> = emptyList(),
    )

    fun plan(
        job: ScheduledJobEntity,
        lastRunMs: Long?,
        nowMs: Long,
    ): CatchupPlan =
        when (job.scheduleType) {
            "once" -> planOnce(job, nowMs)
            "cron" -> planCron(job, lastRunMs, nowMs)
            else -> CatchupPlan(emptyList(), 0)
        }

    /**
     * once-mode catchup: if the target time has passed and the job has never fired,
     * enqueue it immediately (delay 0). No skipped rows — the fire actually happens,
     * just late. If it already fired (lastRunAtMs != null), nothing to do.
     */
    private fun planOnce(
        job: ScheduledJobEntity,
        nowMs: Long,
    ): CatchupPlan {
        val at = job.atUnixMs ?: return CatchupPlan(emptyList(), 0)
        val alreadyFired = job.lastRunAtMs != null
        if (alreadyFired) return CatchupPlan(emptyList(), 0)
        return if (at < nowMs) {
            // Missed once-fire — enqueue immediately. The worker writes a normal run row
            // so the user sees the fire in history (just slightly late). No skipped rows
            // because no windows were deliberately dropped.
            CatchupPlan(listOf(0L), 0, listOf(at))
        } else {
            // Fire is still in the future; normal scheduler.schedule() will handle it.
            CatchupPlan(emptyList(), 0)
        }
    }

    private fun planCron(
        job: ScheduledJobEntity,
        lastRunMs: Long?,
        nowMs: Long,
    ): CatchupPlan {
        val expr = job.cronExpression ?: return CatchupPlan(emptyList(), 0)
        val cron = CronExpressionParser.parse(expr).getOrNull() ?: return CatchupPlan(emptyList(), 0)
        val zone = job.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
        val et = ExecutionTime.forCron(cron)

        val from = lastRunMs ?: job.createdAtMs
        // start_at 为包含边界：从其前一毫秒起算，恰落在边界上的窗口仍可补发，
        // 边界之前的窗口永不补发。
        val startBoundedFrom = job.startAtUnixMs?.let { startAt ->
            maxOf(from, if (startAt == Long.MIN_VALUE) startAt else startAt - 1L)
        } ?: from
        val missedSlots = matchingSlotsBetween(
            et,
            zone,
            fromMsExclusive = startBoundedFrom,
            toMsInclusive = nowMs,
        )
        val missedCount = missedSlots.size

        return when (job.catchup) {
            "skip" -> {
                val skippedSlots = missedSlots.take(SKIPPED_CAP)
                CatchupPlan(emptyList(), skippedSlots.size, skippedSlotsMs = skippedSlots)
            }

            "fire_once" -> {
                if (missedCount == 0) {
                    CatchupPlan(emptyList(), 0)
                } else {
                    val skippedSlots = missedSlots.dropLast(1).take(SKIPPED_CAP)
                    CatchupPlan(
                        fireDelaysMs = listOf(0L),
                        skippedCatchupCount = skippedSlots.size,
                        fireSlotsMs = listOf(missedSlots.last()),
                        skippedSlotsMs = skippedSlots,
                    )
                }
            }

            "fire_all" -> {
                val capped = missedCount.coerceAtMost(FIRE_ALL_CAP)
                val delays = (0 until capped).map { it * FIRE_ALL_STAGGER_MS }
                val skippedSlots = missedSlots.drop(capped).take(SKIPPED_CAP)
                CatchupPlan(
                    fireDelaysMs = delays,
                    skippedCatchupCount = skippedSlots.size,
                    fireSlotsMs = missedSlots.take(capped),
                    skippedSlotsMs = skippedSlots,
                )
            }

            else -> {
                CatchupPlan(emptyList(), 0)
            }
        }
    }

    /** Walk forward from [fromMsExclusive], retaining matching slots through [toMsInclusive]. */
    private fun matchingSlotsBetween(
        et: ExecutionTime,
        zone: ZoneId,
        fromMsExclusive: Long,
        toMsInclusive: Long,
    ): List<Long> {
        if (toMsInclusive <= fromMsExclusive) return emptyList()
        var cursor = Instant.ofEpochMilli(fromMsExclusive).atZone(zone)
        val slots = mutableListOf<Long>()
        while (true) {
            val next = et.nextExecution(cursor).orElse(null) ?: break
            val nextMs = next.toInstant().toEpochMilli()
            if (nextMs > toMsInclusive) break
            slots += nextMs
            cursor = next
            // Safety net — should never happen but bail if we somehow loop > 10000.
            if (slots.size > 10_000) break
        }
        return slots
    }
}
