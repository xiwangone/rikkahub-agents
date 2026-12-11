package me.rerere.asr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class AudioCaptureDrainTest {
    @Test
    fun `drain reads until internal buffer is empty`() {
        val chunks = ArrayDeque(listOf(3200, 3200, 1600))
        val drained = drainBufferedAudio(maxBytes = 64_000, nowMs = { 0L }) { _ ->
            chunks.removeFirstOrNull() ?: 0
        }
        assertEquals(8000, drained)
    }

    @Test
    fun `drain is capped at internal buffer capacity`() {
        val requested = mutableListOf<Int>()
        val drained = drainBufferedAudio(maxBytes = 6400, nowMs = { 0L }) { maxBytes ->
            requested.add(maxBytes)
            maxBytes
        }
        assertEquals(6400, drained)
        assertEquals(listOf(6400), requested)
    }

    @Test
    fun `drain stops at deadline and on read error`() {
        var now = 0L
        val byDeadline = drainBufferedAudio(maxBytes = 64_000, maxDurationMs = 500, nowMs = { now }) { _ ->
            now += 200
            3200
        }
        // Reads at t=0,200,400; the t=600 check ends the drain.
        assertEquals(9600, byDeadline)

        val chunks = ArrayDeque(listOf(3200, -3))
        val byError = drainBufferedAudio(maxBytes = 64_000, nowMs = { 0L }) { _ ->
            chunks.removeFirstOrNull() ?: 0
        }
        assertEquals(3200, byError)
    }

    @Test
    fun `join waits for recorder to drain and exit without force stop`() = runBlocking {
        val stopRequested = AtomicBoolean(false)
        val tailDrained = AtomicBoolean(false)
        val forceStopped = AtomicBoolean(false)
        val recorder = launch {
            while (!stopRequested.get()) delay(5)
            // Recorder drains its internal buffer before exiting.
            tailDrained.set(true)
        }
        stopRequested.set(true)
        val joined = joinRecorderWithTimeout(recorder, timeoutMs = 1_000) {
            forceStopped.set(true)
        }
        assertTrue(joined)
        assertTrue(tailDrained.get())
        assertFalse(forceStopped.get())
    }

    @Test
    fun `join force stops a recorder that never exits`() = runBlocking {
        val forceStopped = AtomicBoolean(false)
        lateinit var recorder: kotlinx.coroutines.Job
        recorder = launch {
            delay(60_000)
        }
        val joined = joinRecorderWithTimeout(recorder, timeoutMs = 50) {
            forceStopped.set(true)
            recorder.cancel()
        }
        assertTrue(joined)
        assertTrue(forceStopped.get())
    }

    @Test
    fun `join reports failure when force stop cannot end the recorder`() = runBlocking(Dispatchers.Default) {
        // Busy loop must not block the runBlocking thread, or the timeout
        // coroutine cannot run until the loop ends on its own.
        val recorder = launch(Dispatchers.Default) {
            // Ignores cancellation, like a blocked native read.
            val deadline = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
        }
        val joined = joinRecorderWithTimeout(recorder, timeoutMs = 50) {
            recorder.cancel()
        }
        assertFalse(joined)
        recorder.join()
    }
}
