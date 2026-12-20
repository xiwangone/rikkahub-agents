package me.rerere.rikkahub.data.tunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelRetryPolicyTest {

    @Test
    fun `backoff ladder is 5 15 60 300 seconds`() {
        assertEquals(5_000L, TunnelRetryPolicy.delayAfterFailure(1))
        assertEquals(15_000L, TunnelRetryPolicy.delayAfterFailure(2))
        assertEquals(60_000L, TunnelRetryPolicy.delayAfterFailure(3))
        assertEquals(300_000L, TunnelRetryPolicy.delayAfterFailure(4))
    }

    @Test
    fun `backoff caps at 300 seconds`() {
        assertEquals(300_000L, TunnelRetryPolicy.delayAfterFailure(5))
        assertEquals(300_000L, TunnelRetryPolicy.delayAfterFailure(6))
        assertEquals(300_000L, TunnelRetryPolicy.delayAfterFailure(7))
    }

    @Test
    fun `stops after max consecutive failures`() {
        assertNull(TunnelRetryPolicy.delayAfterFailure(TunnelRetryPolicy.MAX_CONSECUTIVE_FAILURES))
        assertNull(TunnelRetryPolicy.delayAfterFailure(TunnelRetryPolicy.MAX_CONSECUTIVE_FAILURES + 1))
        assertTrue(TunnelRetryPolicy.shouldStop(TunnelRetryPolicy.MAX_CONSECUTIVE_FAILURES))
        assertFalse(TunnelRetryPolicy.shouldStop(TunnelRetryPolicy.MAX_CONSECUTIVE_FAILURES - 1))
    }

    @Test
    fun `non positive failure count treated as first failure`() {
        assertEquals(5_000L, TunnelRetryPolicy.delayAfterFailure(0))
        assertEquals(5_000L, TunnelRetryPolicy.delayAfterFailure(-3))
        assertFalse(TunnelRetryPolicy.shouldStop(0))
    }
}
