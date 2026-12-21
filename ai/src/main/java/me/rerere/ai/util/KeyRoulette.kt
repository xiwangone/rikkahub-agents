package me.rerere.ai.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import me.rerere.common.log.AppLogger

private const val TAG = "KeyRoulette"

interface KeyRoulette {
    fun next(keys: String, providerId: String = ""): String

    companion object {
        fun default(): KeyRoulette = DefaultKeyRoulette()

        /**
         * LRU 轮询，持久化存储到 cacheDir/lru_key_roulette.json
         * 通过 providerId 区分同类型的多个 provider 实例，在 next() 调用时传入。
         * 缓存键只存 key 的 SHA-256 哈希（展开后的真值不落盘），文件内容再经
         * AES-256-GCM 整包加密（Base64(IV + 密文)）。
         */
        fun lru(context: Context): KeyRoulette = LruKeyRoulette(context)
    }
}

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex() // 空格换行和逗号

/**
 * provider 密钥「引用解析」钩子。
 *
 * provider 的 apiKey / baseUrl / 自定义头允许写成 `$$凭证名`，由上层注入的解析器
 * 替换为真实值，使密钥不必以明文散落在配置里。
 *
 * - 规范化口径与上层一致：trim、剥 `$$`、凭证名段大写（大小写不敏感），
 *   字段段（第一个 `.` 之后）原样保留。
 * - 引用未命中（条目不存在/已删/解密失败，或解析器未注入）是**配置错误**：
 *   [expand] 抛 [IllegalStateException]（消息只含引用名），绝不把 `$$名字`
 *   字面量当真值发出去。需要自行处置未命中的位置用 [expandOrNull]。
 * - 非引用字面量原样返回，行为与从前一致。
 *
 * 注意：`$$` 不是 shell 变量语法的一部分，仅在本层解析；解析结果不会写回配置。
 */
object ProviderKeyRefs {
    /** 引用前缀。 */
    const val PREFIX = "$$"

    /** 解析器：规范引用键（`名字` 或 `名字.字段`）→ 真实值；返回 null 表示未命中。 */
    @Volatile
    var resolve: ((String) -> String?)? = null

    /**
     * 展开通知：成功把 `$$引用` 换成真值时回调**凭证名**（供上层写「凭据取用」审计）。
     *
     * 约定：同步调用、**必须极轻**（只入队，不做 IO/DB）—— 它在 provider 取 key 的热路径上；
     * 未注入时零行为。未命中（名字不存在/无解析器）不回调。
     */
    @Volatile
    var onExpanded: ((String) -> Unit)? = null

    /** 规范引用键：trim、剥 `$$`、名段大写、字段段原样；无有效名时 null。 */
    internal fun normalizeRefKey(raw: String): String? {
        var text = raw.trim()
        if (text.startsWith(PREFIX)) text = text.removePrefix(PREFIX).trim()
        if (text.isEmpty()) return null
        val dot = text.indexOf('.')
        val name = (if (dot < 0) text else text.substring(0, dot)).trim().uppercase()
        if (name.isEmpty()) return null
        if (dot < 0) return name
        val field = text.substring(dot + 1).trim()
        if (field.isEmpty()) return null
        return "$name.$field"
    }

    /** 该值是否为 `$$引用`（容忍前后空格）。 */
    fun isReference(token: String): Boolean = token.trim().startsWith(PREFIX)

    /**
     * 展开单个值：字面量原样；引用命中给真值；引用未命中返回 null。
     * 空/纯空格按字面量原样返回（无口令语义由调用方决定）。
     */
    fun expandOrNull(token: String): String? {
        if (!isReference(token)) return token
        val key = normalizeRefKey(token) ?: return null
        val fn = resolve ?: return null
        val value = fn(key) ?: return null
        onExpanded?.invoke(key.substringBefore('.'))
        return value
    }

    /**
     * 展开单个值：字面量原样；引用命中给真值；引用未命中抛配置错误，
     * 不把 `$$名字` 字面量当真值使用。
     */
    fun expand(token: String): String =
        expandOrNull(token) ?: throw IllegalStateException(
            "Credential reference unresolved: ${token.trim()} " +
                "(entry missing, deleted, or undecryptable; fix the reference in Settings)",
        )

    private val embeddedRef = Regex("\\$\\$[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")

