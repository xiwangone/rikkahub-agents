package me.rerere.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentRetryQueueTest {
    @Test
    fun `failed head stays ahead of later segments until it succeeds`() {
        val queue = SegmentRetryQueue()
        assertTrue(queue.enqueue(byteArrayOf(1)))
        assertTrue(queue.enqueue(byteArrayOf(2)))
        assertTrue(queue.enqueue(byteArrayOf(3)))

        val outcome = queue.failHead(retryable = true)
        assertTrue(outcome is SegmentFailureOutcome.Retry)
        // The failed segment is still the head; later segments do not overtake it.
        assertEquals(1, queue.head()?.pcm?.first()?.toInt())
        assertEquals(3, queue.size)

        queue.completeHead()
        assertEquals(2, queue.head()?.pcm?.first()?.toInt())
    }

    @Test
    fun `retry backoff grows and segment is exhausted after max attempts`() {
        val queue = SegmentRetryQueue(maxAttempts = 3)
        queue.enqueue(byteArrayOf(1))
        queue.enqueue(byteArrayOf(2))

        val first = queue.failHead(retryable = true) as SegmentFailureOutcome.Retry
        assertEquals(300L, first.delayMs)
        assertEquals(1, first.attempt)

        val second = queue.failHead(retryable = true) as SegmentFailureOutcome.Retry
        assertEquals(600L, second.delayMs)
        assertEquals(2, second.attempt)

        val third = queue.failHead(retryable = true)
        assertTrue(third is SegmentFailureOutcome.Exhausted)
        val exhausted = (third as SegmentFailureOutcome.Exhausted).segment
        assertEquals(1, exhausted.pcm.first().toInt())
        assertEquals(3, exhausted.attempts)
        // The next segment becomes the head only after exhaustion is reported.
        assertEquals(2, queue.head()?.pcm?.first()?.toInt())
    }

    @Test
    fun `non retryable failure exhausts immediately`() {
        val queue = SegmentRetryQueue(maxAttempts = 3)
        queue.enqueue(byteArrayOf(7))

        val outcome = queue.failHead(retryable = false)
        assertTrue(outcome is SegmentFailureOutcome.Exhausted)
        assertEquals(1, (outcome as SegmentFailureOutcome.Exhausted).segment.attempts)
        assertNull(queue.head())
    }

    @Test
    fun `capacity limits reject enqueue without dropping queued segments`() {
        val byCount = SegmentRetryQueue(maxPendingSegments = 2, maxPendingBytes = 1024)
        assertTrue(byCount.enqueue(ByteArray(4)))
        assertTrue(byCount.enqueue(ByteArray(4)))
        assertFalse(byCount.canAccept(4))
        assertFalse(byCount.enqueue(ByteArray(4)))
        assertEquals(2, byCount.size)

        val byBytes = SegmentRetryQueue(maxPendingSegments = 10, maxPendingBytes = 8)
        assertTrue(byBytes.enqueue(ByteArray(6)))
        assertFalse(byBytes.enqueue(ByteArray(4)))
        byBytes.completeHead()
        assertTrue(byBytes.enqueue(ByteArray(4)))
    }

    @Test
    fun `clear drops pending segments and frees capacity`() {
        val queue = SegmentRetryQueue(maxPendingSegments = 1, maxPendingBytes = 4)
        assertTrue(queue.enqueue(ByteArray(4)))
        queue.clear()
        assertEquals(0, queue.size)
        assertNull(queue.head())
        assertTrue(queue.enqueue(ByteArray(4)))
    }

    @Test
    fun `transcripts stay in recording order when head retries and tail arrives`() {
        // Simulates the consumer loop: segment 1 fails twice, the stop tail
        // (segment 3) is enqueued while segment 1 is still retrying.
        val queue = SegmentRetryQueue(maxAttempts = 3)
        queue.enqueue(byteArrayOf(1))
        queue.enqueue(byteArrayOf(2))

        val failuresLeft = mutableMapOf(1 to 2)
        val published = mutableListOf<Int>()
        var tailEnqueued = false
        while (true) {
            val head = queue.head() ?: break
            val id = head.pcm.first().toInt()
            val failures = failuresLeft[id] ?: 0
            if (failures > 0) {
                failuresLeft[id] = failures - 1
                val outcome = queue.failHead(retryable = true)
                assertTrue(outcome is SegmentFailureOutcome.Retry)
                if (!tailEnqueued) {
                    assertTrue(queue.enqueue(byteArrayOf(3)))
                    tailEnqueued = true
                }
            } else {
                queue.completeHead()
                published.add(id)
            }
        }
        assertEquals(listOf(1, 2, 3), published)
    }

    @Test
    fun `exhausted segment is reported once and later segments still publish`() {
        val queue = SegmentRetryQueue(maxAttempts = 2)
        queue.enqueue(byteArrayOf(1))
        queue.enqueue(byteArrayOf(2))

        val lost = mutableListOf<Int>()
        val published = mutableListOf<Int>()
        while (true) {
            val head = queue.head() ?: break
            val id = head.pcm.first().toInt()
            if (id == 1) {
                when (val outcome = queue.failHead(retryable = true)) {
                    is SegmentFailureOutcome.Retry -> Unit
                    is SegmentFailureOutcome.Exhausted -> lost.add(outcome.segment.pcm.first().toInt())
                }
            } else {
                queue.completeHead()
                published.add(id)
            }
        }
        assertEquals(listOf(1), lost)
        assertEquals(listOf(2), published)
    }
}
