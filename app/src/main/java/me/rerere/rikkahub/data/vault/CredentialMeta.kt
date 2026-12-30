package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 凭证的**非敏感元数据**（明文存储，落 `VaultCredentialEntity.metaJson`）。
 *
 * 设计约束：
 * - **白名单**：只有 [ALLOWED_KEYS] 里的键允许落明文。新增字段必须先加白名单，
 *   否则会被 [encode] 静默丢弃 —— 这是"秘密绝不进明文列"的**强制点**，不靠调用方自觉。
 * - 秘密（apiKey / 私钥 / 口令 / token）一律只进 `valueEncrypted`，不进这里。
 * - 容忍历史与脏数据：空串、非法 JSON、非字符串值 → 忽略，不抛异常。
 */
object CredentialMeta {

    /** 允许写入明文元数据的键（白名单）。 */
    val ALLOWED_KEYS: Set<String> = setOf(
        "endpoint",   // 接口基址
        "path",       // 接口路径
        "header",     // 注入用的请求头名
        "prefix",     // 值前缀（如 "Bearer "）
        "username",   // 账号名（口令仍走密文）
        "algorithm",  // TOTP 算法
        "digits",     // TOTP 位数
        "period",     // TOTP 周期（秒）
        // 非敏感标识：账号 / AK / 云侧 ID 这类“标识而非秘密”的信息。
        // 此前只能塞描述（不可结构化）或当密文存（引用方与 AI 都读不到）→ 现归入明文元数据。
        "account",        // 账号 / 登录名 / 邮箱
        "access_key_id",  // 云访问密钥 ID（AK）；配套 SK 仍走密文
        "user_id",
        "domain_id",
        "project_id",
        "region",
        // 值指纹（设备密钥 HMAC-SHA256 前 16 hex，见 CredentialVaultRepository.fingerprint）：
        // 供“不见值比对”（判重 / 判值是否变过）；无设备密钥离线反推不了。
        "value_fp",
        // 文件型凭证的非敏感文件信息（内容本身仍走密文值）。
        "file_name",
        "file_kind",
        "file_size",
        "file_not_after",
        "trashed_at", // recycle bin timestamp (ms); value stays encrypted
        // OAuth2 client-credentials 的非敏感配置（client_secret 本身走密文值）。
        "client_id",
        "token_url",
        "scope",
        "api_base_url",
        // 云 AK/SK 签名配置（secret key 本身走密文值；access_key_id/region 已在白名单）。
        "sign_profile",
        "service",
        "query_param", // api-key query injection parameter name (value stays encrypted)
        // Usage posture binding (template id/version or custom declarative posture; guide in custom.posture_guide).
        "preset_id",
        "preset_version",
        "posture_name",
        "posture_mode",
        "posture_version",
        "expires_at", // expiry epoch ms or ISO date; reminder only, value unaffected
        "biometric_lock", // per-entry biometric gate flag (true/1/yes)
        "expiry_remind_days", // reminder lead time in days (user choice)
        "expiry_block", // true = block use after expiry; absent = remind only
        // Typed-value posture: templates carry placeholders only, never field
        // values; summaries carry names/dates/subjects, never secret material.
        "field_names", // secret field name list in editor order (comma separated, names only)
        "field_expiries", // per-field expiry reminders (name=ISO instant, dates only)
        "field_biometric", // field names gated by biometric verification (names only)
        "body_template", // multi-fields JSON body template with {{field}} placeholders
        "header_template", // multi-fields header value template with {{field}} placeholders
        "mtls_format", // pem / p12
        "cert_subject",
        "cert_issuer",
        "cert_not_after",
        "ssh_cert_principals",
        "ssh_cert_key_id",
        "ssh_cert_not_after",
        "cookie_names", // cookie names only, values stay encrypted
        "saml_audience",
        "saml_name_id",
        "saml_not_after",
        "saml_field", // form field name, default SAMLResponse
        "relay_state",
        // Cloud identity metadata (identifiers only; keys/secrets stay encrypted).
        "client_email", "private_key_id", "tenant_id", "delegated_subject",
        "tenancy_ocid", "user_ocid", "fingerprint", "cloud_provider",
    )

