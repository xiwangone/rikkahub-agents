package me.rerere.rikkahub.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits

private val Context.termuxDataStore by preferencesDataStore(name = "termux_prefs")

/**
 * DataStore-backed settings store for Termux-specific knobs, plus the app-wide per-turn
 * wall-clock budget (surfaced here because GitHub issue #5 requested it alongside the
 * Termux timeouts). Mirrors [me.rerere.rikkahub.browser.BrowserPreferences] in shape.
 *
 * The [init] block pushes persisted values into the runtime holders ([TermuxRuntime] and
 * [ToolRuntimeLimits]) immediately on construction so all non-suspend callers (TermuxTool,
 * GenerationLoop) read live values without needing a coroutine context.
 *
 * All read paths clamp on read; all write paths clamp on write. A value stored from an
 * older build that exceeds a tightened ceiling is silently clamped on the next read.
 */
class TermuxPreferences(private val context: Context) {

    private val store = context.termuxDataStore

    private val commandTimeoutKey = longPreferencesKey("command_timeout_ms")
    private val turnBudgetKey     = longPreferencesKey("turn_budget_ms")
    private val verifyTimeoutKey  = longPreferencesKey("verify_timeout_ms")
    private val workingDirKey     = stringPreferencesKey("working_dir")
    private val maxStdoutKey      = intPreferencesKey("max_stdout_bytes")
    private val maxStderrKey      = intPreferencesKey("max_stderr_bytes")
    private val aptWrapKey        = booleanPreferencesKey("apt_wrap_enabled")
    private val lastVerifiedMsKey = longPreferencesKey("last_verified_ms")

    /** Latest hydrated config, for the synchronous snapshot fast path. */
    @Volatile
    private var cachedConfig: TermuxRuntimeConfig? = null

    init {
        // Seed the runtime holders SYNCHRONOUSLY from DataStore when constructed
        // off the main thread. Without this, a Termux tool call in a session that
        // never opened Settings -> Termux would use compile-time defaults rather
        // than saved values, because Koin singles are lazy and the collector
        // below may not have emitted yet. Main-thread construction (the eager
        // app-start path) skips the blocking seed and hydrates asynchronously;
        // snapshotBlocking() still falls back to one blocking read before the
        // first emission, so no caller ever sees guessed defaults.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            applyConfig(snapshotBlocking())
        }

