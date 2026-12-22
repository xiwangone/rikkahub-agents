package me.rerere.rikkahub.ui.components.ai.completion

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CoroutineStart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceStorageArea
import kotlin.math.max

internal data class WorkspaceCompletionCacheKey(
    val workspaceId: String,
    val normalizedCwd: String,
)

/** Shared, process-memory cache. Each key has at most one in-flight remote enumeration. */
internal class WorkspaceCompletionSnapshotCache(
    private val ttlMillis: Long = CACHE_TTL_MILLIS,
    private val retryBackoffMillis: Long = ERROR_RETRY_BACKOFF_MILLIS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private data class Snapshot(
        var entries: List<WorkspaceFileEntry> = emptyList(),
        var cachedAt: Long = 0L,
        var retryAfter: Long = 0L,
        var lastAccessAt: Long = 0L,
        var refreshJob: Job? = null,
    )

    private val lock = Any()
    private val snapshots = mutableMapOf<WorkspaceCompletionCacheKey, Snapshot>()
    private val _updatedKeys = MutableSharedFlow<WorkspaceCompletionCacheKey>(extraBufferCapacity = 16)
    val updatedKeys = _updatedKeys.asSharedFlow()

    /** Returns the freshest snapshot available immediately and schedules a single background refresh. */
    fun getOrRefresh(
        key: WorkspaceCompletionCacheKey,
        scope: CoroutineScope,
        fetch: suspend () -> List<WorkspaceFileEntry>?,
    ): List<WorkspaceFileEntry> {
        val now = nowMillis()
        var jobToStart: Job? = null
        val result: List<WorkspaceFileEntry>
        synchronized(lock) {
            snapshots.entries.removeAll { (_, snapshot) ->
                snapshot.refreshJob?.isActive != true && now - snapshot.lastAccessAt > MAX_IDLE_MILLIS
            }
            val snapshot = snapshots.getOrPut(key) { Snapshot() }
            snapshot.lastAccessAt = now
            val fresh = snapshot.cachedAt > 0L && now - snapshot.cachedAt < ttlMillis
            if (!fresh && now >= snapshot.retryAfter && snapshot.refreshJob?.isCompleted != false) {
                val refresh = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    val ownJob = currentCoroutineContext()[Job]
                    try {
                        val loaded = fetch()
                        var published = false
                        synchronized(lock) {
                            if (snapshots[key] === snapshot && snapshot.refreshJob === ownJob) {
                                if (loaded != null) {
                                    snapshot.entries = loaded
                                    snapshot.cachedAt = nowMillis().coerceAtLeast(1L)
                                    snapshot.retryAfter = 0L
                                    published = true
                                } else {
                                    // Incomplete remote walks keep the last good snapshot and back off.
                                    snapshot.retryAfter = nowMillis() + retryBackoffMillis
                                }
                            }
                        }
                        if (published) _updatedKeys.emit(key)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        synchronized(lock) {
                            if (snapshots[key] === snapshot && snapshot.refreshJob === ownJob) {
                                // Cold errors remain an immediate empty result; stale data is retained.
                                snapshot.retryAfter = nowMillis() + retryBackoffMillis
                            }
                        }
                    } finally {
                        synchronized(lock) {
                            if (snapshots[key] === snapshot && snapshot.refreshJob === ownJob) {
                                snapshot.refreshJob = null
                            }
                        }
                    }
                }
                snapshot.refreshJob = refresh
                jobToStart = refresh
            }
            result = snapshot.entries
        }
        jobToStart?.start()
        return result
    }

    /** Explicit workspace refresh invalidation; all CWD snapshots for the workspace are discarded. */
    fun invalidateWorkspace(workspaceId: String) {
        synchronized(lock) {
            val matching = snapshots.filterKeys { it.workspaceId == workspaceId }
            matching.values.forEach { it.refreshJob?.cancel() }
            matching.keys.forEach(snapshots::remove)
        }
    }

    private companion object {
        const val CACHE_TTL_MILLIS = 5_000L
        const val ERROR_RETRY_BACKOFF_MILLIS = 5_000L
        const val MAX_IDLE_MILLIS = 10 * 60_000L
    }
}

private val processWorkspaceCompletionCache = WorkspaceCompletionSnapshotCache()

/** Call after an explicit workspace refresh to invalidate every CWD snapshot for that workspace. */
fun invalidateWorkspaceCompletionCache(workspaceId: String) {
    processWorkspaceCompletionCache.invalidateWorkspace(workspaceId)
}

