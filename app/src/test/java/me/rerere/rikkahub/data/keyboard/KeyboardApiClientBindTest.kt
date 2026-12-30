package me.rerere.rikkahub.data.keyboard

import dev.patrickgold.florisboard.api.IKeyboardApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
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
