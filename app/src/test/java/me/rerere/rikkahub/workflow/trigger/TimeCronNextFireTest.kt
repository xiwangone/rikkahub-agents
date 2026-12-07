package me.rerere.rikkahub.workflow.trigger

import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * time_cron 冷启动重排回归：
 * - 别名（@hourly/@daily/@midnight/@weekly）按共享解析器算精确时刻，不再是“现在 + 周期”；
 * - @every 仍按周期（解析器会把它展开成对齐的 5 段式，语义不同）；
 * - 定义指纹一致且同名任务仍在排队时，冷启动跳过重排。
 */
class TimeCronNextFireTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    // 2026-12-09（周三）10:17:23 +08:00
    private val now: ZonedDateTime = ZonedDateTime.of(2026, 12, 9, 10, 17, 23, 0, zone)
    private val nowMs = now.toInstant().toEpochMilli()

    private fun next(cron: String): ZonedDateTime =
        ZonedDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(
                TimeCronTriggerFamily.computeNextFireMs(TriggerSpec.TimeCron(cron = cron), zone, nowMs),
            ),
            zone,
        )

    @Test
    fun `daily alias fires at next midnight instead of now plus 24h`() {
        assertEquals(ZonedDateTime.of(2026, 12, 10, 0, 0, 0, 0, zone), next("@daily"))
        assertEquals(ZonedDateTime.of(2026, 12, 10, 0, 0, 0, 0, zone), next("@midnight"))
    }

    @Test
    fun `hourly alias fires on the next full hour`() {
        assertEquals(ZonedDateTime.of(2026, 12, 9, 11, 0, 0, 0, zone), next("@hourly"))
    }

    @Test
    fun `weekly alias fires at next sunday midnight`() {
        assertEquals(ZonedDateTime.of(2026, 12, 13, 0, 0, 0, 0, zone), next("@weekly"))
    }

    @Test
    fun `every alias keeps the period semantics`() {
        assertEquals(nowMs + 45L * 60 * 1000, TimeCronTriggerFamily.computeNextFireMs(TriggerSpec.TimeCron(cron = "@every 45m"), zone, nowMs))
        assertEquals(nowMs + 2L * 60 * 60 * 1000, TimeCronTriggerFamily.computeNextFireMs(TriggerSpec.TimeCron(cron = "@every 2h"), zone, nowMs))
        // 解析器不支持的 @every（>59m）同样按周期
        assertEquals(nowMs + 90L * 60 * 1000, TimeCronTriggerFamily.computeNextFireMs(TriggerSpec.TimeCron(cron = "@every 90m"), zone, nowMs))
    }

    @Test
    fun `five field cron still computed exactly`() {
        assertEquals(ZonedDateTime.of(2026, 12, 14, 9, 0, 0, 0, zone), next("0 9 * * 1"))
    }

    @Test
    fun `fingerprint changes with trigger or updatedAt`() {
        val wf = WorkflowDefinition(id = "wf", name = "wf", trigger = TriggerSpec.TimeCron(cron = "@daily"), actions = emptyList(), updatedAtMs = 1L)
        assertEquals(TimeCronTriggerFamily.fingerprintTag(wf), TimeCronTriggerFamily.fingerprintTag(wf.copy(name = "renamed")))
        assertNotEquals(TimeCronTriggerFamily.fingerprintTag(wf), TimeCronTriggerFamily.fingerprintTag(wf.copy(updatedAtMs = 2L)))
        assertNotEquals(
            TimeCronTriggerFamily.fingerprintTag(wf),
            TimeCronTriggerFamily.fingerprintTag(wf.copy(trigger = TriggerSpec.TimeCron(cron = "@weekly"))),
        )
    }

    @Test
    fun `cold start skips only when a pending work carries the same fingerprint`() {
        val tag = "wf_timecron_fp:abc:1"
        assertTrue(TimeCronTriggerFamily.alreadyScheduled(listOf(setOf("x", tag)), tag))
        assertFalse(TimeCronTriggerFamily.alreadyScheduled(listOf(setOf("wf_timecron_fp:abc:0")), tag))
        // 没有未结束的同名任务（已取消/已完成会在调用方被过滤掉）
        assertFalse(TimeCronTriggerFamily.alreadyScheduled(emptyList(), tag))
    }
}