    /**
     * 展开文本中的 `$$名字` 片段（HTTP 头的 `Bearer $$名字` 形态）。
     *
     * 引用意图按形态分档，不把字面量当真值发出，也不让字面 `$$` 拖垮
     * 既有配置：
     * - 整值恰好是 `$$名字`，或空白分隔的独立 token（`Bearer $$名字`）：
     *   意图明确，未命中抛配置错误；
     * - 其余嵌入位置（`prefix-$$名字-suffix`、`ab$$cd`、cookie 片段）：
     *   命中才替换，未命中按字面量保留并记警告——自定义头的值本身就
     *   可能含 `$$` 字面量（如口令片段）。
     */
    fun expandEmbedded(raw: String, headerName: String? = null): String {
        if (!raw.contains(PREFIX)) return raw
        if (isReference(raw) && normalizeRefKey(raw) != null &&
            embeddedRef.matchEntire(raw.trim()) != null
        ) {
            return expand(raw)
        }
        return embeddedRef.replace(raw) { m ->
            val standalone = (m.range.first == 0 || raw[m.range.first - 1].isWhitespace()) &&
                (m.range.last == raw.lastIndex || raw[m.range.last + 1].isWhitespace())
            if (standalone) {
                expand(m.value)
            } else {
                val expanded = expandOrNull(m.value)
                if (expanded == null) {
                    // 只记头名与片段长度，不写片段内容：字面值可能是口令/cookie 片段。
                    AppLogger.w(
                        TAG,
                        "expandEmbedded: header ${headerName ?: "?"} keeps an unresolved " +
                            "fragment literal (length ${m.value.length})",
                    )
                    m.value
                } else {
                    expanded
                }
            }
        }
    }
}

private fun splitKey(key: String): List<String> {
    // 单个降级 token 不再拖垮整串多 key 列表：跳过它并记警告，其余可用 key 照常用。
    // 全部 token 都降级时仍抛错（fail-closed）：一个可用 key 都没有，不能静默当成“没填 key”。
    var skippedDegraded = false
    var skippedRef = false
    val tokens = key
        .split(SPLIT_KEY_REGEX)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .filter { token ->
            if (token.startsWith("enc:v1:")) {
                skippedDegraded = true
                AppLogger.w(
                    TAG,
                    "splitKey: skipping degraded API key (ciphertext could not be decrypted; original ciphertext is preserved). Please re-enter the API key in Settings.",
                )
                false
            } else {
                true
            }
        }
        // 引用展开（`$$名` → 真实值）：未命中的引用跳过并记警告，绝不把字面量当 key 发出；
        // 其余可用 key 照常用，全部未命中时抛配置错误（见下）。
        .mapNotNull { token ->
            val expanded = ProviderKeyRefs.expandOrNull(token)
            if (expanded == null) {
                skippedRef = true
                AppLogger.w(
                    TAG,
                    "splitKey: skipping unresolved credential reference $token " +
                        "(entry missing, deleted, or undecryptable). Please fix the reference in Settings.",
                )
            }
            expanded
        }
        .distinct()
    if (tokens.isEmpty() && skippedDegraded) {
        throw IllegalStateException(
            "Provider API key is in degraded state (ciphertext could not be decrypted; original ciphertext is preserved). Please re-enter the API key in Settings.",
        )
    }
    if (tokens.isEmpty() && skippedRef) {
        throw IllegalStateException(
            "Provider API key credential reference unresolved (entry missing, deleted, or undecryptable). Please fix the reference in Settings.",
        )
    }
    return tokens
}

private class DefaultKeyRoulette : KeyRoulette {
    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) {
            throw IllegalStateException("Please fill in the API Key first")
        }
        return keyList.random()
    }
}

private const val LRU_CACHE_FILE = "lru_key_roulette.json"
private const val EXPIRE_DURATION_MS = 24 * 60 * 60 * 1000L // 1 天

// 缓存文件内容：Base64(IV(12B) + AES-GCM 密文)，解密后是 JSON：
// Map<providerId, Map<sha256:<key 哈希>, lastUsedTimestamp>>。
// 内存镜像与落盘都只以哈希为键：轮询只需要判等与比新旧，不需要真值本身；
// 真值只在 next() 的返回值里短暂出现。旧版以明文 key 为键的缓存（明文 JSON
// 或已加密的旧 JSON）在载入时逐键哈希迁移，明文文件立即以密文重写清除。

