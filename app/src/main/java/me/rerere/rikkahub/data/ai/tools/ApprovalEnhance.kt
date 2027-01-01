package me.rerere.rikkahub.data.ai.tools

import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 会话级授权的目标域提取：远程 / 多工作区工具把目标（主机名、工作区标签等）
 * 拼进授权 key，同一目标点一次管全程，跨目标串台时重新弹卡确认。
 * 非远程工具返回 null，授权粒度保持 (conversationId, toolName) 不变。
 */
object ApprovalTarget {

    private val targetScopedPrefixes = listOf("workspace_", "ssh_", "sftp_", "acp_", "manage_provider")

    // 按优先级取第一个非空字段：稳定 id 优先于可改名。
    private val targetFields = listOf(
        "workspace_id", "workspace", "host_id", "host_name", "host",
        "provider_id", "provider", "name", "server", "profile",
    )

    fun extract(toolName: String, inputJson: String?): String? {
        if (targetScopedPrefixes.none { toolName.startsWith(it) }) return null
        if (inputJson.isNullOrBlank()) return null
        val obj = runCatching { Json.parseToJsonElement(inputJson) as? JsonObject }.getOrNull()
            ?: return null
        for (field in targetFields) {
            val value = (obj[field] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (value.isNotEmpty()) return sanitize(value)
        }
        return null
    }

    /** key 分隔符是 "::"，目标里的冒号换掉，避免与工具名段混淆；长度封顶防 key 膨胀。 */
    fun sanitize(raw: String): String = raw.replace(':', '_').take(80)
}

/**
 * 外部网页污染轻标记：本会话抓过外部网页内容后打标并递增单调序号，顶栏可见。
 * 只对 NO_ALWAYS_ALLOW 高敏工具使污染前的会话放行失效（再确认一次即可继续会话放行），
 * 常规工具不受影响、不增弹窗。进程内内存态，会话结束 / 进程重启自然清零。
 */
object ExternalWebTaint {

    val webTools: Set<String> = setOf("search_web", "scrape_web", "web_fetch") +
        (me.rerere.rikkahub.browser.BrowserToolDefaults.ALL_TOOLS -
            me.rerere.rikkahub.browser.BrowserToolDefaults.DONE)

    private val seq = java.util.concurrent.atomic.AtomicLong(0L)
    private val taintedAtSeq = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val _flow = MutableStateFlow<Set<String>>(emptySet())
    val flow: StateFlow<Set<String>> = _flow.asStateFlow()

    /** 单调序号：供会话授权与污染标记比较先后顺序，不依赖系统时钟。 */
    fun nextSeq(): Long = seq.incrementAndGet()

    fun markIfWebTool(conversationId: Uuid, toolName: String) {
        if (toolName !in webTools) return
        taintedAtSeq[conversationId.toString()] = nextSeq()
        _flow.value = taintedAtSeq.keys.toSet()
    }

    fun isTainted(conversationId: Uuid): Boolean =
        taintedAtSeq.containsKey(conversationId.toString())

    fun taintedSeq(conversationId: Uuid): Long? =
        taintedAtSeq[conversationId.toString()]

    fun clearChat(conversationId: Uuid) {
        if (taintedAtSeq.remove(conversationId.toString()) != null) {
            _flow.value = taintedAtSeq.keys.toSet()
        }
    }

    fun clearAll() {
        taintedAtSeq.clear()
        _flow.value = emptySet()
    }
}

/**
 * 配置变更轻快照撤销：写入前存一份旧值恢复动作，保留最近 [MAX_ENTRIES] 步。
 * 内存态不落盘——快照可能含配置对象引用，进程重启即失效，避免敏感配置多一份持久副本。
 * 顶栏已放行清单弹窗里列出，点撤销即恢复并移除该条。
 */
object ConfigUndoStore {

    const val MAX_ENTRIES = 10

    data class Entry(
        val id: Long,
        val label: String,
        val createdAtMs: Long,
        val undo: suspend () -> Unit,
    )

    private val lock = Any()
    private var nextId = 1L
    private val entries = ArrayDeque<Entry>()

    private val _flow = MutableStateFlow<List<Entry>>(emptyList())
    val flow: StateFlow<List<Entry>> = _flow.asStateFlow()

    fun record(label: String, undo: suspend () -> Unit): Entry {
        val entry: Entry
        synchronized(lock) {
            entry = Entry(nextId++, label, System.currentTimeMillis(), undo)
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
            _flow.value = entries.toList().asReversed()
        }
        return entry
    }

    /** 执行撤销并移除条目；条目不存在返回 false。撤销动作抛错时条目保留，可重试。 */
    suspend fun undo(id: Long): Boolean {
        val entry = synchronized(lock) { entries.firstOrNull { it.id == id } } ?: return false
        entry.undo()
        synchronized(lock) {
            entries.remove(entry)
            _flow.value = entries.toList().asReversed()
        }
        return true
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            _flow.value = emptyList()
        }
    }
}
