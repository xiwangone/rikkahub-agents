package me.rerere.rikkahub.data.keyboard

import dev.patrickgold.florisboard.api.IKeyboardApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardApiClientBindTest {
    @Test
    fun `pending bind timeout invokes cleanup`() = runBlocking {
        val pending = CompletableDeferred<IKeyboardApi?>()
        var cleaned = false

        assertNull(awaitKeyboardBindResult(pending, timeoutMs = 0L) { cleaned = true })

        assertTrue(cleaned)
    }

    @Test
    fun `completed null bind result is not treated as a timeout`() = runBlocking {
        val failed = CompletableDeferred<IKeyboardApi?>().also { it.complete(null) }
        var cleaned = false

        assertNull(awaitKeyboardBindResult(failed, timeoutMs = 0L) { cleaned = true })

        assertFalse(cleaned)
    }

    @Test
    fun `callback dispatch applies inline when the lock is free`() {
        val dispatcher = KeyboardCallbackDispatcher(
            Mutex(),
            CoroutineScope(Dispatchers.Default),
                onFailure = {},
        )
        var applied = false
        var completed = false

        dispatcher.dispatch(
            block = { applied = true },
            onComplete = { completed = true },
        )

        // Fast path: no hand-off, the update is visible on return.
        assertTrue(applied)
        assertTrue(completed)
    }

    @Test
    fun `callback dispatch does not block while the lock is held and keeps order`() =
        runBlocking {
            val lock = Mutex()
            val dispatcher = KeyboardCallbackDispatcher(
                lock,
                CoroutineScope(Dispatchers.Default),
                onFailure = {},
            )
            val order = mutableListOf<Int>()
            val done = CountDownLatch(2)

            lock.lock()
            // Both dispatches must return while the lock is still held;
            // the old blocking wait would have parked this thread here.
            dispatcher.dispatch(
                block = { synchronized(order) { order += 1 } },
                onComplete = { done.countDown() },
            )
            dispatcher.dispatch(
                block = { synchronized(order) { order += 2 } },
                onComplete = { done.countDown() },
            )
            synchronized(order) { assertTrue(order.isEmpty()) }

            lock.unlock()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            synchronized(order) { assertEquals(listOf(1, 2), order) }
        }

    @Test
    fun `callback dispatch reports block failures and still completes`() {
        var failure: Throwable? = null
        var completed = false
        val dispatcher = KeyboardCallbackDispatcher(
            Mutex(),
            CoroutineScope(Dispatchers.Default),
            onFailure = { failure = it },
        )
        dispatcher.dispatch(
            block = { error("callback failed") },
            onComplete = { completed = true },
        )
        assertEquals("callback failed", failure?.message)
        assertTrue(completed)
    }

    @Test
    fun `false boolean result is a failure and is attempted only once`() = runBlocking {
        var attempts = 0

        val result = executeBooleanCallOnce {
            attempts++
            KeyboardApiClient.Result.Ok(false)
        }

        assertEquals(1, attempts)
        assertEquals(
            KeyboardApiClient.Result.Err(KeyboardApiClient.Failure.OPERATION_FAILED),
            result,
        )
    }

    @Test
    fun `ambiguous boolean operation error is not retried`() = runBlocking {
        var attempts = 0
        val failure = KeyboardApiClient.Result.Err(KeyboardApiClient.Failure.OPERATION_FAILED)

        val result = executeBooleanCallOnce {
            attempts++
            failure
        }

        assertEquals(1, attempts)
        assertEquals(failure, result)
    }
}
