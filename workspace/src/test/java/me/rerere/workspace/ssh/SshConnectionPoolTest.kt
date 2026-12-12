package me.rerere.workspace.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pins the R4 contract for the landed lazy sweeper: constructing a pool must not
 * start the "ssh-idle-sweeper" thread — the sweeper is created on demand when the
 * first connection enters the pool, so 0 connections means 0 timer wakeups.
 *
 * (Batch A pinned the same contract via an isSweepScheduled() seam that the landed
 * implementation does not expose; the live sweeper-thread count is the observable
 * equivalent.)
 */
class SshConnectionPoolTest {

    @Test
    fun `empty pool starts no sweeper thread`() {
        val before = sweeperThreadCount()
        SshConnectionPool().use { pool ->
            assertEquals(before, sweeperThreadCount())
        }
        assertEquals(before, sweeperThreadCount())
    }

    @Test
    fun `workspace mutation lock serializes operations with the same id`() {
        val pool = SshConnectionPool()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val first = Thread {
            pool.withWorkspaceMutationLock("workspace") {
                firstEntered.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
            }
        }
        first.start()
        assertTrue(firstEntered.await(2, TimeUnit.SECONDS))

        val second = Thread {
            pool.withWorkspaceMutationLock("workspace") { secondEntered.countDown() }
        }
        try {
            second.start()
            assertFalse(secondEntered.await(100, TimeUnit.MILLISECONDS))
        } finally {
            releaseFirst.countDown()
        }

        assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
        first.join(2_000)
        second.join(2_000)
        pool.close()
    }

    @Test
    fun `workspace mutation lock does not block connection registration lock`() {
        val pool = SshConnectionPool()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val closeDone = CountDownLatch(1)
        val first = Thread {
            pool.withWorkspaceMutationLock("workspace") {
                firstEntered.countDown()
                check(releaseFirst.await(5, TimeUnit.SECONDS))
            }
        }
        first.start()
        assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
        // close(id) 取的是连接登记锁; 变更进行中也应立即返回
        val closer = Thread {
            pool.close("workspace")
            closeDone.countDown()
        }
        try {
            closer.start()
            assertTrue(closeDone.await(2, TimeUnit.SECONDS))
        } finally {
            releaseFirst.countDown()
        }
        first.join(2_000)
        closer.join(2_000)
        pool.close()
    }

    private fun sweeperThreadCount(): Int =
        Thread.getAllStackTraces().keys.count { it.name == "ssh-idle-sweeper" }
}