        // One collector keeps the cache and runtime holders live on subsequent
        // user edits. A single store.data subscription also avoids several
        // collectors concurrently reading the same MutablePreferences instance
        // during cold start. This scope is intentionally NOT stored as a field
        // — it is process-lived, like the singleton itself.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            store.data.collect { prefs -> applyConfig(configFrom(prefs)) }
        }
        // Wire the write-back path so every future markVerifiedOk()/clearVerified() persists.
        me.rerere.rikkahub.data.ai.tools.local.TermuxIntegration.persister = { ms ->
            scope.launch { setLastVerifiedMs(ms) }
        }
    }

    private fun configFrom(prefs: androidx.datastore.preferences.core.Preferences) =
        TermuxRuntimeConfig(
            commandTimeoutMs   = TermuxDefaults.clampCommandTimeoutMs(prefs[commandTimeoutKey] ?: TermuxDefaults.DEFAULT_COMMAND_TIMEOUT_MS),
            turnBudgetMs       = TermuxDefaults.clampTurnBudgetMs(prefs[turnBudgetKey]         ?: TermuxDefaults.DEFAULT_TURN_BUDGET_MS),
            verifyTimeoutMs    = TermuxDefaults.clampVerifyTimeoutMs(prefs[verifyTimeoutKey]    ?: TermuxDefaults.DEFAULT_VERIFY_TIMEOUT_MS),
            defaultWorkingDir  = TermuxDefaults.clampWorkingDir(prefs[workingDirKey]           ?: TermuxDefaults.DEFAULT_WORKING_DIR),
            maxStdoutBytes     = TermuxDefaults.clampMaxStdout(prefs[maxStdoutKey]             ?: TermuxDefaults.DEFAULT_MAX_STDOUT),
            maxStderrBytes     = TermuxDefaults.clampMaxStderr(prefs[maxStderrKey]             ?: TermuxDefaults.DEFAULT_MAX_STDERR),
            aptWrapEnabled     = prefs[aptWrapKey]                                             ?: TermuxDefaults.DEFAULT_APT_WRAP_ENABLED,
            lastVerifiedMs     = prefs[lastVerifiedMsKey]                                      ?: 0L,
        )

    private fun applyConfig(cfg: TermuxRuntimeConfig) {
        cachedConfig = cfg
        TermuxRuntime.commandTimeoutMs   = cfg.commandTimeoutMs
        TermuxRuntime.verifyTimeoutMs    = cfg.verifyTimeoutMs
        TermuxRuntime.defaultWorkingDir  = cfg.defaultWorkingDir
        TermuxRuntime.maxStdoutBytes     = cfg.maxStdoutBytes
        TermuxRuntime.maxStderrBytes     = cfg.maxStderrBytes
        TermuxRuntime.aptWrapEnabled     = cfg.aptWrapEnabled
        ToolRuntimeLimits.turnBudgetMs   = cfg.turnBudgetMs
        // Issue #14: restore the "verified/connected" indicator across app
        // restarts. Only fill it if nothing has been verified meanwhile, so a
        // verify that lands first is never overwritten by a stale value.
        val integration = me.rerere.rikkahub.data.ai.tools.local.TermuxIntegration
        if (integration.lastVerifiedOkAtMs == 0L && cfg.lastVerifiedMs != 0L) {
            integration.restoreVerifiedAt(cfg.lastVerifiedMs)
        }
    }

    // --- Flow accessors -------------------------------------------------------------------

    fun commandTimeoutFlow(): Flow<Long> = store.data.map { prefs ->
        TermuxDefaults.clampCommandTimeoutMs(
            prefs[commandTimeoutKey] ?: TermuxDefaults.DEFAULT_COMMAND_TIMEOUT_MS
        )
    }

    fun turnBudgetFlow(): Flow<Long> = store.data.map { prefs ->
        TermuxDefaults.clampTurnBudgetMs(
            prefs[turnBudgetKey] ?: TermuxDefaults.DEFAULT_TURN_BUDGET_MS
        )
    }

    fun verifyTimeoutFlow(): Flow<Long> = store.data.map { prefs ->
        TermuxDefaults.clampVerifyTimeoutMs(
            prefs[verifyTimeoutKey] ?: TermuxDefaults.DEFAULT_VERIFY_TIMEOUT_MS
        )
    }

    fun defaultWorkingDirFlow(): Flow<String> = store.data.map { prefs ->
        TermuxDefaults.clampWorkingDir(
            prefs[workingDirKey] ?: TermuxDefaults.DEFAULT_WORKING_DIR
        )
    }

    fun maxStdoutFlow(): Flow<Int> = store.data.map { prefs ->
        TermuxDefaults.clampMaxStdout(
            prefs[maxStdoutKey] ?: TermuxDefaults.DEFAULT_MAX_STDOUT
        )
    }

    fun maxStderrFlow(): Flow<Int> = store.data.map { prefs ->
        TermuxDefaults.clampMaxStderr(
            prefs[maxStderrKey] ?: TermuxDefaults.DEFAULT_MAX_STDERR
        )
    }

    fun aptWrapEnabledFlow(): Flow<Boolean> = store.data.map { prefs ->
        prefs[aptWrapKey] ?: TermuxDefaults.DEFAULT_APT_WRAP_ENABLED
    }

    // --- Suspend writers (clamped before persist) -----------------------------------------

    suspend fun setCommandTimeoutMs(ms: Long) {
        store.edit { it[commandTimeoutKey] = TermuxDefaults.clampCommandTimeoutMs(ms) }
        snapshot()
    }

    suspend fun setTurnBudgetMs(ms: Long) {
        store.edit { it[turnBudgetKey] = TermuxDefaults.clampTurnBudgetMs(ms) }
        snapshot()
    }

    suspend fun setVerifyTimeoutMs(ms: Long) {
        store.edit { it[verifyTimeoutKey] = TermuxDefaults.clampVerifyTimeoutMs(ms) }
        snapshot()
    }

    suspend fun setDefaultWorkingDir(dir: String) {
        store.edit { it[workingDirKey] = TermuxDefaults.clampWorkingDir(dir) }
        snapshot()
    }

    suspend fun setMaxStdoutBytes(bytes: Int) {
        store.edit { it[maxStdoutKey] = TermuxDefaults.clampMaxStdout(bytes) }
        snapshot()
    }

    suspend fun setMaxStderrBytes(bytes: Int) {
        store.edit { it[maxStderrKey] = TermuxDefaults.clampMaxStderr(bytes) }
        snapshot()
    }

    suspend fun setAptWrapEnabled(enabled: Boolean) {
        store.edit { it[aptWrapKey] = enabled }
        snapshot()
    }

    suspend fun setLastVerifiedMs(ms: Long) {
        store.edit { it[lastVerifiedMsKey] = ms }
        snapshot()
    }

    /**
     * One-shot suspend snapshot for callers that need all fields at once (e.g. the VM's
     * combined state flow). Fields are clamped on read, same as the individual flow accessors.
     */
    suspend fun snapshot(): TermuxRuntimeConfig =
        configFrom(store.data.first()).also { applyConfig(it) }

    /** 整份替换配置（备份恢复）：验证时间戳是运行时状态，保持本机现状。 */
    suspend fun restoreConfig(config: TermuxRuntimeConfig) {
        store.edit { prefs ->
            prefs[commandTimeoutKey] = TermuxDefaults.clampCommandTimeoutMs(config.commandTimeoutMs)
            prefs[turnBudgetKey] = TermuxDefaults.clampTurnBudgetMs(config.turnBudgetMs)
            prefs[verifyTimeoutKey] = TermuxDefaults.clampVerifyTimeoutMs(config.verifyTimeoutMs)
            prefs[workingDirKey] = TermuxDefaults.clampWorkingDir(config.defaultWorkingDir)
            prefs[maxStdoutKey] = TermuxDefaults.clampMaxStdout(config.maxStdoutBytes)
            prefs[maxStderrKey] = TermuxDefaults.clampMaxStderr(config.maxStderrBytes)
            prefs[aptWrapKey] = config.aptWrapEnabled
        }
        snapshot()
    }

    /**
     * Synchronous snapshot for non-suspend callers: the hydrated cache when
     * available, otherwise one blocking first read. Returning guessed
     * defaults before hydration would silently drop saved timeouts and the
     * working directory for the first tool call after process start.
     */
    fun snapshotBlocking(): TermuxRuntimeConfig =
        cachedConfig ?: kotlinx.coroutines.runBlocking { snapshot() }
}

/**
 * Immutable snapshot of all Termux preferences, used by the ViewModel to expose a single
 * combined state flow instead of seven separate ones.
 */
data class TermuxRuntimeConfig(
    val commandTimeoutMs: Long,
    val turnBudgetMs: Long,
    val verifyTimeoutMs: Long,
    val defaultWorkingDir: String,
    val maxStdoutBytes: Int,
    val maxStderrBytes: Int,
    val aptWrapEnabled: Boolean,
    val lastVerifiedMs: Long = 0L,
)
