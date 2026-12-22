package me.rerere.rikkahub.data.security

/**
 * Timeout presets for re-locking the app after returning from background.
 */
enum class AppLockTimeout(val seconds: Long) {
    IMMEDIATELY(0L),
    ONE_MINUTE(60L),
    FIVE_MINUTES(300L),
    FIFTEEN_MINUTES(900L);

    companion object {
        fun fromSeconds(seconds: Long): AppLockTimeout =
            entries.firstOrNull { it.seconds == seconds } ?: ONE_MINUTE
    }
}

/**
 * Pure policy & state transitions for full-app startup lock.
 * Kept free of Android framework dependencies so every branch is unit-testable.
 */
object AppLockPolicy {
    const val MIN_PIN_LENGTH = 4
    const val FREE_ATTEMPTS = 4

    /**
     * Startup lock cannot be enabled until a PIN is configured (shared with Credential Vault).
     */
    fun canEnable(hasPin: Boolean): Boolean = hasPin

    /**
     * Returns whether the app should re-lock when returning to foreground at [nowMs].
     */
    fun shouldRelockOnForeground(
        enabled: Boolean,
        alreadyLocked: Boolean,
        lastBackgroundedAtMs: Long?,
        timeoutSeconds: Long,
        nowMs: Long,
    ): Boolean {
        if (!enabled) return false
        if (alreadyLocked) return true
        val backgroundedAt = lastBackgroundedAtMs ?: return false
        val elapsedMs = (nowMs - backgroundedAt).coerceAtLeast(0L)
        return elapsedMs >= timeoutSeconds.coerceAtLeast(0L) * 1_000L
    }

    /**
     * Exponential cooldown after [FREE_ATTEMPTS] failed PIN attempts:
     * - 1..4 failures: 0 ms
     * - 5th failure: 30 s
     * - 6th failure: 60 s
     * - 7th failure: 5 min
     * - 8th+ failure: 15 min
     */
    fun backoffDurationMs(failedAttempts: Int): Long = when {
        failedAttempts <= FREE_ATTEMPTS -> 0L
        failedAttempts == 5 -> 30_000L
        failedAttempts == 6 -> 60_000L
        failedAttempts == 7 -> 300_000L
        else -> 900_000L
    }

    fun remainingLockoutMs(lockoutUntilMs: Long, nowMs: Long): Long =
        (lockoutUntilMs - nowMs).coerceAtLeast(0L)

    fun isPinValidFormat(pin: String): Boolean =
        pin.length >= MIN_PIN_LENGTH && pin.all { it.isDigit() }
}
