package me.rerere.rikkahub.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CleartextApprovalDispatcherTest {

    @Test
    fun `same host concurrent calls receive distinct once decisions`() = runBlocking {
        val dispatcher = CleartextApprovalDispatcher()
        val bothQueued = CountDownLatch(2)

        // Synthetic callers use no Android services, network, or persisted data.
        val callers = List(2) {
            async(Dispatchers.Default) {
                val request = dispatcher.enqueue("example.com", 8080)
                bothQueued.countDown()
                val decision = request.deferred.await()
                dispatcher.remove(request)
                decision
            }
        }

        assertTrue("both same-host calls should be waiting", bothQueued.await(5, TimeUnit.SECONDS))
        val first = checkNotNull(dispatcher.pending.value)
        dispatcher.resolve(first, CleartextApprovalScope.ONCE)

        val second = withTimeout(5_000) {
            dispatcher.pending.first { it != null && it.nonce != first.nonce }
        } ?: error("the second request was not promoted")
        assertEquals("example.com", first.host)
        assertEquals(8080, first.port)
        assertEquals("example.com", second.host)
        assertNotEquals("each call must carry its own nonce", first.nonce, second.nonce)
        assertNotSame("each call must own a separate completion", first.deferred, second.deferred)
        assertFalse("the first ONCE choice must not complete the second call", second.deferred.isCompleted)

        dispatcher.resolve(second, null)
        val decisions = callers.awaitAll()
        assertEquals(1, decisions.count { it == CleartextApprovalScope.ONCE })
        assertEquals(1, decisions.count { it == null })
    }
}
