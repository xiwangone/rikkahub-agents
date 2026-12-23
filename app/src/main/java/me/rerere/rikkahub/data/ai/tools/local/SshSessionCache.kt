package me.rerere.rikkahub.data.ai.tools.local

import com.jcraft.jsch.Session
import me.rerere.workspace.ssh.JumpHostProxy
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal const val SSH_SESSION_CACHE_TTL_MS: Long = 90_000L

/** Idle entries kept for reuse; actively leased sessions may exceed this briefly. */
internal const val SSH_SESSION_CACHE_MAX_IDLE: Int = 16

/**
 * Cache key: dial endpoint, user, credential fingerprint, jump route, and a
 * fingerprint of connection-shaping options (ssh_options / logical host
 * identity) so a session built with stale options is never reused.
 */
internal data class SshSessionKey(
    val host: String,
    val port: Int,
    val user: String,
    val authHash: String,
    val jump: String?,
    val configFingerprint: String = "",
)

/** Fingerprint of the option text + logical identity that shaped a session. */
internal fun sshConfigFingerprint(extraOptions: String?, hostKeyAlias: String?, logicalPort: Int): String {
    val material = "${hostKeyAlias.orEmpty()}:$logicalPort\n${extraOptions.orEmpty()}"
    return java.security.MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

internal data class CachedSshSession(
    val session: Session,
    val tunnel: JumpHostProxy?,
    val fromCache: Boolean,
)

internal data class SshConnection(
    val session: Session,
    val tunnel: JumpHostProxy?,
)

internal fun JumpSpec.cacheKeyPart(): String = "$host:$port:$user:${auth.cacheFingerprint()}"

/**
 * Short-lived SSH session cache with lease counting.
 *
 * A leased session is never disconnected by TTL expiry, network-label change
 * or another caller's failure: the entry is retired (no new leases) and
 * closed when the last lease ends. The only immediate close is
 * [invalidateSession] with force=true, used by the timeout watchdog to
 * unblock a stuck operation; that can fail a concurrent lease on the same
 * session, which then retries on a fresh connection.
 */
internal class SshSessionCache(
    private val ttlMs: Long = SSH_SESSION_CACHE_TTL_MS,
    private val maxIdleEntries: Int = SSH_SESSION_CACHE_MAX_IDLE,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val isAlive: (Session) -> Boolean = { it.isConnected },
) {
    private class Entry(
        val session: Session,
        val tunnel: JumpHostProxy?,
        val networkLabel: String?,
        @Volatile var lastUsedMs: Long,
    ) {
        val leases = AtomicInteger(0)
        @Volatile var retired = false
    }

    private val entries = ConcurrentHashMap<SshSessionKey, Entry>()
    private val retired = ConcurrentHashMap.newKeySet<Entry>()
    private val lock = Mutex()

    suspend fun acquire(
        key: SshSessionKey,
        networkLabel: String? = null,
        connect: suspend () -> SshConnection,
    ): CachedSshSession {
        return lock.withLock {
            evictExpiredLocked()
            val now = nowMs()
            val existing = entries[key]
            val reusable = existing != null && !existing.retired &&
                existing.networkLabel == networkLabel
            if (existing != null && reusable && isAlive(existing.session)) {
                existing.lastUsedMs = now
                existing.leases.incrementAndGet()
                return@withLock CachedSshSession(existing.session, existing.tunnel, fromCache = true)
            }
            if (existing != null) {
                entries.remove(key, existing)
                retire(existing)
            }
            val fresh = connect()
            val entry = Entry(fresh.session, fresh.tunnel, networkLabel, now)
            entry.leases.set(1)
            entries[key] = entry
            trimIdleLocked()
            CachedSshSession(fresh.session, fresh.tunnel, fromCache = false)
        }
    }

    /** End one lease normally; the session stays cached for reuse. */
    fun release(key: SshSessionKey, session: Session? = null) {
        val entry = entries[key]?.takeIf { session == null || it.session === session }
            ?: retired.firstOrNull { session != null && it.session === session }
            ?: return
        entry.lastUsedMs = nowMs()
        endLease(entry)
        trimIdle()
    }

    /**
     * End the caller's lease after a failure and retire the entry. Other
     * leases keep running; the session closes when the last one ends.
     */
    fun invalidate(key: SshSessionKey, session: Session) {
        val entry = entries[key] ?: return
        if (entry.session !== session) return
        entries.remove(key, entry)
        retire(entry)
        endLease(entry)
    }

    /**
     * Retire by session identity. With [force] (timeout watchdog) the session
     * is disconnected immediately even if other leases exist, because closing
     * the socket is the only way to unblock the stuck operation.
     */
    fun invalidateSession(session: Session, force: Boolean = true): Boolean {
        var removed = false
        for ((key, entry) in entries.entries) {
            if (entry.session === session && entries.remove(key, entry)) {
                removed = true
                if (force) {
                    retired.remove(entry)
                    disconnectEntry(entry)
                } else {
                    retire(entry)
                }
            }
        }
        if (!removed) {
            val entry = retired.firstOrNull { it.session === session }
            if (entry != null) {
                removed = true
                if (force) {
                    retired.remove(entry)
                    disconnectEntry(entry)
                }
            }
        }
        if (!removed && force) runCatching { session.disconnect() }
        return removed
    }

    private fun endLease(entry: Entry) {
        val remaining = entry.leases.updateAndGet { (it - 1).coerceAtLeast(0) }
        if (remaining == 0 && entry.retired && retired.remove(entry)) {
            disconnectEntry(entry)
        }
    }

    private fun retire(entry: Entry) {
        entry.retired = true
        if (entry.leases.get() == 0) {
            retired.remove(entry)
            disconnectEntry(entry)
        } else {
            retired.add(entry)
        }
    }

    private fun evictExpiredLocked() {
        val now = nowMs()
        for ((key, entry) in entries.entries) {
            if (now - entry.lastUsedMs >= ttlMs && entries.remove(key, entry)) {
                retire(entry)
            }
        }
    }

    private fun trimIdle() {
        // Best-effort outside the acquire lock; entries map operations are atomic.
        trimIdleLocked()
    }

    private fun trimIdleLocked() {
        val idle = entries.entries
            .filter { it.value.leases.get() == 0 }
            .sortedBy { it.value.lastUsedMs }
        var excess = idle.size - maxIdleEntries
        for ((key, entry) in idle) {
            if (excess <= 0) break
            if (entries.remove(key, entry)) {
                retire(entry)
                excess--
            }
        }
    }

    private fun disconnectEntry(entry: Entry) {
        runCatching { entry.session.disconnect() }
        runCatching { entry.tunnel?.close() }
    }

    fun size(): Int = entries.size

    /** Test/debug: sessions retired but still leased. */
    fun retiredSize(): Int = retired.size

    fun closeAll() {
        val all = entries.values.toList() + retired.toList()
        entries.clear()
        retired.clear()
        all.distinct().forEach { disconnectEntry(it) }
    }
}

internal val sharedSshSessionCache = SshSessionCache()
