package me.rerere.rikkahub.browser

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch

private val Context.browserDataStore by preferencesDataStore(name = "browser_prefs")

/**
 * DataStore-backed per-tool toggle store for the in-app browser. Mirrors
 * [me.rerere.rikkahub.data.telegram.TelegramBotPreferences] in shape: a single store,
 * suspend reads/writes, and an observable Flow.
 *
 * Pass 1 lays the wiring. Pass 2's tool factories will call [isToolEnabled] before
 * registering each tool — that's how the spec's "master toggle ON + per-tool toggle ON"
 * gate is enforced. Pass 1 doesn't touch tool registration.
 *
 * Defaults come from [BrowserToolDefaults.DEFAULT_ENABLED] so users get a sensible
 * read-only browser on first install: navigate, screenshot, read text — but no clicks
 * or JS until they explicitly opt in.
 *
 * 除工具开关与超时外，这里还存了地址栏的搜索引擎偏好（默认 [BrowserSearchEngine.DEFAULT]）。
 */
class BrowserPreferences(private val context: Context) {

    private val store = context.browserDataStore

    /**
     * 单一上游：store.data 只被订阅一次，其余 flow 全部从本字段派生。
     *
     * 此前 6 处 store.data + init 里 3 个 collector 各订阅一次，同一 DataStore 的
     * MutablePreferences 会被多个协程并发读；其内部是普通 HashMap，冷启动期多 collector
     * 同时启动时会在 MutablePreferences.get 抛 NPE（DefaultDispatcher worker 线程）。
     * shareIn 收成单上游后，DataStore 只被一个协程消费。
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Latest emitted preferences, for the synchronous snapshot fast path. */
    @Volatile
    private var cachedPrefs: Preferences? = null

    private val data: SharedFlow<Preferences> =
        store.data
            // 读取失败（文件损坏/磁盘满）时给空偏好：单上游一旦抛异常会终止整个 SharedFlow，
            // 所有订阅者都收不到值，比原来的各自订阅更脆弱。
            .catch { emit(emptyPreferences()) }
            .onEach { cachedPrefs = it }
            .shareIn(scope, SharingStarted.Eagerly, replay = 1)

    private fun keyFor(toolName: String) = booleanPreferencesKey("tool_$toolName")

    // --- Timeout settings (GitHub issue #4) --------------------------------------------------

    private val perToolTimeoutKey = longPreferencesKey("per_tool_timeout_ms")
    private val singleTaskTimeoutKey = longPreferencesKey("single_task_timeout_ms")
    // 必须在 init {} 之前初始化：init 里的 Dispatchers.Default 协程会立刻读 searchEngineKey
    private val searchEngineKey = stringPreferencesKey("search_engine")

    init {
        // Push the persisted (or default) timeout values into [BrowserController] — the
        // synchronous runtime source of truth read by every browser tool's withTimeoutOrNull
        // and the task-window check. BrowserPreferences is a Koin singleton constructed at
        // app start, so this collector arms the values before the first tool call and keeps
        // them in sync when the user edits them in Settings → Browser.
        scope.launch {
            perToolTimeoutFlow()
                .distinctUntilChanged()
                .onEach { BrowserController.perToolTimeoutMs = it }
                .collect {}
        }
        scope.launch {
            singleTaskTimeoutFlow()
                .distinctUntilChanged()
                .onEach { BrowserController.singleTaskTimeoutMs = it }
                .collect {}
        }
        // 搜索引擎同理：地址栏的提交回调不是挂起函数，来不及去读 DataStore，所以把当前值
        // 推给 [BrowserController.searchEngine] 这个同步可读的静态源；用户改选后自动同步。
        scope.launch {
            searchEngineFlow()
                .distinctUntilChanged()
                .onEach { BrowserController.searchEngine = it }
                .collect {}
        }
    }

    // --- 搜索引擎 ----------------------------------------------------------------------------

    /**
     * 当前搜索引擎。未写过或写入值无法识别（旧版本遗留 / 被手工改坏）时回落到
     * [BrowserSearchEngine.DEFAULT]。
     */
    fun searchEngineFlow(): Flow<BrowserSearchEngine> = data.map { prefs ->
        BrowserSearchEngine.fromId(prefs[searchEngineKey])
    }

    /** 持久化用户选择的搜索引擎（只存 [BrowserSearchEngine.id]）。 */
    suspend fun setSearchEngine(engine: BrowserSearchEngine) {
        store.edit { it[searchEngineKey] = engine.id }
    }

    /** Per-tool timeout (ms). Missing-key safe; always clamped into the supported range. */
    fun perToolTimeoutFlow(): Flow<Long> = data.map { prefs ->
        BrowserToolDefaults.clampPerToolTimeoutMs(
            prefs[perToolTimeoutKey] ?: BrowserToolDefaults.DEFAULT_PER_TOOL_TIMEOUT_MS
        )
    }

    /** Single-task timeout (ms). Missing-key safe; always clamped into the supported range. */
    fun singleTaskTimeoutFlow(): Flow<Long> = data.map { prefs ->
        BrowserToolDefaults.clampSingleTaskTimeoutMs(
            prefs[singleTaskTimeoutKey] ?: BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
        )
    }

    /** Persist the per-tool timeout. Input is clamped before write so the store never holds
     *  an out-of-range value. */
    suspend fun setPerToolTimeoutMs(ms: Long) {
        store.edit { it[perToolTimeoutKey] = BrowserToolDefaults.clampPerToolTimeoutMs(ms) }
    }

