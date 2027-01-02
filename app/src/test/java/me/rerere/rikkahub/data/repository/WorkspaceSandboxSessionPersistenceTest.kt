package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSandboxSessionPersistenceTest {
    @Test
    fun `cancellation during provider create still persists the returned session`() = runBlocking {
        val createStarted = CompletableDeferred<Unit>()
        val finishCreate = CompletableDeferred<Unit>()
        var persisted = false
        var cleaned = false
        val job = launch {
            createAndPersistSandboxSession(
                create = {
                    createStarted.complete(Unit)
                    finishCreate.await()
                    "session-1"
                },
                persist = { session: String -> persisted = session == "session-1" },
                cleanup = { cleaned = true },
            )
        }
        createStarted.await()
        job.cancel()
        finishCreate.complete(Unit)
        job.join()
        assertTrue(persisted)
        assertFalse(cleaned)
    }

    @Test
    fun `persist failure cleans up the newly created session`() = runBlocking {
        var cleaned = false
        try {
            createAndPersistSandboxSession(
                create = { "session-2" },
                persist = { error("database unavailable") },
                cleanup = { cleaned = it == "session-2" },
            )
        } catch (_: IllegalStateException) {
            // The persistence failure remains the primary failure.
        }
        assertTrue(cleaned)
    }
}
