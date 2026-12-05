package me.rerere.rikkahub.service

import android.content.Intent
import me.rerere.rikkahub.service.CronBootReceiver.Companion.BOOT_WORKFLOW_DEDUP_WINDOW_MS
import me.rerere.rikkahub.service.CronBootReceiver.Companion.shouldFireBootWorkflows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C10: boot-completed workflows must fire on a real boot only — an app update
 * (MY_PACKAGE_REPLACED) is not a boot, and devices that deliver both
 * BOOT_COMPLETED and QUICKBOOT_POWERON for one boot must not fire twice.
 */
class CronBootReceiverTest {

    @Test
    fun `MY_PACKAGE_REPLACED never fires boot workflows`() {
        assertFalse(
            shouldFireBootWorkflows(Intent.ACTION_MY_PACKAGE_REPLACED, nowMs = 10_000L, lastFiredMs = 0L),
        )
    }

    @Test
    fun `BOOT_COMPLETED fires when nothing fired recently`() {
        assertTrue(
            shouldFireBootWorkflows(Intent.ACTION_BOOT_COMPLETED, nowMs = 10_000L, lastFiredMs = 0L),
        )
    }

    @Test
    fun `QUICKBOOT_POWERON fires when nothing fired recently`() {
        assertTrue(
            shouldFireBootWorkflows(
                "android.intent.action.QUICKBOOT_POWERON",
                nowMs = 10_000L,
                lastFiredMs = 0L,
            ),
        )
    }

    @Test
    fun `second boot broadcast inside the dedup window is dropped`() {
        val first = 100_000L
        assertTrue(shouldFireBootWorkflows(Intent.ACTION_BOOT_COMPLETED, nowMs = first, lastFiredMs = 0L))
        assertFalse(
            shouldFireBootWorkflows(
                "android.intent.action.QUICKBOOT_POWERON",
                nowMs = first + BOOT_WORKFLOW_DEDUP_WINDOW_MS - 1,
                lastFiredMs = first,
            ),
        )
    }

    @Test
    fun `boot broadcast after the dedup window fires again`() {
        val first = 100_000L
        assertFalse(
            shouldFireBootWorkflows(
                Intent.ACTION_BOOT_COMPLETED,
                nowMs = first + BOOT_WORKFLOW_DEDUP_WINDOW_MS - 1,
                lastFiredMs = first,
            ),
        )
        assertTrue(
            shouldFireBootWorkflows(
                Intent.ACTION_BOOT_COMPLETED,
                nowMs = first + BOOT_WORKFLOW_DEDUP_WINDOW_MS,
                lastFiredMs = first,
            ),
        )
    }

    @Test
    fun `unknown actions never fire boot workflows`() {
        assertFalse(shouldFireBootWorkflows(null, nowMs = 10_000L, lastFiredMs = 0L))
        assertFalse(
            shouldFireBootWorkflows(Intent.ACTION_TIME_CHANGED, nowMs = 10_000L, lastFiredMs = 0L),
        )
    }
}
