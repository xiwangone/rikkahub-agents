package me.rerere.rikkahub.data.agentrun

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "AgentRunRepository"

/**
 * Phase 24 — single shared writer/reader for the unified `agent_runs` ledger.
 *
 * All five autonomous paths (cron, workflow, sub-agent, Telegram, external automation)
 * write through this one repository. Every mutating method serialises through a single
 * [Mutex] so two concurrent runs transitioning at the same time can't last-writer-win
 * each other's `status` / `last_error` fields — each transition is read-modify-write
 * under the lock.
 *
 * Write throughput is comfortably within budget: the absolute peak is a workflow burst at
 * roughly ten writes/sec, far below what a serialised Room writer handles.
 *
 * Every public method is best-effort: ledger failures are logged, never thrown. The
 * ledger is observability infrastructure — a write failure here must never break the
 * domain run it is shadowing.
 */
class AgentRunRepository(private val dao: AgentRunDao) {

    private val writeMutex = Mutex()

    /**
     * Open a new ledger row. Returns the generated row id (a UUID string). The row starts
     * in [AgentRunStatus.running] with `started_at_ms` set — callers that need a distinct
     * `queued` phase should call [setStatus] afterwards, but for the five v1 paths the run
     * is already executing by the time the row is opened.
     *
     * On failure a fallback UUID is still returned so callers can keep a stable handle and
     * later [setStatus] / [markTerminal] calls simply no-op against a missing row.
     */
    suspend fun open(
        kind: AgentRunKind,
        domainId: String,
        parentRunId: String? = null,
        metadata: JsonObject? = null,
        status: AgentRunStatus = AgentRunStatus.running,
    ): String {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val started = if (status == AgentRunStatus.queued || status == AgentRunStatus.awaiting_approval) null else now
        val row = AgentRun(
            id = id,
            kind = kind.wire,
            domainId = domainId,
            parentRunId = parentRunId,
            status = status.name,
            createdAtMs = now,
            updatedAtMs = now,
            startedAtMs = started,
            finishedAtMs = null,
            lastError = null,
            metadataJson = boundMetadata(metadata),
        )
        runCatching {
            writeMutex.withLock {
                dao.insert(row)
                dao.purgeOldest(AgentRunDefaults.RETENTION_CAP)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            logSafe { AppLog.e(TAG, "open($kind, $domainId) failed", it) }
        }
        return id
    }

    /**
     * Move a row to a non-terminal status (e.g. `running`, `awaiting_approval`). Read-
     * modify-write under the lock. No-ops if the row is unknown or already terminal.
     */
    suspend fun setStatus(id: String, status: AgentRunStatus, lastError: String? = null) {
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                val current = AgentRunStatus.fromName(existing.status)
                if (current.isTerminal) return@withLock
                val now = System.currentTimeMillis()
                dao.update(
                    existing.copy(
                        status = status.name,
                        updatedAtMs = now,
                        startedAtMs = existing.startedAtMs ?: if (status == AgentRunStatus.running) now else null,
                        lastError = lastError?.take(LAST_ERROR_MAX) ?: existing.lastError,
                    )
                )
            }
        }.onFailure {
            if (it is CancellationException) throw it
            logSafe { AppLog.e(TAG, "setStatus($id, $status) failed", it) }
        }
    }

    /**
     * Move a row to a terminal status. Idempotent — if the row is already terminal the
     * call is a no-op so a process-lost row can't be overwritten by a late terminal write
     * from a coroutine that survived.
     */
    suspend fun markTerminal(id: String, status: AgentRunStatus, lastError: String? = null) {
        if (!status.isTerminal) {
            logSafe { AppLog.i(TAG, "markTerminal($id) called with non-terminal status $status — ignoring") }
            return
        }
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                if (AgentRunStatus.fromName(existing.status).isTerminal) return@withLock
                val now = System.currentTimeMillis()
                dao.update(
                    existing.copy(
                        status = status.name,
                        updatedAtMs = now,
                        finishedAtMs = now,
                        lastError = lastError?.take(LAST_ERROR_MAX) ?: existing.lastError,
                    )
                )
            }
        }.onFailure {
            if (it is CancellationException) throw it
            logSafe { AppLog.e(TAG, "markTerminal($id, $status) failed", it) }
        }
    }

    fun observeRecent(limit: Int = 50): Flow<List<AgentRun>> = dao.observeRecent(limit)

    // Read failures are logged before falling back: an empty result from a
    // failed read must stay distinguishable from "no rows" in the log.
    suspend fun getRecent(limit: Int = 50): List<AgentRun> =
        runCatching { dao.getRecent(limit) }
            .onFailure { logReadFailure("getRecent", it) }
            .getOrDefault(emptyList())

    suspend fun getByDomainId(kind: AgentRunKind, domainId: String, limit: Int = 100): List<AgentRun> =
        runCatching { dao.getByDomainId(kind.wire, domainId, limit) }
            .onFailure { logReadFailure("getByDomainId($kind, $domainId)", it) }
            .getOrDefault(emptyList())

    suspend fun getChildren(parentRunId: String): List<AgentRun> =
        runCatching { dao.getChildren(parentRunId) }
            .onFailure { logReadFailure("getChildren($parentRunId)", it) }
            .getOrDefault(emptyList())

    /** In-flight rows untouched since [beforeMs] — for boot recovery. */
    suspend fun getStranded(beforeMs: Long): List<AgentRun> =
        getStrandedOrNull(beforeMs) ?: emptyList()

    /**
     * Like [getStranded] but returns null when the read itself failed, so
     * boot recovery can tell "ledger unreadable" apart from "nothing
     * stranded" instead of reporting the latter.
     */
    suspend fun getStrandedOrNull(beforeMs: Long): List<AgentRun>? =
        runCatching { dao.findStranded(beforeMs) }
            .onFailure { logReadFailure("getStranded", it) }
            .getOrNull()

    suspend fun getById(id: String): AgentRun? =
        runCatching { dao.getById(id) }
            .onFailure { logReadFailure("getById($id)", it) }
            .getOrNull()

    suspend fun count(): Int = runCatching { dao.count() }
        .onFailure { logReadFailure("count", it) }
        .getOrDefault(0)

    suspend fun countByStatusSince(status: AgentRunStatus, sinceMs: Long): Int =
        runCatching { dao.countByStatusSince(status.name, sinceMs) }
            .onFailure { logReadFailure("countByStatusSince($status)", it) }
            .getOrDefault(0)

    private fun logReadFailure(what: String, error: Throwable) {
        if (error is CancellationException) throw error
        logSafe { AppLog.e(TAG, "$what failed", error) }
    }

    /**
     * Flip every supplied row to [AgentRunStatus.process_lost] under the lock. Used by
     * [AgentRunBootRecovery]; returns the count actually flipped (rows that turned terminal
     * between the scan and the flip are skipped).
     */
    suspend fun markAllProcessLost(ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        return runCatching {
            writeMutex.withLock {
                dao.markProcessLost(ids, System.currentTimeMillis())
            }
        }.onFailure {
            if (it is CancellationException) throw it
            logSafe { AppLog.e(TAG, "markAllProcessLost failed", it) }
        }
            .getOrDefault(0)
    }

    private fun boundMetadata(metadata: JsonObject?): String? {
        if (metadata == null) return null
        val encoded = runCatching { metadata.toString() }.getOrNull() ?: return null
        // 4 KB cap so a runaway writer can't bloat the table. If it's over, drop it rather
        // than store a truncated-and-now-invalid JSON blob.
        return if (encoded.toByteArray(Charsets.UTF_8).size <= AgentRunDefaults.METADATA_MAX_BYTES) {
            encoded
        } else {
            logSafe { AppLog.w(TAG, "metadata_json over ${AgentRunDefaults.METADATA_MAX_BYTES} bytes — dropping") }
            null
        }
    }

    companion object {
        /** `last_error` column is kept short — full detail lives in the domain table. */
        private const val LAST_ERROR_MAX = 500
    }
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash the code under test. Mirrors
 * `WorkflowActionRunner.logSafe`.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
