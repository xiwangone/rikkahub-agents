package me.rerere.rikkahub.data.vault

import androidx.annotation.VisibleForTesting
import me.rerere.ai.util.ProviderKeyRefs
import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import me.rerere.rikkahub.data.log.AppLog
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 把凭证库接入 provider 的密钥引用（`$$凭证名`）。
 *
 * 背景：provider 的 apiKey 此前只能明文写在配置里；本类让它可以写成 `$$名字`，
 * 由 [ProviderKeyRefs] 在取用时替换为库内真值——**AI 与配置文件都不再持有明文**。
 *
 * 设计要点：
 * - **全量缓存 name → 明文**：与 `SecretMasker` 的规则缓存同源同量级（后者本就已把
 *   全库值解密进内存做脱敏），因此**不新增暴露面**，换来 `resolve` 可以同步返回
 *   （provider 取 key 的调用点是同步的）。
 * - **惰性生效**：只有真的写了 `$$引用` 才会用到缓存；不写引用时行为与从前一致。
 * - **同一份缓存也带字段键 `名字.字段`**（值 = 该条目的明文元数据，规则见
 *   [CredentialMeta.resolveField]）：这条同步路径覆盖了 provider 密钥轮询、MCP 出站头、
 *   S3 / WebDAV / Telegram 代理 / Web 服务口令等取值点，字段引用只有进缓存才能在这些位置通用；
 *   顺带让引用位 UI 的"引用已失效"判定（`SecretRefField.canResolve`）无需改动就认得字段引用。
 * - 刷新时机：App 启动、凭证变更（保存/删除/导入）、回填之后。
 */
/**
 * 注：本对象聚合「引用缓存的建 / 查 / 清 / 失效」这一组按职责不可再分的操作，
 * 函数数已超 detekt 默认阈值（处置与仓内 ToolErrors / ToolUsageTracker / WebDavSync 一致）。
 */
@Suppress("TooManyFunctions")
object VaultProviderKeyRefs {

    /** 引用前缀：与 provider 密钥解析层一致。 */
    const val PREFIX = "\$\$"

    @Volatile
    private var cache: Map<String, String> = emptyMap()

    /**
     * Blocking expiry (epoch ms) per cache key, for secret fields whose entry
     * enables `expiry_block`. Checked on every lookup so a field that expires
     * while the process runs stops resolving, matching the async resolver.
     */
    @Volatile
    private var cacheExpiries: Map<String, Long> = emptyMap()

    private val _revision = MutableStateFlow(0L)
    /** Changes whenever the in-memory credential cache is refreshed, updated, or pruned. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun signalCacheChanged() {
        _revision.update { it + 1L }
    }

    /**
     * provider 取用命中的引用名（只入队，不落库）。
     *
     * provider 取 key 是同步热路径 → 这里只记录名字；真正的审计写在生成链路
     * （`ProviderKeyAudit.flush`），因为只有那里知道归属（会话/模型/助手）且有 suspend 写库能力。
     */
    private val expandedHits = ConcurrentLinkedQueue<String>()

    /** 是否已注入（便于诊断）。 */
    @Volatile
    var installed: Boolean = false
        private set

    /**
     * 刷新缓存并注入钩子。
     *
     * @return 缓存的**主值**条目数（0 表示库为空或全部解密失败；不含 `名字.字段` 的字段键）。
     */
    suspend fun refresh(repository: CredentialVaultRepository): Int {
        val entries = repository.getAll()
        val map = buildCache(entries) { repository.decryptStoredValue(it) }
        cache = map
        cacheExpiries = buildCacheExpiries(entries) { repository.decryptStoredValue(it) }
        signalCacheChanged()
        // 每次刷新都重新注入：避免进程早期（缓存为空）时留下"解析不到"的印象
        installHooks()
        return map.keys.count { !it.contains('.') }
    }

    /** 装配两个钩子：解析器 + 展开通知（后者只入队，供生成链路写审计）。 */
    private fun installHooks() {
        ProviderKeyRefs.resolve = { name -> lookup(name) }
        ProviderKeyRefs.onExpanded = { name -> recordExpanded(name) }
        installed = true
    }

    /** 展开回调体（同步、轻量）：同轮去重 + 上限保护，避免高频轮询把审计表刷满。（internal 以便单测） */
    internal fun recordExpanded(name: String) {
        if (expandedHits.size >= MAX_HITS_PER_REQUEST) return
        if (!expandedHits.contains(name)) expandedHits.add(name)
    }

