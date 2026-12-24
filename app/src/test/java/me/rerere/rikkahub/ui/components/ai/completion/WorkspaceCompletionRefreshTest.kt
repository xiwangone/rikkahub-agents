package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.workspace.WorkspaceFileEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceCompletionRefreshTest {
    @Test
    fun refreshOnlyAppliesToTheSameInputCursorAndCategory() {
        val requested = ChatCompletionContext("@/workspace/src", TextRange(15), ChatCompletionCategory.FILES)
        assertTrue(isRefreshStillRelevant(requested, requested.copy()))
        assertFalse(isRefreshStillRelevant(requested, requested.copy(text = "@/workspace/docs")))
        assertFalse(isRefreshStillRelevant(requested, requested.copy(selection = TextRange(14))))
        assertFalse(isRefreshStillRelevant(requested, requested.copy(category = ChatCompletionCategory.TOOLS)))
    }

    @Test
    fun coldCacheReturnsImmediatelyWhileRemoteFetchIsStillPending() = runTest {
        val cache = WorkspaceCompletionSnapshotCache()
        val key = WorkspaceCompletionCacheKey("workspace-a", "src")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val enteredFetch = CompletableDeferred<Unit>()
        val pendingFetch = CompletableDeferred<List<WorkspaceFileEntry>?>()

        val immediate = cache.getOrRefresh(key, scope) {
            enteredFetch.complete(Unit)
            pendingFetch.await()
        }

        assertTrue(immediate.isEmpty())
        withContext(Dispatchers.Default) { withTimeout(5_000) { enteredFetch.await() } }
        assertFalse(pendingFetch.isCompleted)
        scope.cancel()
    }

    @Test
    fun identicalWorkspaceAndCwdQueriesShareOneRefreshRegardlessOfQueryText() = runTest {
        val cache = WorkspaceCompletionSnapshotCache()
        val key = WorkspaceCompletionCacheKey("workspace-b", "src")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val enteredFetch = CompletableDeferred<Unit>()
        val pendingFetch = CompletableDeferred<List<WorkspaceFileEntry>?>()
        var calls = 0
        val fetch: suspend () -> List<WorkspaceFileEntry>? = {
            calls++
            enteredFetch.complete(Unit)
            pendingFetch.await()
        }

        // Query text is intentionally absent from the cache key; every keystroke reuses this refresh.
        assertTrue(cache.getOrRefresh(key, scope, fetch).isEmpty())
        withContext(Dispatchers.Default) { withTimeout(5_000) { enteredFetch.await() } }
        assertTrue(cache.getOrRefresh(key, scope, fetch).isEmpty())
        assertEquals(1, calls)
        pendingFetch.complete(null)
        scope.cancel()
    }

    @Test
    fun successfulRefreshPublishesAnUpdateAndMakesSnapshotAvailable() = runTest {
        val cache = WorkspaceCompletionSnapshotCache()
        val key = WorkspaceCompletionCacheKey("workspace-c", "src")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val expected = listOf(WorkspaceFileEntry("src/main.kt", "main.kt", false, 12L, 1L))
        val updatedKey = async(start = CoroutineStart.UNDISPATCHED) { cache.updatedKeys.first() }

        assertTrue(cache.getOrRefresh(key, scope) { expected }.isEmpty())
        assertEquals(key, withContext(Dispatchers.Default) { withTimeout(5_000) { updatedKey.await() } })
        assertEquals(expected, cache.getOrRefresh(key, scope) { error("fresh snapshot should not refetch") })
        scope.cancel()
    }

    @Test
    fun expiredCacheReturnsLastGoodSnapshotBeforeStartingRefresh() = runTest {
        var now = 100L
        val cache = WorkspaceCompletionSnapshotCache(ttlMillis = 50L, nowMillis = { now })
        val key = WorkspaceCompletionCacheKey("workspace-d", "src")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val oldSnapshot = listOf(WorkspaceFileEntry("src/old.kt", "old.kt", false, 3L, 1L))
        val newSnapshot = listOf(WorkspaceFileEntry("src/new.kt", "new.kt", false, 4L, 2L))
        val firstUpdate = async(start = CoroutineStart.UNDISPATCHED) { cache.updatedKeys.first() }
        assertTrue(cache.getOrRefresh(key, scope) { oldSnapshot }.isEmpty())
        withContext(Dispatchers.Default) { withTimeout(5_000) { firstUpdate.await() } }

        now = 200L
        val refreshStarted = CompletableDeferred<Unit>()
        val pendingRefresh = CompletableDeferred<List<WorkspaceFileEntry>?>()
        val immediate = cache.getOrRefresh(key, scope) {
            refreshStarted.complete(Unit)
            pendingRefresh.await()
        }
        assertEquals(oldSnapshot, immediate)
        withContext(Dispatchers.Default) { withTimeout(5_000) { refreshStarted.await() } }
        assertFalse(pendingRefresh.isCompleted)
        pendingRefresh.complete(newSnapshot)
        scope.cancel()
    }
}