    /** 自定义字段键前缀：`custom.<标签>`。值是**明文备注**，禁止放密钥/口令。 */
    const val CUSTOM_PREFIX = "custom."

    /**
     * 白名单内、但**不允许按字段引用**（`$$名字.字段`）的键。
     *
     * `value_fp` 是主值的设备密钥 HMAC 前 16 hex，用途是"不见值比对"（判重 / 判值是否变过）。
     * 它仍不是值本身——一旦能注入到任意位置，"比对用的散列"就变成了"可用的值"
     * （比如拿它当口令去撞需要指纹的接口）。元数据侧照常展示（`vault_credential_meta`），
     * 只是不进引用通道。
     */
    val NON_REFERENCEABLE_KEYS: Set<String> = setOf(
        "value_fp", "file_name", "file_kind", "file_size", "file_not_after", "trashed_at",
        "field_names", "field_expiries", "field_biometric",
        "body_template", "header_template", "mtls_format",
        "cert_subject", "cert_issuer", "cert_not_after",
        "ssh_cert_principals", "ssh_cert_key_id", "ssh_cert_not_after",
        "cookie_names", "saml_not_after",
    )

    private fun isAllowedKey(key: String): Boolean = key in ALLOWED_KEYS || key.startsWith(CUSTOM_PREFIX)

    private val jsonCodec = Json { prettyPrint = false }

    /** 白名单过滤后序列化；全部为空 → 返回空串（不写 "{}"）。 */
    fun encode(meta: Map<String, String>): String {
        val kept = meta.filter { (k, v) -> isAllowedKey(k) && v.isNotBlank() }
        if (kept.isEmpty()) return ""
        return jsonCodec.encodeToString(
            JsonObject.serializer(),
            JsonObject(kept.mapValues { JsonPrimitive(it.value) }),
        )
    }

    /** 容错解析：空串 / 非法 JSON / 非字符串值 → 忽略对应项。 */
    fun decode(metaJson: String): Map<String, String> {
        if (metaJson.isBlank()) return emptyMap()
        val obj = runCatching { jsonCodec.parseToJsonElement(metaJson) as? JsonObject }.getOrNull()
            ?: return emptyMap()
        return obj.mapNotNull { (k, v) ->
            val s = (v as? JsonPrimitive)?.contentOrNull
            if (isAllowedKey(k) && !s.isNullOrBlank()) k to s else null
        }.toMap()
    }

    /**
     * 把任意来源的 metaJson 归一化为可落库形式：非法 JSON / 非白名单键 / 空值一律丢弃，
     * 结果为空返回空串。导入与导出共用，避免脏 meta 覆盖已有条目的好 meta，
     * 或把白名单外的键带出库外。
     *
     * [stripValueFp] 为真时同时去掉 `value_fp`：指纹由本机设备密钥算出，
     * 随导出文件带到另一台设备只会是错的指纹，导入侧会按新值重算。
     */
    fun sanitize(metaJson: String, stripValueFp: Boolean = false): String {
        val decoded = decode(metaJson)
        return encode(if (stripValueFp) decoded - "value_fp" else decoded)
    }

    /** 非白名单键（供写入侧提示；不阻断，只是不落明文）。 */
    fun rejectedKeys(meta: Map<String, String>): Set<String> = meta.keys.filterNot { isAllowedKey(it) }.toSet()

