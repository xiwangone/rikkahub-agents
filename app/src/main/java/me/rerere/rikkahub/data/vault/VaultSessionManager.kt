package me.rerere.rikkahub.data.vault

import android.content.Context
import android.util.Base64
import androidx.annotation.VisibleForTesting
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import me.rerere.rikkahub.data.log.AppLog

private val Context.vaultSessionStore by preferencesDataStore(name = "vault_session")

/** 默认作用域：可解密凭据（顶层常量，data class 默认值需在 companion 前可解析） */
private val DEFAULT_SCOPES: List<String> = listOf("decrypt")

/** 多会话信息（UI 展示用） */
@Serializable
data class VaultSessionInfo(
    val id: String,
    val label: String,
    val ttlMs: Long,
    val createdAt: Long,
    val lastUsedAt: Long,
    val scopes: List<String> = DEFAULT_SCOPES,
    /** 名字级收敛：非空时该会话只能访问这些凭证（空 = 不限制，保持既有行为）。 */
    val allowedNames: List<String> = emptyList(),
) {
    /** 剩余有效毫秒（当场有效 = Long.MAX_VALUE） */
    fun remainingMs(now: Long = System.currentTimeMillis()): Long =
        if (ttlMs == Long.MAX_VALUE) Long.MAX_VALUE else (createdAt + ttlMs - now).coerceAtLeast(0)
}

@Serializable
private data class VaultSessionRecord(
    val id: String,
    val label: String,
    val ttlMs: Long,
    val createdAt: Long,
    val lastUsedAt: Long,
    val scopes: List<String> = DEFAULT_SCOPES,
    /** 名字级收敛：非空时只能访问这些凭证（空 = 不限制）。 */
    val allowedNames: List<String> = emptyList(),
)

/** 会话是否具备某作用域（all 为通配；存储与查询都按小写比对）。 */
private fun VaultSessionRecord.hasScope(requiredScope: String): Boolean {
    val wanted = requiredScope.trim().lowercase()
    return scopes.any { it.trim().lowercase() == wanted || it.trim().lowercase() == "all" }
}

/**
 * Vault 解锁会话管理器（多会话版）。
 *
 * 安全模型（连接管理中枢 v2 阶段 1）：
 * - 指纹 gate 本地访问（App 内查看/签发 token）
 * - 多会话：每个会话独立 token（id.expiry.HMAC），独立过期，可单独撤销
 * - 主密钥 master_secret 一次性生成存 DataStore，不出设备
 * - 兼容旧单会话（旧 secret 字段保留校验，迁移期）
 */
class VaultSessionManager(private val context: Context) {

    private object Keys {
        /** 主密钥（一次性生成，多会话签名用） */
        val MASTER_SECRET = stringPreferencesKey("master_secret")
        /** 会话列表 JSON */
        val SESSIONS = stringPreferencesKey("sessions")

        /**
         * 隔离槽：上一次解析失败的会话列表原始 JSON（写时损坏导致）。
         * 只保留最近一份，供诊断；正常写入永不碰它，[VaultSessionManager.revoke] 的
         * 整库清理会连它一起清掉。
         */
        val SESSIONS_CORRUPT = stringPreferencesKey("sessions_corrupt")

        // ---- 旧单会话字段（兼容迁移）----
        val SECRET = stringPreferencesKey("secret")
        val CREATED_AT = longPreferencesKey("created_at")
        val SESSION_MODE = booleanPreferencesKey("session_mode")
    }

    companion object {
        const val TTL_MS = 30L * 60 * 1000
        const val TTL_7D_MS = 7L * 24 * 60 * 60 * 1000
        const val TTL_30D_MS = 30L * 24 * 60 * 60 * 1000
        const val TTL_SESSION_MS = Long.MAX_VALUE // 当场有效
        const val DEFAULT_LABEL = "Default"

        /** 作用域常量 */
        const val SCOPE_DECRYPT = "decrypt"
        const val SCOPE_SESSION = "session"

        /** 会话数硬上限（防短时大量签发膨胀 SESSIONS JSON，超出丢最旧） */
        const val MAX_SESSIONS = 50

        private val json = Json { ignoreUnknownKeys = true }
    }

    // ---------- 多会话核心 ----------

