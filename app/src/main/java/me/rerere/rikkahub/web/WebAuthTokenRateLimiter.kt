package me.rerere.rikkahub.web

import java.util.LinkedHashMap

/**
 * Bounds token requests per remote host and adds a short exponential delay after bad passwords.
 * The state map is capped so arbitrary source addresses cannot grow it without limit.
 */
internal class WebAuthTokenRateLimiter(
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val maxAttemptsPerWindow: Int = DEFAULT_MAX_ATTEMPTS,
    private val baseFailureBackoffMillis: Long = DEFAULT_BASE_BACKOFF_MILLIS,
    private val maxFailureBackoffMillis: Long = DEFAULT_MAX_BACKOFF_MILLIS,
    private val maxClientEntries: Int = DEFAULT_MAX_CLIENT_ENTRIES,
) {
    private data class ClientState(
        var windowStartedAt: Long,
        var attempts: Int = 0,
        var consecutiveFailures: Int = 0,
        var blockedUntil: Long = 0,
    )

    private val clients = LinkedHashMap<String, ClientState>(16, 0.75f, true)

    init {
        require(windowMillis > 0)
        require(maxAttemptsPerWindow > 0)
        require(baseFailureBackoffMillis > 0)
        require(maxFailureBackoffMillis >= baseFailureBackoffMillis)
        require(maxClientEntries > 0)
    }

    /** Returns zero when permitted, otherwise the number of milliseconds to wait. */
    @Synchronized
    fun tryAcquire(remoteHost: String): Long {
        val now = clockMillis()
        val state = stateFor(remoteHost, now) ?: return windowMillis
        if (now >= state.windowStartedAt + windowMillis) {
            state.windowStartedAt = now
            state.attempts = 0
        }
        if (state.blockedUntil > now) return state.blockedUntil - now
        if (state.attempts >= maxAttemptsPerWindow) {
            return (state.windowStartedAt + windowMillis - now).coerceAtLeast(1)
        }
        state.attempts += 1
        return 0
    }

    @Synchronized
    fun recordFailure(remoteHost: String) {
        val now = clockMillis()
        val state = stateFor(remoteHost, now) ?: return
        state.consecutiveFailures = (state.consecutiveFailures + 1).coerceAtMost(MAX_FAILURES)
        val multiplier = 1 shl (state.consecutiveFailures - 1).coerceAtMost(MAX_BACKOFF_DOUBLINGS)
        val backoffMillis =
            (baseFailureBackoffMillis * multiplier).coerceAtMost(maxFailureBackoffMillis)
        state.blockedUntil = maxOf(state.blockedUntil, now + backoffMillis)
    }

    @Synchronized
    fun recordSuccess(remoteHost: String) {
        clients[remoteHost]?.let { state ->
            state.consecutiveFailures = 0
            state.blockedUntil = 0
        }
    }

    private fun stateFor(remoteHost: String, now: Long): ClientState? {
        pruneExpired(now)
        clients[remoteHost]?.let { return it }
        if (clients.size >= maxClientEntries) return null
        return ClientState(windowStartedAt = now).also { clients[remoteHost] = it }
    }

    /** 清理窗口与封禁都已过期的客户端条目，避免表满后新客户端被无谓挡住。 */
    private fun pruneExpired(now: Long) {
        clients.entries.removeIf { (_, state) ->
            now >= state.windowStartedAt + windowMillis && now >= state.blockedUntil
        }
    }

    private companion object {
        const val DEFAULT_WINDOW_MILLIS = 60_000L
        const val DEFAULT_MAX_ATTEMPTS = 5
        const val DEFAULT_BASE_BACKOFF_MILLIS = 1_000L
        const val DEFAULT_MAX_BACKOFF_MILLIS = 60_000L
        const val DEFAULT_MAX_CLIENT_ENTRIES = 256
        const val MAX_FAILURES = 16
        const val MAX_BACKOFF_DOUBLINGS = 10
    }
}
