package me.rerere.workspace.sandbox

import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Assert.assertTrue
import org.junit.Test

class SandboxIdleTrackerConcurrencyTest {
    @Test
    fun `concurrent refresh remains tracked across due polling`() {
        repeat(250) {
            val tracker = SandboxIdleTracker()
            tracker.touch("session", idleTimeoutSeconds = 1, nowMs = 0)
            val start = CountDownLatch(1)
            val done = CountDownLatch(2)
            val poller = thread {
                start.await()
                tracker.pollDue(nowMs = 1_000)
                done.countDown()
            }
            val toucher = thread {
                start.await()
                tracker.touch("session", idleTimeoutSeconds = 300, nowMs = 1_000)
                done.countDown()
            }
            start.countDown()
            done.await()
            poller.join()
            toucher.join()
            assertTrue(tracker.isTracked("session"))
        }
    }
}