    /**
     * 按字段引用（`$$名字.字段`）取一个明文值；取不到 → null。
     *
     * 两条规则（顺序有意为之，冲突在此定死）：
     * 1. **裸键优先**：先查 `meta[字段]`（显式拼 `custom.x` 时这一步就命中）；
     * 2. **裸名回退**：字段不以 `custom.` 开头时，再查 `custom.<字段>`。
     *
     * 所以 `region` 与 `custom.region` 同时存在时**以标准键 `region` 为准** ——
     * 标准键是被白名单审查过、类型推荐字段集认得的结构化字段，`custom.*` 只是给人看的备注，
     * 不该劫持引用结果。被 [NON_REFERENCEABLE_KEYS] 拒绝的键只在第一步拦（值取不到），
     * 第二步仍允许命中 `custom.<同名>` 的用户备注 —— 拒的是那条指纹，不是这个名字。
     */
    fun resolveField(meta: Map<String, String>, field: String): String? {
        val key = field.trim()
        if (key.isEmpty()) return null
        if (key !in NON_REFERENCEABLE_KEYS) {
            meta[key]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (!key.startsWith(CUSTOM_PREFIX)) {
            meta[CUSTOM_PREFIX + key]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /**
     * 一条元数据里**所有可被引用的字段键 → 值**（含 `custom.<标签>` 的裸名回退键）。
     *
     * 值一律经 [resolveField] 得出 —— 同步解析缓存（`VaultProviderKeyRefs`）与异步解析器
     * （`CredentialResolver`）由此**共用同一条字段规则**，不会出现"这边能引、那边不能引"。
     */
    fun referenceableFields(meta: Map<String, String>): Map<String, String> {
        val candidates = HashSet<String>(meta.keys)
        meta.keys.filter { it.startsWith(CUSTOM_PREFIX) }.forEach { candidates += it.removePrefix(CUSTOM_PREFIX) }
        return candidates
            .filter { it.isNotBlank() }
            .sorted()
            .mapNotNull { key -> resolveField(meta, key)?.let { key to it } }
            .toMap()
    }

    /** [referenceableFields] 的 JSON 入口（容错解码，规则同上）。 */
    fun referenceableFields(metaJson: String): Map<String, String> = referenceableFields(decode(metaJson))
}

/** 条目是否在回收站（meta 带 trashed_at）：回收站条目不参与任何正常使用路径。 */
fun isVaultEntryTrashed(meta: Map<String, String>): Boolean = meta.containsKey("trashed_at")

/** [isVaultEntryTrashed] 的 JSON 入口（容错解码，旧 meta / 脏数据不抛）。 */
fun isVaultEntryTrashed(metaJson: String): Boolean = isVaultEntryTrashed(CredentialMeta.decode(metaJson))

/** 条目是否带单条生物识别锁（meta biometric_lock=true/1/yes）。 */
fun isVaultEntryBiometricLocked(meta: Map<String, String>): Boolean =
    meta["biometric_lock"]?.lowercase() in setOf("true", "1", "yes")

/** [isVaultEntryBiometricLocked] 的 JSON 入口。 */
fun isVaultEntryBiometricLocked(metaJson: String): Boolean =
    isVaultEntryBiometricLocked(CredentialMeta.decode(metaJson))

/** Names of extra fields gated by biometric verification (summary only). */
fun vaultBiometricFieldNames(meta: Map<String, String>): List<String> =
    meta["field_biometric"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

/** True when the entry itself or any extra field carries a biometric lock. */
fun vaultEntryHasBiometricLock(metaJson: String): Boolean {
    val meta = CredentialMeta.decode(metaJson)
    return isVaultEntryBiometricLocked(meta) || vaultBiometricFieldNames(meta).isNotEmpty()
}

/**
 * Whether opening the editor must verify first: the editor prefills the main
 * value and every extra field, so the global switch, an entry lock, or any
 * field lock all require verification before any plaintext is filled in.
 * Reads metadata only; never decrypts.
 */
fun vaultEditorNeedsBiometric(globalBiometricEnabled: Boolean, metaJson: String): Boolean =
    globalBiometricEnabled || vaultEntryHasBiometricLock(metaJson)