    /**
     * 签发新会话 token。
     * [label] 会话用途标识；[ttlMs] 有效期（TTL_SESSION_MS=当场有效）。
     * 返回完整 token（id.expiry.HMAC）。
     */
    suspend fun issueSessionToken(
        label: String = DEFAULT_LABEL,
        ttlMs: Long = TTL_MS,
        /** 非空时该会话只能访问这些凭证（空 = 不限制）。 */
        allowedNames: List<String> = emptyList(),
        /** 会话作用域；默认可解密。显式传空集合 = 不授予任何作用域（不回退默认）。 */
        scopes: List<String> = DEFAULT_SCOPES,
    ): String {
        val master = ensureMasterSecret()
        val id = randomId()
        val now = System.currentTimeMillis()
        val record = VaultSessionRecord(
            id = id, label = label, ttlMs = ttlMs, createdAt = now, lastUsedAt = now,
            scopes = scopes.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct(),
            allowedNames = allowedNames.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )
        updateSessions(recoverFromCorruption = true) { current ->
            (current + record).let { all ->
                if (all.size > MAX_SESSIONS) all.drop(all.size - MAX_SESSIONS) else all
            }
        }
        val expiry = if (ttlMs == Long.MAX_VALUE) Long.MAX_VALUE else now + ttlMs
        return signToken(master, id, expiry)
    }

    /**
     * 校验 token 是否有效（多会话）。
     *
     * @param requiredScope 指定后还需会话拥有该作用域
     * @param requiredName 指定后需会话允许访问该凭证（会话未设名字集合 = 不限制）
     */
    suspend fun verifyToken(
        token: String,
        requiredScope: String? = null,
        requiredName: String? = null,
    ): Boolean {
        val master = context.vaultSessionStore.data.first()[Keys.MASTER_SECRET] ?: return legacyVerify(token)
        val parts = token.split(".")
        if (parts.size != 3) return legacyVerify(token)
        val id = parts[0]
        val expiry = parts[1].toLongOrNull() ?: return false
        if (System.currentTimeMillis() > expiry) return false
        val expected = signToken(master, id, expiry)
        if (!constantTimeEquals(expected, token)) return false
        // 会话必须仍存在（撤销后立即失效）
        val sessions = readSessions()
        val rec = sessions.find { it.id == id } ?: return false
        // 作用域校验
        if (requiredScope != null && !rec.hasScope(requiredScope)) return false
        // 名字级收敛（会话设了集合才生效；空集合 = 不限制，保持既有行为）
        if (requiredName != null && rec.allowedNames.isNotEmpty() && requiredName !in rec.allowedNames) {
            return false
        }
        // 更新 lastUsedAt（审计）
        if (System.currentTimeMillis() - rec.lastUsedAt > 60_000) {
            updateSessions { list ->
                list.map { if (it.id == id) it.copy(lastUsedAt = System.currentTimeMillis()) else it }
            }
        }
        return true
    }

    /**
     * 是否有未过期且具备 [requiredScope] 的授权会话（ttlMs=MAX 视为永久有效）。
     *
     * @param requiredName 指定后只统计允许访问该凭证的会话：会话的 [VaultSessionRecord.allowedNames]
     *   非空且不含该名字时不计入；空集合 = 不限制。「一直有效」
     *   （ttlMs=Long.MAX_VALUE）的会话同样受名字与作用域过滤——过期、名字、作用域是
     *   独立维度，永不过期不等于可访问全部凭证。
     *
     * 不传 [requiredName] 只表示「存在某种解密授权」，是进入逐条按名过滤前的初步门，
     * **不能**单独放行整库级操作（整库导入、生成新条目等）：那类操作必须用
     * [hasUnrestrictedAuthorization]，否则限名会话能借初步门做整库的事。
     * 作用域不含 decrypt/all 的会话（如只签发了 session 作用域）对任何名字都不计入。
     */
    suspend fun hasActiveAuthorization(
        requiredName: String? = null,
        now: Long = System.currentTimeMillis(),
        requiredScope: String = SCOPE_DECRYPT,
    ): Boolean =
        readSessions().any { rec ->
            rec.isValidAt(now) && rec.hasScope(requiredScope) &&
                (requiredName == null || rec.allowedNames.isEmpty() || requiredName in rec.allowedNames)
        }

    /**
     * 是否有未过期、具备 [requiredScope] 且**不限名字**的会话。
     * 整库级操作（导入覆盖任意条目、生成新条目）只能由这类会话放行；
     * 限名会话只能走逐条按名校验的路径。
     */
    suspend fun hasUnrestrictedAuthorization(
        now: Long = System.currentTimeMillis(),
        requiredScope: String = SCOPE_DECRYPT,
    ): Boolean =
        readSessions().any { rec ->
            rec.isValidAt(now) && rec.hasScope(requiredScope) && rec.allowedNames.isEmpty()
        }

