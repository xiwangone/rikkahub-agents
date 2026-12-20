package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Test

class WebAuthTokenRateLimiterTest {
    @Test
    fun permitsFiveRequestsPerHostThenWaitsForWindow() {
        var now = 0L
        val limiter = WebAuthTokenRateLimiter(clockMillis = { now })

        repeat(5) { assertEquals(0L, limiter.tryAcquire("192.168.1.8")) }
        assertEquals(60_000L, limiter.tryAcquire("192.168.1.8"))

        now += 60_000L
        assertEquals(0L, limiter.tryAcquire("192.168.1.8"))
    }

    @Test
    fun failedPasswordsBackOffAndSuccessfulLoginClearsFailureDelay() {
        var now = 0L
        val limiter = WebAuthTokenRateLimiter(clockMillis = { now })
        val host = "192.168.1.9"

        assertEquals(0L, limiter.tryAcquire(host))
        limiter.recordFailure(host)
        assertEquals(1_000L, limiter.tryAcquire(host))

        now += 1_000L
        assertEquals(0L, limiter.tryAcquire(host))
        limiter.recordFailure(host)
        assertEquals(2_000L, limiter.tryAcquire(host))

        now += 2_000L
        assertEquals(0L, limiter.tryAcquire(host))
        limiter.recordFailure(host)
        limiter.recordSuccess(host)
        assertEquals(0L, limiter.tryAcquire(host))
    }

    @Test
    fun rateLimitStateIsIsolatedByRemoteHost() {
        val limiter = WebAuthTokenRateLimiter(clockMillis = { 0L })

        repeat(5) { assertEquals(0L, limiter.tryAcquire("192.168.1.10")) }
        assertEquals(60_000L, limiter.tryAcquire("192.168.1.10"))
        assertEquals(0L, limiter.tryAcquire("192.168.1.11"))
    }

    @Test
    fun expiredClientEntriesArePrunedSoNewClientsAreNotBlockedByFullTable() {
        var now = 0L
        val limiter = WebAuthTokenRateLimiter(clockMillis = { now }, maxClientEntries = 2)
        assertEquals(0L, limiter.tryAcquire("192.168.1.20"))
        assertEquals(0L, limiter.tryAcquire("192.168.1.21"))
        // 表满且未过期：新客户端被挡
        assertEquals(60_000L, limiter.tryAcquire("192.168.1.22"))
        // 过期后条目被清理，新客户端放行
        now += 60_000L
        assertEquals(0L, limiter.tryAcquire("192.168.1.22"))
    }

    @Test
    fun accessTokenLifetimeIsOneDayForAWebSession() {
        assertEquals(24L * 60 * 60 * 1_000, WEB_JWT_TTL_MILLIS)
    }
}