    /** Persist the single-task timeout. Input is clamped before write. */
    suspend fun setSingleTaskTimeoutMs(ms: Long) {
        store.edit { it[singleTaskTimeoutKey] = BrowserToolDefaults.clampSingleTaskTimeoutMs(ms) }
    }

    /**
     * Reads the current toggle state for [toolName], falling back to
     * [BrowserToolDefaults.DEFAULT_ENABLED] when no value has been written yet.
     */
    suspend fun isToolEnabled(toolName: String): Boolean {
        val prefs = data.first()
        return prefs[keyFor(toolName)] ?: BrowserToolDefaults.DEFAULT_ENABLED[toolName] ?: false
    }

    suspend fun setToolEnabled(toolName: String, enabled: Boolean) {
        store.edit { it[keyFor(toolName)] = enabled }
        // Refresh the synchronous cache before returning, so a tool call made
        // right after toggling never registers against the pre-toggle map.
        cachedPrefs = data.first()
    }

    /**
     * Observe the full enabled-map. Emits one entry per tool in [BrowserToolDefaults.ALL_TOOLS],
     * pre-merged with defaults so callers don't have to do the same fallback dance.
     */
    fun observeAll(): Flow<Map<String, Boolean>> = data.map { prefs ->
        BrowserToolDefaults.ALL_TOOLS.associateWith { tool ->
            prefs[keyFor(tool)] ?: (BrowserToolDefaults.DEFAULT_ENABLED[tool] ?: false)
        }
    }

    /**
     * One-shot read of the full enabled-map. Useful for Pass 2's tool registration block
     * which runs synchronously during LocalTools.getTools() construction.
     */
    suspend fun snapshot(): Map<String, Boolean> {
        val prefs: Preferences = data.first()
        return BrowserToolDefaults.ALL_TOOLS.associateWith { tool ->
            prefs[keyFor(tool)] ?: (BrowserToolDefaults.DEFAULT_ENABLED[tool] ?: false)
        }
    }

    /**
     * Blocking variant of [snapshot] for callers that aren't already in a coroutine.
     * Used by [me.rerere.rikkahub.data.ai.tools.LocalTools.getTools] which is non-suspend
     * (called from ChatService / CronJobWorker / etc — all already on background dispatchers).
     *
     * Steady state reads the eagerly warmed [cachedPrefs] snapshot without blocking.
     * Before the first emission lands, fall back to one blocking read instead of
     * guessing defaults: a tool the user disabled must not reappear for one turn
     * just because registration raced the first DataStore decode. Callers are on
     * background dispatchers, so that one-time wait cannot stall the UI.
     */
    fun snapshotBlocking(): Map<String, Boolean> {
        val prefs = cachedPrefs
            ?: return kotlinx.coroutines.runBlocking { snapshot() }
        return BrowserToolDefaults.ALL_TOOLS.associateWith { tool ->
            prefs[keyFor(tool)] ?: (BrowserToolDefaults.DEFAULT_ENABLED[tool] ?: false)
        }
    }

    /** 全部浏览器配置快照（备份导出）：工具开关、双超时与搜索引擎。 */
    suspend fun snapshotConfig(): BrowserConfigSnapshot {
        val prefs = data.first()
        return BrowserConfigSnapshot(
            toolEnabled = BrowserToolDefaults.ALL_TOOLS.associateWith { tool ->
                prefs[keyFor(tool)] ?: (BrowserToolDefaults.DEFAULT_ENABLED[tool] ?: false)
            },
            perToolTimeoutMs = BrowserToolDefaults.clampPerToolTimeoutMs(
                prefs[perToolTimeoutKey] ?: BrowserToolDefaults.DEFAULT_PER_TOOL_TIMEOUT_MS
            ),
            singleTaskTimeoutMs = BrowserToolDefaults.clampSingleTaskTimeoutMs(
                prefs[singleTaskTimeoutKey] ?: BrowserToolDefaults.DEFAULT_SINGLE_TASK_TIMEOUT_MS
            ),
            searchEngineId = BrowserSearchEngine.fromId(prefs[searchEngineKey]).id,
        )
    }

    /** 整份替换浏览器配置（备份恢复）：未知工具名忽略，缺失工具回落默认开关。 */
    suspend fun restoreConfig(config: BrowserConfigSnapshot) {
        store.edit { prefs ->
            BrowserToolDefaults.ALL_TOOLS.forEach { tool ->
                prefs[keyFor(tool)] =
                    config.toolEnabled[tool] ?: (BrowserToolDefaults.DEFAULT_ENABLED[tool] ?: false)
            }
            prefs[perToolTimeoutKey] = BrowserToolDefaults.clampPerToolTimeoutMs(config.perToolTimeoutMs)
            prefs[singleTaskTimeoutKey] =
                BrowserToolDefaults.clampSingleTaskTimeoutMs(config.singleTaskTimeoutMs)
            prefs[searchEngineKey] = BrowserSearchEngine.fromId(config.searchEngineId).id
        }
    }
}

/** 浏览器配置快照：工具开关表、双超时（毫秒）与搜索引擎标识。 */
data class BrowserConfigSnapshot(
    val toolEnabled: Map<String, Boolean>,
    val perToolTimeoutMs: Long,
    val singleTaskTimeoutMs: Long,
    val searchEngineId: String,
)