// 全局文件锁，防止多个 provider 实例并发读写同一文件
private object LruFileLock

private typealias LruCache = Map<String, Map<String, Long>>

// In-memory mirror of the last known persisted state, guarded by LruFileLock. There
// can be one LruKeyRoulette instance per provider (Claude, OpenAI, Google, ...), all
// sharing the same on-disk file, so this has to be shared at file scope — not a field
// on the class — for next() calls on different instances to stay read-after-write
// consistent with each other without re-reading the file on every call.
private var memoryCache: LruCache? = null

/** 缓存键前缀：带前缀的是哈希键；无前缀的是旧版明文键，载入时迁移。 */
private const val HASHED_KEY_PREFIX = "sha256:"

/** key 的缓存键：SHA-256 哈希（判等足够，不可逆推真值）。 */
internal fun lruCacheKey(apiKey: String): String =
    HASHED_KEY_PREFIX + MessageDigest.getInstance("SHA-256")
        .digest(apiKey.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }

/** 把旧版明文键逐键哈希；已是哈希键的原样保留（不二次哈希）。 */
internal fun hashLruCacheKeys(cache: LruCache): LruCache =
    cache.mapValues { (_, perKey) ->
        perKey.entries.associate { (k, ts) ->
            (if (k.startsWith(HASHED_KEY_PREFIX)) k else lruCacheKey(k)) to ts
        }
    }

/** 仅供单测：清掉内存镜像，让下一次 next() 重新从指定 cacheDir 载入。 */
internal fun resetLruMemoryCacheForTest() {
    synchronized(LruFileLock) { memoryCache = null }
}

// 缓存文件加密参数：AES-256-GCM，密钥存 AndroidKeyStore，密文格式为 Base64(IV(12B) + 密文)。
// 密钥创建属性（用途、分组模式、填充、256 位）与仓内既有凭证加密用法一致；
// 每个调用方用独立 alias 是既有约定，本缓存用自己的 alias。
private const val LRU_KEY_ALIAS = "rikkahub_lru_key_roulette"
private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
private const val GCM_IV_SIZE = 12
private const val GCM_TAG_LENGTH = 128

// AndroidKeyStore 不可用时（例如 JVM 单测环境没有该 provider）的进程内回退密钥：
// 同为 AES-256 密钥，落盘内容同样是密文；密钥只存内存，进程结束即丢弃，
// 用它加密的缓存重启后解不开，只会丢弃轮询状态，不会回退到明文。
// 与 memoryCache 一样放在文件作用域：多个 provider 实例共用同一缓存文件，
// 必须共用同一把回退密钥，否则一个实例写的文件另一个实例解不开。
@Volatile
private var fallbackKey: SecretKey? = null

// next() used to write the LRU cache to disk synchronously on every call, blocking
// whichever thread built the request (streamText's callbackFlow body isn't always on
// Dispatchers.IO). The selection itself must stay synchronous — next() returns the
// chosen key immediately, callers need it right away — but the disk write doesn't need
// to happen before next() returns. Route it through a single-threaded executor so
// writes still land in call order (submission happens inside the synchronized block,
// i.e. in the same order calls to next() were serialized) without blocking next()
// itself on file I/O.
private val writeExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "LruKeyRoulette-writer").apply { isDaemon = true }
}