    /** 取走并清空本次请求期间命中的引用名（由审计写入点调用）。 */
    internal fun drainExpanded(): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val next = expandedHits.poll() ?: break
            out.add(next)
        }
        return out
    }

    /** 清零点：丢弃遗留命中，保证归属不串到下一次请求（异常/取消路径可能留下残留）。 */
    internal fun resetExpanded() {
        expandedHits.clear()
    }

    /** 缓存查找：规范键优先，历史原样键兜底（带点/小写旧名）。 */
    private fun lookup(rawRef: String): String? {
        val key = normalizeVaultRefKey(rawRef) ?: return null
        val now = System.currentTimeMillis()
        fun live(candidate: String): String? {
            val expiresAt = cacheExpiries[candidate]
            if (expiresAt != null && now >= expiresAt) return null
            return cache[candidate]
        }
        return live(key) ?: live(rawRef.trim().removePrefix(PREFIX).trim())
    }

    /**
     * 「字面量或引用」的严格解析结果：空、字面量、引用命中、引用未命中四态分开，
     * 调用方据此区分「没配口令」与「配了引用但解析不到」——后者必须拒绝，
     * 绝不能把 `$$名字` 字面量当真值使用，也不能退化成无口令放行。
     */
    sealed interface Resolution {
        /** 未配置（空/纯空格）：保持各消费点既有的无口令语义。 */
        data object Empty : Resolution

        /** 非引用字面量，原样使用。 */
        data class Literal(val value: String) : Resolution

        /** 引用命中，[value] 为库内真值，[ref] 为规范引用键。 */
        data class Resolved(val value: String, val ref: String) : Resolution

        /** 非空引用未命中（条目不存在/已删/解密失败/引用名为空）：配置错误。 */
        data class Unresolved(val ref: String) : Resolution
    }

    /** 严格解析「字面量或 `$$引用`」：trim 后以 `$$` 开头才算引用，其余为字面量。 */
    fun resolveStrict(raw: String): Resolution {
        val text = raw.trim()
        if (text.isEmpty()) return Resolution.Empty
        if (!text.startsWith(PREFIX)) return Resolution.Literal(raw)
        val key = normalizeVaultRefKey(text)
            ?: return Resolution.Unresolved(text.removePrefix(PREFIX).trim())
        val value = lookup(text)
        return if (value != null) Resolution.Resolved(value, key) else Resolution.Unresolved(key)
    }

    /**
     * 严格解析「只存引用」的字段：裸名与 `$$名` 都认（存量兼容），大小写不敏感。
     * 空 → [Resolution.Empty]；非空未命中 → [Resolution.Unresolved]，不退化为无口令。
     */
    fun resolveReferenceOnly(raw: String): Resolution {
        val text = raw.trim()
        if (text.isEmpty()) return Resolution.Empty
        val key = normalizeVaultRefKey(text)
            ?: return Resolution.Unresolved(text.removePrefix(PREFIX).trim())
        val value = lookup(text)
        return if (value != null) Resolution.Resolved(value, key) else Resolution.Unresolved(key)
    }

    /**
     * 解析为真值，未命中抛配置错误（消息只含引用名，不含任何值）。
     * 空 → 空串（保持无口令语义）；字面量原样；引用命中给真值。
     */
    fun resolveOrThrow(raw: String, what: String): String = when (val r = resolveStrict(raw)) {
        Resolution.Empty -> ""
        is Resolution.Literal -> r.value
        is Resolution.Resolved -> r.value
        is Resolution.Unresolved -> throw IllegalStateException(
            "$what credential reference unresolved: $$${r.ref} " +
                "(entry missing, deleted, or undecryptable; fix the reference in Settings)",
        )
    }

    /**
     * 解析配置里的值：形如 `$$名字`（或 `$$名字.字段`）时替换为库内真值。
     *
     * 非引用原样返回；引用未命中返回空串——绝不把 `$$名字` 字面量当真值发出。
     * 需要区分「未配置」与「引用失效」的消费点用 [resolveStrict] / [resolveOrThrow]。
     * 同步实现：只读内存缓存，可在任意取值处直接调用。
     */
    fun resolveValue(raw: String): String = when (val r = resolveStrict(raw)) {
        Resolution.Empty -> raw
        is Resolution.Literal -> r.value
        is Resolution.Resolved -> r.value
        is Resolution.Unresolved -> ""
    }

    private val embeddedRef = Regex("\\$\\$[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

    /**
     * 解析文本中**任意位置**的 `$$名字` 片段：整值引用与“前缀 + 引用”两种形态都适用。
     *
     * 与 [resolveValue] 的分工：后者要求整串就是引用，而 HTTP 头这类值是拼接形态
     * （如 `Authorization: Bearer $$名字`），必须按片段替换。未命中的片段替换为空串并记
     * 警告日志（只记引用名）：字面量发出去只会换来难排查的鉴权失败，还会把引用名
     * 暴露给对端。名字段大小写不敏感，字段段原样。
     */
    fun resolveEmbedded(raw: String): String {
        if (!raw.contains(PREFIX)) return raw
        return embeddedRef.replace(raw) { m ->
            val value = lookup(m.value)
            if (value == null) {
                AppLog.w("VaultProviderKeyRefs", "embedded credential reference unresolved: ${m.value}")
                ""
            } else {
                value
            }
        }
    }

    /** 仅供单测注入缓存；生产路径只走 [refresh] / [updateOne]。 */
    @VisibleForTesting
    internal fun replaceCacheForTest(map: Map<String, String>) {
        cache = map
        cacheExpiries = emptyMap()
    }

    /** Test injection including blocking expiries per key. */
    @VisibleForTesting
    internal fun replaceCacheForTest(map: Map<String, String>, expiries: Map<String, Long>) {
        cache = map
        cacheExpiries = expiries
    }

    /**
     * 解析引用但**不降级**：字面量返回原值，空返回空串，引用未命中返回 null。
     *
     * 「要么用真值、要么明确失败」的位置用本函数或 [resolveStrict]；
     * 引用名大小写不敏感、前后空格容忍，`$$` 后无名同样按未命中处理。
     */
    fun resolveOrNull(raw: String): String? = when (val r = resolveStrict(raw)) {
        Resolution.Empty -> ""
        is Resolution.Literal -> r.value
        is Resolution.Resolved -> r.value
        is Resolution.Unresolved -> null
    }

    /**
     * 增量更新单条（保存后调用）。
     *
     * 相比全量刷新，避免「改一条就解密整库」的无谓消耗；条目不存在或解密失败时按删除处理。
     * 删除/替换都按**整个条目**算：`名字` 与它所有 `名字.字段` 一起清，否则元数据改空后
     * 旧字段值会留在缓存里继续被引用到。
     */
    suspend fun updateOne(repository: CredentialVaultRepository, name: String) {
        val entry = repository.getByName(name)
        if (entry == null) {
            cache = withoutEntry(cache, name)
            cacheExpiries = withoutEntry(cacheExpiries, name)
            signalCacheChanged()
            return
        }
        val fresh = buildCache(listOf(entry)) { repository.decryptStoredValue(it) }
        val freshExpiries = buildCacheExpiries(listOf(entry)) { repository.decryptStoredValue(it) }
        val others = withoutEntry(cache, name)
        // 整名优先：本条目自己的键之外，不覆盖别的名占用的键（历史带点名字场景）
        cache = others + fresh.filterKeys { it !in others }
        cacheExpiries = withoutEntry(cacheExpiries, name) +
            freshExpiries.filterKeys { it !in others }
        signalCacheChanged()
        installHooks()
    }

    /** 增量删除单条（删除后调用）。 */
    fun removeOne(name: String) {
        cache = withoutEntry(cache, name)
        cacheExpiries = withoutEntry(cacheExpiries, name)
        signalCacheChanged()
    }

    /**
     * 清空全部引用缓存（清空凭证库后调用）。
     *
     * 缓存是全量 name→明文：不清掉，已删凭证的 `$$引用` 会继续解析出明文，
     * `canResolve` 也继续报 true，直到重启或下次保存/导入。钩子本身不用动，
     * 指向空缓存后未命中按解析失败处理（空串/null/配置错误），不发字面量。
     */
    fun clear() {
        cache = emptyMap()
        cacheExpiries = emptyMap()
        signalCacheChanged()
    }

    /** 当前是否能解析某个引用（裸名/`$$名`/`名字.字段` 均可，大小写不敏感；只回答存在性）。 */
    fun canResolve(name: String): Boolean = lookup(name) != null

    /**
     * 建缓存：主值键 `名字` + 字段键 `名字.字段`。
     *
     * 两轮放入有先后：**主值先、字段后且只补空位**。凭证名受 `NAME_REGEX` 约束永不含 `.`，
     * 两类键在合规库里不可能相撞；仍按 putIfAbsent 兜住历史带点名字 ——
     * 与解析层「整名优先」是同一条规则的两处落点。
     *
     * 抽成纯函数（entries + 解密函数入参）是为了能在单测里直接比对建键结果：
     * 本对象绑 Room/DataStore，测试环境构造不出来。
     */
    internal fun buildCache(
        entries: List<VaultCredentialEntity>,
        decrypt: (VaultCredentialEntity) -> String?,
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        // 回收站条目不进引用缓存（删除即解析不到）；带单条生物识别锁的条目也不进：
        // 同步缓存路径弹不了验证窗，锁的语义只能是「不经验证不可用」，不能静默放行。
        val usable = entries.filter {
            !isVaultEntryTrashed(it.metaJson) && !isVaultEntryBiometricLocked(it.metaJson)
        }
        usable.forEach { entry ->
            decrypt(entry)?.let { stored ->
                val value = VaultMultiValue.mainOf(stored) ?: return@let
                // 规范键（名段大写）为主，历史原样名保留兜底，两键同值。
                normalizeVaultRefKey(entry.name)?.let { map[it] = value }
                map.putIfAbsent(entry.name, value)
            }
        }
        usable.forEach { entry ->
            val base = normalizeVaultRefKey(entry.name) ?: entry.name
            CredentialMeta.referenceableFields(entry.metaJson).forEach { (field, value) ->
                map.putIfAbsent("$base.$field", value)
                if (base != entry.name) map.putIfAbsent("${entry.name}.$field", value)
            }
            // Secret fields fill only vacant keys (plaintext meta wins, same
            // order as the resolver). Biometric-locked fields stay out: this
            // synchronous cache cannot prompt, so locked means unavailable.
            decrypt(entry)?.let { stored ->
                putSecretFieldKeys(map, base, entry.name, stored, entry)
            }
        }
        return map
    }

    /**
     * Blocking expiries for secret-field keys: only fields with an expiry on
     * an entry that enables `expiry_block` (reminder-only entries stay live,
     * matching [CredentialResolver.secretFieldResolution]).
     */
    internal fun buildCacheExpiries(
        entries: List<VaultCredentialEntity>,
        decrypt: (VaultCredentialEntity) -> String?,
    ): Map<String, Long> {
        val map = LinkedHashMap<String, Long>()
        entries
            .filter {
                !isVaultEntryTrashed(it.metaJson) && !isVaultEntryBiometricLocked(it.metaJson) &&
                    CredentialMeta.decode(it.metaJson)["expiry_block"] == "true"
            }
            .forEach { entry ->
                val base = normalizeVaultRefKey(entry.name) ?: entry.name
                decrypt(entry)?.let { stored ->
                    putExpiryKeys(map, base, entry, stored)
                }
            }
        return map
    }

    private fun putExpiryKeys(
        map: MutableMap<String, Long>,
        base: String,
        entry: VaultCredentialEntity,
        stored: String,
    ) {
        CredentialResolver.secretFieldsOf(entry, stored)
            .filter { !it.biometric }
            .forEach { field ->
                val expiresAtMs = field.expiresAtMs ?: return@forEach
                map.putIfAbsent("$base.${field.name}", expiresAtMs)
                if (base != entry.name) {
                    map.putIfAbsent("${entry.name}.${field.name}", expiresAtMs)
                }
            }
    }

    private fun putSecretFieldKeys(
        map: MutableMap<String, String>,
        base: String,
        entryName: String,
        stored: String,
        entry: VaultCredentialEntity,
    ) {
        CredentialResolver.secretFieldsOf(entry, stored)
            .filter { !it.biometric }
            .forEach { field ->
                map.putIfAbsent("$base.${field.name}", field.value)
                if (base != entryName) {
                    map.putIfAbsent("$entryName.${field.name}", field.value)
                }
            }
    }

    /** 摘掉某条目的全部键（主值 + 它的所有字段；规范名与历史原样名都摘）。 */
    private fun <V> withoutEntry(map: Map<String, V>, name: String): Map<String, V> {
        val normalized = normalizeVaultRefKey(name)
        return map.filterKeys { key ->
            key != name && !key.startsWith("$name.") &&
                (normalized == null || (key != normalized && !key.startsWith("$normalized.")))
        }
    }

    /** 单次请求最多记这么多条命中（超出丢弃）。（internal 以便单测） */
    internal const val MAX_HITS_PER_REQUEST = 16
}
