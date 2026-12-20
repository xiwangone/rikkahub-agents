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
 * Approved plain-http hosts, in the two scopes that outlive one request.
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
class CleartextApprovalStore(private val context: Context) {
    private val store = context.cleartextApprovalDataStore
    private val keyAlwaysHosts = stringSetPreferencesKey("always_approved_cleartext_hosts")

    private val sessionHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val _sessionApproved = MutableStateFlow<Set<String>>(emptySet())
    val sessionApproved: StateFlow<Set<String>> = _sessionApproved.asStateFlow()

    val alwaysApprovedFlow: Flow<Set<String>> = store.data.map { prefs ->
        prefs[keyAlwaysHosts].orEmpty().map(CleartextGate::normalizeHost).toSet()
    }

    @Volatile
    private var alwaysSnapshot: Set<String>? = null

    fun start(scope: CoroutineScope) {
        scope.launch {
            alwaysApprovedFlow.collect { hosts -> alwaysSnapshot = hosts }
        }
    }

    /** Blocking first load for network threads; no-op once loaded. */
    fun ensureLoaded() {
        if (alwaysSnapshot != null) return
        val loaded = kotlinx.coroutines.runBlocking { alwaysApprovedFlow.first() }
        if (alwaysSnapshot == null) alwaysSnapshot = loaded
    }

    fun isApproved(host: String): Boolean {
        val normalized = CleartextGate.normalizeHost(host)
        if (sessionHosts.contains(normalized)) return true
        ensureLoaded()
        return alwaysSnapshot?.contains(normalized) == true
    }

    fun grantSession(host: String) {
        val normalized = CleartextGate.normalizeHost(host)
        if (sessionHosts.add(normalized)) {
            _sessionApproved.value = sessionHosts.toSet()
            AppLog.i(TAG, "cleartext host approved for this app session: $normalized")
        }
    }

    suspend fun grantAlways(host: String) {
        val normalized = CleartextGate.normalizeHost(host)
        store.edit { prefs ->
            prefs[keyAlwaysHosts] = prefs[keyAlwaysHosts].orEmpty() + normalized
        }
        AppLog.i(TAG, "cleartext host approved permanently: $normalized")
    }

    suspend fun revokeAlways(host: String) {
        val normalized = CleartextGate.normalizeHost(host)
        store.edit { prefs ->
            prefs[keyAlwaysHosts] = prefs[keyAlwaysHosts].orEmpty() - normalized
        }
        AppLog.i(TAG, "cleartext host approval revoked: $normalized")
    }

    fun revokeAllSession() {
        if (sessionHosts.isNotEmpty()) {
            sessionHosts.clear()
            _sessionApproved.value = emptySet()
            AppLog.i(TAG, "all session cleartext host approvals revoked")
        }
    }

    suspend fun revokeAllAlways() {
        store.edit { prefs -> prefs.remove(keyAlwaysHosts) }
        AppLog.i(TAG, "all permanent cleartext host approvals revoked")
    }

    /** 备份导出用快照：永久放行主机集（会话级放行不进备份）。 */
    suspend fun currentAlways(): Set<String> = alwaysApprovedFlow.first()

    /** 备份恢复用整份替换；主机名按与 grantAlways 相同的口径归一化。 */
    suspend fun restoreAlways(hosts: Set<String>) {
        val normalized = hosts.map(CleartextGate::normalizeHost).filter { it.isNotEmpty() }.toSet()
        store.edit { prefs ->
            if (normalized.isEmpty()) prefs.remove(keyAlwaysHosts) else prefs[keyAlwaysHosts] = normalized
        }
        alwaysSnapshot = normalized
    }
}