private class LruKeyRoulette(
    private val context: Context,
) : KeyRoulette {

    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) {
            throw IllegalStateException("Please fill in the API Key first")
        }

        synchronized(LruFileLock) {
            val now = System.currentTimeMillis()
            val allCache = (memoryCache ?: loadCache()).toMutableMap()

            // 取本 provider 的记录，过滤掉已过期条目和不在当前 key 列表中的条目
            // （记录键是 key 的哈希，与当前 key 逐个哈希后比对）
            val hashedKeys = keyList.associateWith { lruCacheKey(it) }
            val currentHashes = hashedKeys.values.toSet()
            val providerCache = (allCache[providerId] ?: emptyMap())
                .filter { (k, lastUsed) -> k in currentHashes && now - lastUsed < EXPIRE_DURATION_MS }
                .toMutableMap()

            // 优先选从未使用的 key，否则选最久未使用的
            val leastRecentHash = providerCache.minByOrNull { it.value }?.key
            val selected = keyList.firstOrNull { hashedKeys[it] !in providerCache }
                ?: keyList.firstOrNull { hashedKeys[it] == leastRecentHash }
                ?: keyList.first()

            providerCache[hashedKeys.getValue(selected)] = now
            allCache[providerId] = providerCache

            // 清理整个 provider 条目均已过期的记录
            allCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
            }

            memoryCache = allCache
            writeExecutor.execute { saveCache(allCache) }
            return selected
        }
    }

    private fun loadCache(): LruCache {
        try {
            val file = File(context.cacheDir, LRU_CACHE_FILE)
            if (!file.exists()) return emptyMap()
            val content = file.readText().trim()
            if (content.isEmpty()) return emptyMap()
            if (content.startsWith("{")) {
                // 旧版明文 JSON（键是明文 key）：逐键哈希迁移轮询状态，并立即以
                // 密文重写文件清除明文，不等异步写盘；解析不了也立即覆盖为空密文，
                // 不让明文文件继续躺在 cacheDir 里。
                val migrated = try {
                    hashLruCacheKeys(Json.decodeFromString<LruCache>(content))
                } catch (e: Exception) {
                    AppLogger.w(TAG, "loadCache: legacy plaintext cache is unreadable, starting empty", e)
                    emptyMap()
                }
                saveCache(migrated)
                return migrated
            }
            val plainJson = decryptCacheJson(content)
            if (plainJson == null) {
                AppLogger.w(TAG, "loadCache: failed to decrypt LRU key cache, starting empty")
                return emptyMap()
            }
            return try {
                // 已加密的旧版缓存键仍可能是明文 key：同样逐键哈希迁移，
                // 下一次 saveCache 落盘即为哈希键。
                hashLruCacheKeys(Json.decodeFromString<LruCache>(plainJson))
            } catch (e: Exception) {
                AppLogger.w(TAG, "loadCache: decrypted cache is unreadable, starting empty", e)
                emptyMap()
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "loadCache: failed to read LRU key cache, starting empty", e)
            return emptyMap()
        }
    }

    private fun saveCache(cache: LruCache) {
        try {
            // 落盘前再哈希一遍：任何路径带进来的明文键都不以明文形态进文件。
            File(context.cacheDir, LRU_CACHE_FILE)
                .writeText(encryptCacheJson(Json.encodeToString(hashLruCacheKeys(cache))))
        } catch (e: Exception) {
            AppLogger.w(TAG, "saveCache: failed to persist LRU key cache", e)
        }
    }

    /** 取 AES-256-GCM 密钥：优先用 AndroidKeyStore，不可用时回退为进程内现生成的同规格密钥。 */
    private fun getOrCreateLruKey(): SecretKey {
        runCatching { loadOrCreateKeystoreKey() }
            .onFailure { e ->
                AppLogger.w(
                    TAG,
                    "getOrCreateLruKey: AndroidKeyStore unavailable, using ephemeral in-memory key",
                    e,
                )
            }
            .getOrNull()?.let { return it }
        synchronized(LruFileLock) {
            fallbackKey?.let { return it }
            return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { fallbackKey = it }
        }
    }

    /**
     * 取 AndroidKeyStore 里的 AES 密钥，不存在则按统一属性生成；任一步失败即抛异常，
     * 由调用方回退到进程内密钥。密钥本身不落盘、不进备份。
     */
    private fun loadOrCreateKeystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(LRU_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    LRU_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    /** 把缓存 JSON 加密成 Base64(IV + 密文)；失败时抛异常，由调用方记日志。 */
    private fun encryptCacheJson(plainJson: String): String {
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateLruKey())
        val encrypted = cipher.doFinal(plainJson.encodeToByteArray())
        return Base64.getEncoder().encodeToString(cipher.iv + encrypted)
    }

    /** 解密缓存文件内容；内容不是合法密文时返回 null（不抛异常）。 */
    private fun decryptCacheJson(encoded: String): String? = runCatching {
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.size > GCM_IV_SIZE)
        val iv = bytes.copyOfRange(0, GCM_IV_SIZE)
        val encrypted = bytes.copyOfRange(GCM_IV_SIZE, bytes.size)
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateLruKey(), GCMParameterSpec(GCM_TAG_LENGTH, iv))
        cipher.doFinal(encrypted).decodeToString()
    }.getOrNull()
}