    /** 会话列表（UI 展示，最新在前；含作用域与限名，界面据此展示限制）。 */
    suspend fun listSessions(): List<VaultSessionInfo> =
        readSessions()
            .sortedByDescending { it.createdAt }
            .map {
                VaultSessionInfo(
                    id = it.id,
                    label = it.label,
                    ttlMs = it.ttlMs,
                    createdAt = it.createdAt,
                    lastUsedAt = it.lastUsedAt,
                    scopes = it.scopes,
                    allowedNames = it.allowedNames,
                )
            }

    /** 撤销单个会话。 */
    suspend fun revokeSession(tokenId: String) {
        updateSessions { list -> list.filterNot { it.id == tokenId } }
    }

    /** 撤销全部会话。 */
    suspend fun revokeAll() {
        updateSessions { emptyList() }
    }

    // ---------- 兼容旧单会话 API ----------

    /** 兼容：签发单会话（委托多会话，label=默认）。 */
    suspend fun issueToken(
        sessionMode: Boolean = false,
        allowedNames: List<String> = emptyList(),
    ): String {
        val ttl = if (sessionMode) TTL_SESSION_MS else TTL_MS
        return issueSessionToken(label = DEFAULT_LABEL, ttlMs = ttl, allowedNames = allowedNames)
    }

    /** 兼容：旧字段校验（迁移期）。 */
    private suspend fun legacyVerify(token: String): Boolean {
        val prefs = context.vaultSessionStore.data.first()
        val secretB64 = prefs[Keys.SECRET] ?: return false
        val created = prefs[Keys.CREATED_AT] ?: return false
        val sessionMode = prefs[Keys.SESSION_MODE] ?: false
        if (!sessionMode && System.currentTimeMillis() - created > TTL_MS) return false
        val parts = token.split(".")
        if (parts.size != 2) return false
        val expiry = parts[0].toLongOrNull() ?: return false
        if (System.currentTimeMillis() > expiry) return false
        val expected = legacySign(secretB64, expiry)
        return constantTimeEquals(expected, token)
    }

    /** 兼容：读当前会话模式（true=当场，false=30min）——若有多会话，返回最近签发的。 */
    suspend fun getSessionMode(): Boolean {
        val sessions = readSessions()
        if (sessions.isNotEmpty()) {
            return sessions.maxByOrNull { it.createdAt }?.ttlMs == TTL_SESSION_MS
        }
        return context.vaultSessionStore.data.first()[Keys.SESSION_MODE] ?: false
    }

    /** 兼容：是否已签发任何会话。 */
    suspend fun hasSession(): Boolean {
        val sessions = readSessions()
        if (sessions.isNotEmpty()) return true
        return context.vaultSessionStore.data.first()[Keys.SECRET] != null
    }

    /** 兼容：重新生成最近会话 token（页面重进恢复展示）。 */
    suspend fun reissueToken(): String? {
        val master = context.vaultSessionStore.data.first()[Keys.MASTER_SECRET]
        val sessions = readSessions()
        if (master != null && sessions.isNotEmpty()) {
            val latest = sessions.maxByOrNull { it.createdAt } ?: return null
            return reissueTokenFor(latest.id)
        }
        // 旧单会话
        val prefs = context.vaultSessionStore.data.first()
        val secretB64 = prefs[Keys.SECRET] ?: return null
        val created = prefs[Keys.CREATED_AT] ?: return null
        val sessionMode = prefs[Keys.SESSION_MODE] ?: false
        val expiry = if (sessionMode) Long.MAX_VALUE else created + TTL_MS
        if (!sessionMode && System.currentTimeMillis() > expiry) return null
        return legacySign(secretB64, expiry)
    }

    /** 按会话 id 重新生成 token（UI 列表复制用）。返回 null 表示会话不存在或已过期。 */
    suspend fun reissueTokenFor(tokenId: String): String? {
        val master = context.vaultSessionStore.data.first()[Keys.MASTER_SECRET] ?: return null
        val sessions = readSessions()
        val rec = sessions.find { it.id == tokenId } ?: return null
        val expiry = if (rec.ttlMs == Long.MAX_VALUE) Long.MAX_VALUE else rec.createdAt + rec.ttlMs
        if (System.currentTimeMillis() > expiry) return null
        return signToken(master, rec.id, expiry)
    }

    /** 兼容：撤销全部（旧 revoke 语义）。 */
    suspend fun revoke() {
        updateSessions { emptyList() }
        context.vaultSessionStore.edit { it.clear() }
    }