class WorkspaceCompletionProvider internal constructor(
    private val workspaceId: String?,
    private val repository: WorkspaceRepository,
    currentCwd: String? = null,
    private val refreshScope: CoroutineScope,
    private val snapshots: WorkspaceCompletionSnapshotCache = processWorkspaceCompletionCache,
) : ChatCompletionProvider, ChatCompletionRefreshSource {
    override val id: String = "workspace_files"
    private val relativeCwd = currentCwd.toWorkspaceRelativePath()
    private val cacheKey = workspaceId?.let { WorkspaceCompletionCacheKey(it, relativeCwd) }
    private val contextLock = Any()
    private var latestRequest: ChatCompletionContext? = null

    /**
     * Cache policy: snapshots are shared by workspace id + normalized CWD and remain fresh for 5s.
     * CWD changes select a different key. Cold/expired reads never wait for remote I/O; an expired
     * snapshot is returned while one background refresh runs. Failures preserve the last good
     * snapshot and suppress retries for 5s; cold failures return an empty list during that backoff.
     * Call [invalidateWorkspaceCompletionCache] after an explicit workspace refresh.
     */
    override val refreshedContexts: Flow<ChatCompletionContext> = snapshots.updatedKeys.mapNotNull { updatedKey ->
        if (updatedKey != cacheKey) {
            null
        } else {
            synchronized(contextLock) { latestRequest }
        }
    }

    override suspend fun complete(context: ChatCompletionContext): ChatCompletionList? {
        val id = workspaceId
        if (context.category != ChatCompletionCategory.FILES || id.isNullOrBlank() || context.hasSelection) return null
        val mention = findWorkspaceMention(context.text, context.cursor) ?: return null
        synchronized(contextLock) { latestRequest = context }

        val query = mention.query.normalizeWorkspaceQuery()
        val absoluteQuery = mention.query.isWorkspaceAbsoluteQuery()
        val entries = snapshots.getOrRefresh(
            key = requireNotNull(cacheKey),
            scope = refreshScope,
            fetch = ::fetchEntries,
        )

        val items = entries
            .asSequence()
            .mapNotNull { entry ->
                val score = entry.matchScore(query, absoluteQuery) ?: return@mapNotNull null
                val path = entry.workspacePath()
                ChatCompletionItem(
                    label = path,
                    insertText = if (entry.isDirectory) "@$path/" else "@$path ",
                    icon = if (entry.isDirectory) HugeIcons.Folder01 else HugeIcons.File02,
                    sortScore = score,
                )
            }
            .sortedWith(
                compareByDescending<ChatCompletionItem> { it.sortScore }
                    .thenBy { it.label.length }
                    .thenBy { it.label.lowercase() },
            )
            .take(MAX_COMPLETION_ITEMS)
            .toList()

        // An empty result is still immediate and keeps the category popup alive while cold fetch runs.
        return ChatCompletionList(
            providerId = id,
            replacementRange = mention.range,
            items = items,
            showCategories = true,
        )
    }

    /** Null means remote enumeration was incomplete; the cache keeps the last-known-good snapshot. */
    private suspend fun fetchEntries(): List<WorkspaceFileEntry>? {
        val id = workspaceId ?: return null
        val result = mutableListOf<WorkspaceFileEntry>()
        val queue = ArrayDeque<String>()
        val seenDirs = mutableSetOf<String>()
        val seenEntries = mutableSetOf<String>()
        val matcherCache = mutableMapOf<String, WorkspaceIgnoreMatcher>()
        if (relativeCwd.isNotBlank()) {
            queue.add(relativeCwd)
            seenDirs += relativeCwd
        }
        queue.add("")
        seenDirs += ""
        var visitedDirs = 0
        var listingFailed = false

        while (queue.isNotEmpty() && result.size < MAX_INDEXED_ENTRIES && visitedDirs < MAX_INDEXED_DIRS) {
            val path = queue.removeFirst()
            visitedDirs++
            val ignoreMatcher = matcherForDirectory(path, matcherCache)
            val entries = try {
                repository.listFiles(id = id, area = WorkspaceStorageArea.FILES, path = path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                listingFailed = true
                emptyList()
            }
            entries.forEach { entry ->
                if (result.size >= MAX_INDEXED_ENTRIES) return@forEach
                if (ignoreMatcher.isIgnored(entry.path, entry.isDirectory)) return@forEach
                if (seenEntries.add(entry.path)) result += entry
                if (entry.isDirectory && queue.size < MAX_INDEXED_DIRS && seenDirs.add(entry.path)) {
                    queue.add(entry.path)
                }
            }
        }
        return if (listingFailed) null else result
    }

    private suspend fun matcherForDirectory(
        directory: String,
        cache: MutableMap<String, WorkspaceIgnoreMatcher>,
    ): WorkspaceIgnoreMatcher {
        val normalized = directory.toWorkspaceRelativePath()
        cache[normalized]?.let { return it }
        var matcher = WorkspaceIgnoreMatcher()
        directoryAncestors(normalized).forEach { path ->
            cache[path]?.let {
                matcher = it
                return@forEach
            }
            val gitignore = readGitignore(path)
            if (gitignore != null) matcher = matcher.withGitignore(path, gitignore)
            cache[path] = matcher
        }
        return matcher
    }

    private suspend fun readGitignore(directory: String): String? {
        val id = workspaceId ?: return null
        val path = if (directory.isBlank()) ".gitignore" else "$directory/.gitignore"
        return try {
            repository.readText(id, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun directoryAncestors(path: String): List<String> {
        if (path.isBlank()) return listOf("")
        val result = mutableListOf("")
        path.split('/').filter { it.isNotBlank() }.fold("") { current, part ->
            val next = if (current.isBlank()) part else "$current/$part"
            result += next
            next
        }
        return result
    }

    private fun WorkspaceFileEntry.workspacePath(): String = "/workspace/$path"

    private fun WorkspaceFileEntry.matchScore(query: String, absoluteQuery: Boolean): Int? {
        val normalizedPath = path.lowercase()
        val normalizedName = name.lowercase()
        val normalizedQuery = query.lowercase()
        val globalScore = if (normalizedQuery.isBlank()) {
            1
        } else {
            max(
                normalizedPath.fuzzyScore(normalizedQuery) ?: -1,
                normalizedName.fuzzyScore(normalizedQuery) ?: -1,
            ).takeIf { it >= 0 } ?: return null
        }
        val cwdScore = if (!absoluteQuery) matchCwdScore(normalizedQuery) else null
        return max(globalScore, cwdScore ?: -1) + if (isDirectory) DIRECTORY_SCORE_BONUS else 0
    }

    private fun WorkspaceFileEntry.matchCwdScore(query: String): Int? {
        val cwdPath = path.relativeToCwdOrNull()?.lowercase() ?: return null
        val score = if (query.isBlank()) {
            1
        } else {
            max(
                cwdPath.fuzzyScore(query) ?: -1,
                name.lowercase().fuzzyScore(query) ?: -1,
            ).takeIf { it >= 0 } ?: return null
        }
        return score + CWD_SCORE_BONUS
    }

    private fun String.relativeToCwdOrNull(): String? {
        if (relativeCwd.isBlank()) return this
        if (this == relativeCwd) return ""
        val prefix = "$relativeCwd/"
        return if (startsWith(prefix)) removePrefix(prefix) else null
    }

    private fun String.fuzzyScore(query: String): Int? {
        if (query.isBlank()) return 1
        if (this == query) return 1000
        if (startsWith(query)) return 900 - length.coerceAtMost(200)
        val containsIndex = indexOf(query)
        if (containsIndex >= 0) return 800 - containsIndex.coerceAtMost(200)
        var queryIndex = 0
        var firstMatch = -1
        var lastMatch = -1
        forEachIndexed { index, char ->
            if (queryIndex < query.length && char == query[queryIndex]) {
                if (firstMatch < 0) firstMatch = index
                lastMatch = index
                queryIndex++
            }
        }
        if (queryIndex != query.length) return null
        val span = (lastMatch - firstMatch + 1).coerceAtLeast(query.length)
        return 500 - span.coerceAtMost(300) - firstMatch.coerceAtLeast(0).coerceAtMost(100)
    }

    private fun String.normalizeWorkspaceQuery(): String =
        replace('\\', '/').trimStart().removeWorkspacePrefix().trimStart('/')

    private fun String?.toWorkspaceRelativePath(): String {
        if (isNullOrBlank()) return ""
        return replace('\\', '/')
            .trim()
            .removeWorkspacePrefix()
            .trim('/')
    }

    private fun String.isWorkspaceAbsoluteQuery(): Boolean {
        val normalized = replace('\\', '/').trimStart()
        return normalized.startsWith("/") || normalized == "workspace" || normalized.startsWith("workspace/")
    }

    private fun String.removeWorkspacePrefix(): String = when {
        this == "/workspace" || this == "workspace" -> ""
        startsWith("/workspace/") -> removePrefix("/workspace/")
        startsWith("workspace/") -> removePrefix("workspace/")
        else -> this
    }

    private data class WorkspaceMention(val query: String, val range: TextRange)

    private fun findWorkspaceMention(text: String, cursor: Int): WorkspaceMention? {
        if (cursor < 0 || cursor > text.length) return null
        val prefix = text.substring(0, cursor)
        val start = prefix.lastIndexOf('@')
        if (start < 0) return null
        if (start > 0 && !text[start - 1].isMentionBoundary()) return null
        val query = prefix.substring(start + 1)
        if (query.any { it.isWhitespace() }) return null
        return WorkspaceMention(query = query, range = TextRange(start, cursor))
    }

    private fun Char.isMentionBoundary(): Boolean = isWhitespace() || this in "([{<\"'"

    companion object {
        private const val MAX_COMPLETION_ITEMS = 8
        private const val MAX_INDEXED_ENTRIES = 500
        private const val MAX_INDEXED_DIRS = 80
        private const val DIRECTORY_SCORE_BONUS = 25
        private const val CWD_SCORE_BONUS = 1_500
    }
}
