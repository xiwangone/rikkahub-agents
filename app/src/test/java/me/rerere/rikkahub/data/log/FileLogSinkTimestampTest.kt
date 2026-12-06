package me.rerere.rikkahub.data.log

import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FileLogSink 的两个共享格式化器是线程安全的 DateTimeFormatter。
 * 输出必须与旧的 SimpleDateFormat 实现逐字节一致（文件名与行首时间戳的格式串、
 * Locale.US、默认时区都不变），且多线程并发格式化不能抛错、不能串值。
 *
 * 期望值用 SimpleDateFormat 在测试线程内单线程算出，只当比对基准；
 * 实际值与期望值都走同一默认时区，所以断言与运行机时区无关。
 */
class FileLogSinkTimestampTest {
    // 覆盖：纪元 0、毫秒位、午夜前后、闰日、夏令时切换日前后。
    private val sampleInstants =
        listOf(
            0L,
            1L,
            999L,
            1_000L,
            1_704_067_200_123L, // 2024-01-01 00:00:00.123 UTC
            1_742_688_000_000L, // 2025-03-30 00:00:00 UTC（欧洲夏令时切换日）
            1_742_774_400_500L, // 2025-03-31 00:00:00.500 UTC
            1_761_910_799_999L, // 2025-10-26 00:59:59.999 UTC（欧洲冬令时切换日）
            1_761_914_399_999L, // 2025-10-26 02:59:59.999 UTC
            1_783_721_399_999L, // 2026-07-07 23:59:59.999 UTC
            1_800_000_000_000L, // 2027-01-15 08:00:00 UTC
            1_700_000_000_001L, // 2023-11-14 22:13:20.001 UTC
        )

    @Test
    fun `timestamp format matches SimpleDateFormat byte for byte`() {
        val oracle = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        for (millis in sampleInstants) {
            val instant = Instant.ofEpochMilli(millis)
            assertEquals(oracle.format(Date(millis)), formatLogTimestamp(instant))
        }
    }

    @Test
    fun `file date format matches SimpleDateFormat byte for byte`() {
        val oracle = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        for (millis in sampleInstants) {
            val instant = Instant.ofEpochMilli(millis)
            assertEquals(oracle.format(Date(millis)), formatLogFileDate(instant))
        }
    }

    @Test
    fun `concurrent formatting never throws or garbles`() {
        val instant = Instant.ofEpochMilli(1_742_688_000_123L)
        val expected =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(instant.toEpochMilli()))
        val threads = 16
        val iterations = 1000
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) {
            pool.execute {
                try {
                    start.await()
                    repeat(iterations) {
                        val out = formatLogTimestamp(instant)
                        if (out != expected) {
                            throw AssertionError("garbled output: $out")
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        pool.shutdown()
        assertNull(failure.get())
    }
}
