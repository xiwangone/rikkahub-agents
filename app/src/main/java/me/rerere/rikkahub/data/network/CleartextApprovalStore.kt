package me.rerere.rikkahub.data.network

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.common.http.CleartextGate
import me.rerere.rikkahub.data.log.AppLog
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "CleartextApprovalStore"

private val Context.cleartextApprovalDataStore by preferencesDataStore(name = "cleartext_approval")

/** How long an approved cleartext host stays approved. */
enum class CleartextApprovalScope {
    /** Only the request that asked. */
    ONCE,

    /** Until the app process ends. */
    SESSION,

    /** Persisted until revoked in Settings. */
    ALWAYS,
}

/**
 * Canonical approval key for one cleartext host and effective port.
 * The separator is not a host character, so IPv6 literals stay
 * unambiguous. Records written before approvals were port-scoped are
 * bare host names: they never match a key built here, so the first
 * request to each port asks again instead of silently widening the
 * old grant to every port on the host.
 */
internal fun cleartextApprovalKey(host: String, port: Int): String =
    "${CleartextGate.normalizeHost(host)}|$port"

/** Display form of an approval key: `host:port`, `[ipv6]:port`, or a legacy bare host. */
internal fun cleartextApprovalDisplay(key: String): String {
    val separator = key.lastIndexOf('|')
    if (separator <= 0) return key
    val host = key.substring(0, separator)
    val port = key.substring(separator + 1)
    return if (host.contains(':')) "[$host]:$port" else "$host:$port"
}

/**
 * Approved plain-http host/port pairs, in the two scopes that outlive
 * one request.
 *
 * Session grants live in memory only: the HTTP layer has no conversation
 * context to scope them to (requests come from providers, tools, sync and
 * external channels alike), so "session" means this app process. Always
 * grants persist in DataStore and are listed and revocable in Settings.
 *
 * [alwaysApprovedSnapshot] mirrors the persisted set for the synchronous
 * check on network threads; it is refreshed by a collector started in
 * [start] and loaded on demand by [ensureLoaded] before the first check
 * that needs it, so a cold start cannot mistake "not loaded yet" for
 * "not approved" and prompt for a host the user already approved.
 */
/**
 * Normalize a persisted always-approved set for the synchronous snapshot:
 * trimmed, lowercased, blanks dropped. Pure so the grant/revoke snapshot
 * sync can be unit-tested without a DataStore.
 */
internal fun cleartextSnapshotFrom(stored: Set<String>?): Set<String> =
    stored.orEmpty()
        .map { it.trim().lowercase(java.util.Locale.ROOT) }
        .filter { it.isNotEmpty() }
        .toSet()

class CleartextApprovalStore(private val context: Context) {
    private val store = context.cleartextApprovalDataStore
    private val keyAlwaysHosts = stringSetPreferencesKey("always_approved_cleartext_hosts")

    private val sessionHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _sessionApproved = MutableStateFlow<Set<String>>(emptySet())
    val sessionApproved: StateFlow<Set<String>> = _sessionApproved.asStateFlow()

    val alwaysApprovedFlow: Flow<Set<String>> = store.data.map { prefs ->
        prefs[keyAlwaysHosts].orEmpty()
            .map { it.trim().lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    @Volatile
    private var alwaysSnapshot: Set<String>? = null

    fun start(scope: CoroutineScope) {
        scope.launch {
            alwaysApprovedFlow.collect { hosts -> alwaysSnapshot = hosts }
        }
    }

    /**
     * Blocking first load for network threads; no-op once loaded. The main
     * thread never blocks here: it fails closed (not approved) until the
     * collector started in [start] warms the snapshot, and the caller then
     * refuses main-thread requests explicitly instead of freezing the UI
     * on a DataStore decode.
     */
    fun ensureLoaded() {
        if (alwaysSnapshot != null) return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return
        val loaded = kotlinx.coroutines.runBlocking { alwaysApprovedFlow.first() }
        if (alwaysSnapshot == null) alwaysSnapshot = loaded
    }

    private fun syncSnapshot(prefs: androidx.datastore.preferences.core.Preferences) {
        alwaysSnapshot = cleartextSnapshotFrom(prefs[keyAlwaysHosts])
    }

    fun isApproved(host: String, port: Int): Boolean {
        val key = cleartextApprovalKey(host, port)
        if (sessionHosts.contains(key)) return true
        ensureLoaded()
        return alwaysSnapshot?.contains(key) == true
    }

    fun grantSession(host: String, port: Int) {
        val key = cleartextApprovalKey(host, port)
        if (sessionHosts.add(key)) {
            _sessionApproved.value = sessionHosts.toSet()
            AppLog.i(
                TAG,
                "cleartext host approved for this app session: ${cleartextApprovalDisplay(key)}",
            )
        }
    }

    suspend fun grantAlways(host: String, port: Int) {
        val key = cleartextApprovalKey(host, port)
        // Drop the legacy host-only record for this host: it no longer
        // grants anything, and leaving it listed would imply coverage
        // the port-scoped key does not have.
        val legacy = CleartextGate.normalizeHost(host)
        // Sync the snapshot from the edit result before returning: the
        // collector refresh is asynchronous, and a request arriving right
        // after this grant must not prompt again against a stale snapshot.
        syncSnapshot(store.edit { prefs ->
            prefs[keyAlwaysHosts] = prefs[keyAlwaysHosts].orEmpty() - legacy + key
        })
        AppLog.i(TAG, "cleartext host approved permanently: ${cleartextApprovalDisplay(key)}")
    }

    /** Revoke one stored approval [key] exactly as listed (legacy bare hosts included). */
    suspend fun revokeAlways(key: String) {
        val normalized = key.trim().lowercase(java.util.Locale.ROOT)
        syncSnapshot(store.edit { prefs ->
            prefs[keyAlwaysHosts] = prefs[keyAlwaysHosts].orEmpty() - normalized
        })
        AppLog.i(TAG, "cleartext host approval revoked: ${cleartextApprovalDisplay(normalized)}")
    }

    fun revokeAllSession() {
        if (sessionHosts.isNotEmpty()) {
            sessionHosts.clear()
            _sessionApproved.value = emptySet()
            AppLog.i(TAG, "all session cleartext host approvals revoked")
        }
    }

    suspend fun revokeAllAlways() {
        syncSnapshot(store.edit { prefs -> prefs.remove(keyAlwaysHosts) })
        AppLog.i(TAG, "all permanent cleartext host approvals revoked")
    }

    /** 备份导出用快照：永久放行主机集（会话级放行不进备份）。 */
    suspend fun currentAlways(): Set<String> = alwaysApprovedFlow.first()

    /**
     * 备份恢复用整份替换。条目原样保留（只做大小写归一）：旧备份里的
     * host-only 条目不匹配任何 host|port 键，恢复后首次访问对应端口
     * 会重新询问，不会把旧授权扩大到全部端口。
     */
    suspend fun restoreAlways(hosts: Set<String>) {
        val normalized = hosts
            .map { it.trim().lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .toSet()
        store.edit { prefs ->
            if (normalized.isEmpty()) prefs.remove(keyAlwaysHosts) else prefs[keyAlwaysHosts] = normalized
        }
        alwaysSnapshot = normalized
    }
}