    /** 仅供单测：直接覆盖会话列表原始 JSON（模拟写时损坏）。 */
    @VisibleForTesting
    internal suspend fun overwriteSessionsRawForTest(raw: String) {
        context.vaultSessionStore.edit { it[Keys.SESSIONS] = raw }
    }

    /** 仅供单测：读出会话列表原始值与隔离槽值（会话列表，隔离的损坏原始值）。 */
    @VisibleForTesting
    internal suspend fun readSessionsStoreForTest(): Pair<String?, String?> =
        context.vaultSessionStore.data.first().let { it[Keys.SESSIONS] to it[Keys.SESSIONS_CORRUPT] }

    // ---------- 内部 ----------

    private suspend fun ensureMasterSecret(): String {
        val prefs = context.vaultSessionStore.data.first()
        prefs[Keys.MASTER_SECRET]?.let { return it }
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val b64 = Base64.encodeToString(secret, Base64.NO_WRAP)
        context.vaultSessionStore.edit { it[Keys.MASTER_SECRET] = b64 }
        return b64
    }

    private fun randomId(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE)
    }

    private suspend fun readSessions(): List<VaultSessionRecord> {
        val raw = context.vaultSessionStore.data.first()[Keys.SESSIONS] ?: return emptyList()
        val all =
            runCatching { json.decodeFromString<List<VaultSessionRecord>>(raw) }
                .onFailure { AppLog.w("VaultSession", "解析会话记录失败（将视为无会话）", it) }
                .getOrDefault(emptyList())
        val now = System.currentTimeMillis()
        // 自动清理已过期会话（当场有效 ttlMs=Long.MAX_VALUE 不过期）
        val valid = all.filter { it.isValidAt(now) }
        if (valid.size != all.size) {
            // 惰性清理：写时按当前列表重新过滤，不用读时快照整体覆盖——
            // 否则读与写之间并发签发的会话会被快照冲掉（P2-13）。
            // 用读时同一 now 判定：写时窗口内刚过期的会话最多晚一轮再清，绝不误删有效会话。
            updateSessions { current -> current.filter { it.isValidAt(now) } }
        }
        return valid
    }

    /** 会话在 now 时是否仍有效（当场有效 ttlMs=Long.MAX_VALUE 不过期）。 */
    private fun VaultSessionRecord.isValidAt(now: Long): Boolean =
        ttlMs == Long.MAX_VALUE || now < createdAt + ttlMs

    private suspend fun updateSessions(
        recoverFromCorruption: Boolean = false,
        transform: (List<VaultSessionRecord>) -> List<VaultSessionRecord>,
    ) {
        context.vaultSessionStore.edit { prefs ->
            val raw = prefs[Keys.SESSIONS]
            val current = raw?.let { text ->
                runCatching { json.decodeFromString<List<VaultSessionRecord>>(text) }.getOrNull()
            }
            if (raw != null && current == null) {
                // Stored sessions JSON is corrupt: never silently derive-and-overwrite
                // it with a list built from an empty fallback — that would wipe the
                // only remaining copy of the sessions. Quarantine the raw bytes for
                // diagnosis and leave SESSIONS untouched, unless the caller explicitly
                // recovers: issuing a new session is the only path that must proceed
                // (the old sessions are unverifiable anyway, and the user needs a
                // working session to re-authorize).
                AppLog.e("VaultSession", "Sessions record is corrupt; raw value quarantined")
                prefs[Keys.SESSIONS_CORRUPT] = raw
                if (!recoverFromCorruption) return@edit
            }
            val list = current ?: emptyList()
            prefs[Keys.SESSIONS] = json.encodeToString(transform(list))
        }
    }

    private fun signToken(masterB64: String, id: String, expiry: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        val key = SecretKeySpec(Base64.decode(masterB64, Base64.NO_WRAP), "HmacSHA256")
        mac.init(key)
        val payload = "$id.$expiry"
        val sig = mac.doFinal(payload.encodeToByteArray())
        return "$id.$expiry.${Base64.encodeToString(sig, Base64.NO_WRAP)}"
    }

    private fun legacySign(secretB64: String, expiry: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        val key = SecretKeySpec(Base64.decode(secretB64, Base64.NO_WRAP), "HmacSHA256")
        mac.init(key)
        val sig = mac.doFinal(expiry.toString().encodeToByteArray())
        return "$expiry.${Base64.encodeToString(sig, Base64.NO_WRAP)}"
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
