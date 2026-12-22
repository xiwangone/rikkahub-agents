package me.rerere.rikkahub.data.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockPolicyTest {

    @Test
    fun cannotEnableWithoutConfiguredPin() {
        assertFalse(AppLockPolicy.canEnable(hasPin = false))
        assertTrue(AppLockPolicy.canEnable(hasPin = true))
    }

    @Test
    fun relockOnForegroundRespectsEnabledStateAndTimeout() {
        // Disabled never re-locks.
        assertFalse(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = false,
                alreadyLocked = false,
                lastBackgroundedAtMs = 1_000L,
                timeoutSeconds = 0L,
                nowMs = 100_000L,
            ),
        )

        // Already locked stays locked.
        assertTrue(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = true,
                alreadyLocked = true,
                lastBackgroundedAtMs = null,
                timeoutSeconds = 300L,
                nowMs = 10_000L,
            ),
        )

        // No background timestamp does not lock.
        assertFalse(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = true,
                alreadyLocked = false,
                lastBackgroundedAtMs = null,
                timeoutSeconds = 60L,
                nowMs = 10_000L,
            ),
        )

        // Below timeout stays unlocked.
        assertFalse(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = true,
                alreadyLocked = false,
                lastBackgroundedAtMs = 10_000L,
                timeoutSeconds = 60L,
                nowMs = 69_999L,
            ),
        )

        // Exactly at timeout re-locks.
        assertTrue(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = true,
                alreadyLocked = false,
                lastBackgroundedAtMs = 10_000L,
                timeoutSeconds = 60L,
                nowMs = 70_000L,
            ),
        )

        // Immediate timeout (0s) locks immediately.
        assertTrue(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = true,
                alreadyLocked = false,
                lastBackgroundedAtMs = 10_000L,
                timeoutSeconds = 0L,
                nowMs = 10_000L,
            ),
        )

        // Clock skew backward does not crash or falsely re-lock for non-zero timeout.
        assertFalse(
            AppLockPolicy.shouldRelockOnForeground(
                enabled = true,
                alreadyLocked = false,
                lastBackgroundedAtMs = 50_000L,
                timeoutSeconds = 60L,
                nowMs = 10_000L,
            ),
        )
    }

    @Test
    fun backoffDurationEscalatesAfterFreeAttempts() {
        assertEquals(0L, AppLockPolicy.backoffDurationMs(0))
        assertEquals(0L, AppLockPolicy.backoffDurationMs(1))
        assertEquals(0L, AppLockPolicy.backoffDurationMs(4))
        assertEquals(30_000L, AppLockPolicy.backoffDurationMs(5))
        assertEquals(60_000L, AppLockPolicy.backoffDurationMs(6))
        assertEquals(300_000L, AppLockPolicy.backoffDurationMs(7))
        assertEquals(900_000L, AppLockPolicy.backoffDurationMs(8))
        assertEquals(900_000L, AppLockPolicy.backoffDurationMs(12))
    }

    @Test
    fun remainingLockoutMsClampsAtZero() {
        assertEquals(15_000L, AppLockPolicy.remainingLockoutMs(lockoutUntilMs = 25_000L, nowMs = 10_000L))
        assertEquals(0L, AppLockPolicy.remainingLockoutMs(lockoutUntilMs = 10_000L, nowMs = 10_000L))
        assertEquals(0L, AppLockPolicy.remainingLockoutMs(lockoutUntilMs = 5_000L, nowMs = 10_000L))
    }

    @Test
    fun pinFormatRequiresMinimumFourDigits() {
        assertFalse(AppLockPolicy.isPinValidFormat(""))
        assertFalse(AppLockPolicy.isPinValidFormat("123"))
        assertFalse(AppLockPolicy.isPinValidFormat("12a4"))
        assertTrue(AppLockPolicy.isPinValidFormat("1234"))
        assertTrue(AppLockPolicy.isPinValidFormat("009988"))
    }

    @Test
    fun timeoutPresetFromSecondsFallsBackToOneMinute() {
        assertEquals(AppLockTimeout.IMMEDIATELY, AppLockTimeout.fromSeconds(0L))
        assertEquals(AppLockTimeout.ONE_MINUTE, AppLockTimeout.fromSeconds(60L))
        assertEquals(AppLockTimeout.FIVE_MINUTES, AppLockTimeout.fromSeconds(300L))
        assertEquals(AppLockTimeout.FIFTEEN_MINUTES, AppLockTimeout.fromSeconds(900L))
        assertEquals(AppLockTimeout.ONE_MINUTE, AppLockTimeout.fromSeconds(42L))
    }
}
