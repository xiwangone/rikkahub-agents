package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.MutablePreferences
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.isSecretKey
import me.rerere.rikkahub.data.datastore.SettingsStore.Companion.PROVIDERS
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.JsonInstant

private const val TAG_PROVIDER_CRYPTO = "ProviderFieldCrypto"
private const val VAULT_REF_PREFIX = "\$\$"

/**
 * `PROVIDERS` 字段级加解密与迁移编排：
 * - 仅加密敏感凭据字段：`apiKey`、`privateKey`、`password`、`token`、`webBridgePassword`、`customHeaders[].value`、`balanceOption.headers[].value`、`balanceOption.body`
 *   （含 `models[].customHeaders[].value` 与 `models[].providerOverwrite`）；
 * - 保持明文：`id`、`name`、`type`、`providerKey`、`enabled`、`builtIn`、`models[]`、`baseUrl`、
 *   各路径、`balanceOption`（其请求头值与请求体除外）、`routing` 等非敏感配置；
 * - 兼容旧版整包密文：外层非 `[` 开头时先解密验证可解析为 JSON 数组再采用；
 * - 坏值保护：单字段 `enc:v1:` 解不开时保留原密文并标记 `degraded`，再保存亦禁止用空串覆盖原密文。
 */
internal fun decodeProvidersFieldEncrypted(raw: String?): List<ProviderSetting> {
    if (raw == null) return emptyList()
    val trimmed = raw.trimStart { it.isWhitespace() || it == '\uFEFF' }
    require(trimmed.isNotEmpty()) { "Persisted providers setting is blank" }
    val jsonText =
        if (trimmed.startsWith("[")) {
            trimmed
        } else {
            val decrypted =
                ProviderCredentialCipher.decrypt(trimmed)
                    ?.trimStart { it.isWhitespace() || it == '\uFEFF' }
                    ?.takeIf { it.startsWith("[") }
                    ?: error("Persisted providers setting is neither a JSON array nor a decryptable legacy provider ciphertext")
            decrypted
        }
    return decodeProvidersTolerant(jsonText).map { it.withDecryptedSecrets() }
}

/**
 * 逐条容忍解码提供商列表（仅恢复路径：快照恢复、迁移暂存写回）。
 *
 * 与 [decodeProvidersFieldEncrypted] 的整段严格解码不同：单个坏条目只记日志跳过，
 * 其余好的提供商照常恢复。主设置解码路径绝不能用它——那里的 fail-loud 是有意设计
 * （坏值失败会阻止下一次写盘用默认值覆盖尚可恢复的密文）。
 */
internal fun decodeProvidersLenient(raw: String?): List<ProviderSetting> =
    decodeProvidersLenientDetailed(raw).providers

/**
 * 迁移暂存写回专用的宽容解码：单个坏条目仍跳过，但「整段解析失败」（空白、非数组、JSON 损坏、
 * 解不开的旧密文）或「数组非空而全部条目都解不出」时抛错，让该段记失败、暂存保留、本机提供商不动。
 * 只有至少解出一条，或原文就是合法空数组 `[]` 时才返回（可能为空的）列表。
 */
internal fun decodeProvidersLenientOrThrow(raw: String?): List<ProviderSetting> {
    val result = decodeProvidersLenientDetailed(raw)
    result.wholeFailure?.let { error(it) }
    check(result.entryCount == 0 || result.providers.isNotEmpty()) {
        "All ${result.entryCount} provider entries failed to decode"
    }
    return result.providers
}

private class LenientProvidersDecode(
    val providers: List<ProviderSetting>,
    /** 整段解析失败的原因；为 null 表示拿到了 JSON 数组 */
    val wholeFailure: String? = null,
    /** 原数组条目数 */
    val entryCount: Int = 0,
)

private fun decodeProvidersLenientDetailed(raw: String?): LenientProvidersDecode {
    if (raw == null) return LenientProvidersDecode(emptyList(), "Providers section is missing")
    val trimmed = raw.trimStart { it.isWhitespace() || it == '\uFEFF' }
    if (trimmed.isEmpty()) return LenientProvidersDecode(emptyList(), "Providers section is blank")
    val jsonText =
        if (trimmed.startsWith("[")) {
            trimmed
        } else {
            ProviderCredentialCipher.decrypt(trimmed)
                ?.trimStart { it.isWhitespace() || it == '\uFEFF' }
                ?.takeIf { it.startsWith("[") }
                ?: return LenientProvidersDecode(
                    emptyList(),
                    "Providers section is neither a JSON array nor a decryptable legacy provider ciphertext",
                )
        }
    val array =
        runCatching { JsonInstant.parseToJsonElement(jsonText) as? JsonArray }.getOrNull()
            ?: return LenientProvidersDecode(emptyList(), "Providers section is not a valid JSON array")
    val providers = array.mapNotNull { element ->
        runCatching {
            JsonInstant.decodeFromJsonElement<ProviderSetting>(element).withDecryptedSecrets()
        }.onFailure {
            AppLog.w(TAG_PROVIDER_CRYPTO, "Skipping undecodable provider entry during restore", it)
        }.getOrNull()
    }
    return LenientProvidersDecode(providers, entryCount = array.size)
}

internal fun encodeProvidersFieldEncrypted(
    providers: List<ProviderSetting>,
    existingDiskRaw: String? = null,
): String {
    captureDegradedSlotsFromDisk(existingDiskRaw)
    val encryptedList = providers.map { it.withEncryptedSecrets() }
    return JsonInstant.encodeToString(encryptedList)
}

internal fun MutablePreferences.putProvidersFieldEncryptedIfChanged(
    previous: Settings?,
    oldValue: List<ProviderSetting>?,
    newValue: List<ProviderSetting>,
) {
    val existing = this[PROVIDERS]
    // 注意：`Settings.init == true` 代表冷启动未完成完整解码的占位态（见 Settings.dummy / loadWarmUiSettings），
    // `init == false` 才是已完整加载的真实态；因此仅在 `!previous.init`（真实态）且值未变、磁盘已是字段级密文时跳过写盘。
    val canSkipWrite =
        previous != null &&
            !previous.init &&
            oldValue == newValue &&
            isAlreadyFieldEncryptedProvidersJson(existing, newValue)
    if (canSkipWrite) return
    // 密钥不可用时抛标记异常：整次保存作废（DataStore 写入是原子的），内存回滚、
    // 磁盘旧密文保留、不写明文、不崩；下次保存重试。
    val encoded = try {
        encodeProvidersFieldEncrypted(newValue, existing)
    } catch (e: GeneralSecurityException) {
        AppLog.e(TAG_PROVIDER_CRYPTO, "failed to encrypt providers field: keystore unavailable", e)
        throw KeystoreWriteUnavailableException(e)
    } catch (e: ProviderException) {
        AppLog.e(TAG_PROVIDER_CRYPTO, "failed to encrypt providers field: keystore provider failure", e)
        throw KeystoreWriteUnavailableException(e)
    } catch (e: IOException) {
        AppLog.e(TAG_PROVIDER_CRYPTO, "failed to encrypt providers field: keystore io failure", e)
        throw KeystoreWriteUnavailableException(e)
    }
    if (existing != encoded) {
        this[PROVIDERS] = encoded
    }
}

/**
 * 判定磁盘存量字符串是否已是无需迁移的新版字段级 JSON：
 * 1) 必须以 `[` 开头（非旧版整包密文）；
 * 2) 内存态中所有非空且非 `$$` 引用的明文密钥均不能以裸明文形态出现在磁盘 JSON 中。
 */
internal fun isAlreadyFieldEncryptedProvidersJson(
    existingDiskRaw: String?,
    providers: List<ProviderSetting>,
): Boolean {
    if (existingDiskRaw == null) return false
    val trimmed = existingDiskRaw.trimStart { it.isWhitespace() || it == '\uFEFF' }
    if (!trimmed.startsWith("[")) return false
    return providers.all { provider -> !hasPlaintextSecretOnDisk(trimmed, provider) }
}

private fun hasPlaintextSecretOnDisk(diskJson: String, provider: ProviderSetting): Boolean =
    provider.plainSecretValues().any { plain -> diskJson.contains(JsonInstant.encodeToString(plain)) }

/** 该 provider 内仍以裸明文存在的凭据值（`enc:v1:` 密文与 `$$` 引用都不算）。 */
private fun ProviderSetting.plainSecretValues(): List<String> = buildList {
    fun addIfPlain(v: String) {
        if (v.isNotEmpty() && !v.startsWith(ProviderCredentialCipher.ENC_V1_PREFIX) && !v.startsWith(VAULT_REF_PREFIX)) {
            add(v)
        }
    }
    when (this@plainSecretValues) {
        is ProviderSetting.OpenAI -> addIfPlain(apiKey)
        is ProviderSetting.Google -> {
            addIfPlain(apiKey)
            addIfPlain(privateKey)
        }
        is ProviderSetting.Claude -> addIfPlain(apiKey)
        is ProviderSetting.DeepSeek -> addIfPlain(apiKey)
        is ProviderSetting.Backend -> {
            addIfPlain(password)
            addIfPlain(token)
            addIfPlain(webBridgePassword)
        }
        else -> Unit
    }
    customHeaders.forEach { addIfPlain(it.value) }
    balanceOption.headers.forEach { addIfPlain(it.value) }
    addIfPlain(balanceOption.body)
    models.forEach { m ->
        m.customHeaders.forEach { addIfPlain(it.value) }
        // providerOverwrite 是完整的嵌套提供商配置，其密钥与请求头同样参与
        // 明文判定；漏掉它会把存量明文误判为已加密、跳过迁移写盘。
        m.providerOverwrite?.plainSecretValues()?.forEach { add(it) }
    }
}

/**
 * 写盘前扫描磁盘存量 JSON 中无法解开的 `enc:v1:` 密文并登记到保护表，
 * 确保即使上层尝试写入空串也不会覆盖尚未恢复的坏密文。
 */
private fun captureDegradedSlotsFromDisk(existingDiskRaw: String?) {
    if (existingDiskRaw.isNullOrBlank()) return
    val trimmed = existingDiskRaw.trimStart { it.isWhitespace() || it == '\uFEFF' }
    if (!trimmed.startsWith("[")) return
    runCatching {
        val array = JsonInstant.parseToJsonElement(trimmed) as? JsonArray ?: return
        array.forEach { element ->
            val rawProvider = JsonInstant.decodeFromJsonElement<ProviderSetting>(element)
            recordUndecryptableSlotsOf(rawProvider, rawProvider.id.toString())
        }
    }
}

private fun recordUndecryptableSlotsOf(provider: ProviderSetting, ownerId: String) {
    fun checkSlot(fieldPath: String, raw: String) {
        if (raw.startsWith(ProviderCredentialCipher.ENC_V1_PREFIX) &&
            ProviderCredentialCipher.decrypt(raw.removePrefix(ProviderCredentialCipher.ENC_V1_PREFIX)) == null
        ) {
            ProviderCredentialCipher.recordDegradedSlot(ownerId, fieldPath, raw)
        }
    }
    when (provider) {
        is ProviderSetting.OpenAI -> checkSlot("apiKey", provider.apiKey)
        is ProviderSetting.Google -> {
            checkSlot("apiKey", provider.apiKey)
            checkSlot("privateKey", provider.privateKey)
        }
        is ProviderSetting.Claude -> checkSlot("apiKey", provider.apiKey)
        is ProviderSetting.DeepSeek -> checkSlot("apiKey", provider.apiKey)
        is ProviderSetting.Backend -> {
            checkSlot("password", provider.password)
            checkSlot("token", provider.token)
            checkSlot("webBridgePassword", provider.webBridgePassword)
        }
        else -> Unit
    }
    provider.customHeaders.forEachIndexed { idx, h ->
        checkSlot("customHeaders[$idx:${h.name}]", h.value)
    }
    provider.balanceOption.headers.forEachIndexed { idx, h ->
        checkSlot("balanceOption.headers[$idx:${h.name}]", h.value)
    }
    checkSlot("balanceOption.body", provider.balanceOption.body)
    provider.models.forEach { m ->
        m.customHeaders.forEachIndexed { idx, h ->
            checkSlot("model(${m.id}).customHeaders[$idx:${h.name}]", h.value)
        }
        m.providerOverwrite?.let { recordUndecryptableSlotsOf(it, "$ownerId/model(${m.id})") }
    }
}

/** 余额自定义请求头值与请求体可能含字面密钥，按自定义请求头同口径字段级加密。 */
private fun BalanceOption.withEncryptedBalanceSecrets(ownerId: String): BalanceOption = copy(
    headers = headers.mapIndexed { idx, h ->
        h.copy(value = ProviderCredentialCipher.encryptField(h.value, ownerId, "balanceOption.headers[$idx:${h.name}]"))
    },
    body = ProviderCredentialCipher.encryptField(body, ownerId, "balanceOption.body"),
)

private fun BalanceOption.withDecryptedBalanceSecrets(ownerId: String): BalanceOption = copy(
    headers = headers.mapIndexed { idx, h ->
        h.copy(value = ProviderCredentialCipher.decryptField(h.value, ownerId, "balanceOption.headers[$idx:${h.name}]"))
    },
    body = ProviderCredentialCipher.decryptField(body, ownerId, "balanceOption.body"),
)

internal fun ProviderSetting.withEncryptedSecrets(ownerIdOverride: String? = null): ProviderSetting {
    val ownerId = ownerIdOverride ?: id.toString()
    val encHeaders = customHeaders.mapIndexed { idx, h ->
        h.copy(value = ProviderCredentialCipher.encryptField(h.value, ownerId, "customHeaders[$idx:${h.name}]"))
    }
    val encModels = models.map { it.withEncryptedSecrets(ownerId) }
    val encrypted = when (this) {
        is ProviderSetting.OpenAI -> copy(
            apiKey = ProviderCredentialCipher.encryptField(apiKey, ownerId, "apiKey"),
            customHeaders = encHeaders,
            models = encModels,
        )
        is ProviderSetting.Google -> copy(
            apiKey = ProviderCredentialCipher.encryptField(apiKey, ownerId, "apiKey"),
            privateKey = ProviderCredentialCipher.encryptField(privateKey, ownerId, "privateKey"),
            customHeaders = encHeaders,
            models = encModels,
        )
        is ProviderSetting.Claude -> copy(
            apiKey = ProviderCredentialCipher.encryptField(apiKey, ownerId, "apiKey"),
            customHeaders = encHeaders,
            models = encModels,
        )
        is ProviderSetting.DeepSeek -> copy(
            apiKey = ProviderCredentialCipher.encryptField(apiKey, ownerId, "apiKey"),
            customHeaders = encHeaders,
            models = encModels,
        )
        is ProviderSetting.Backend -> copy(
            password = ProviderCredentialCipher.encryptField(password, ownerId, "password"),
            token = ProviderCredentialCipher.encryptField(token, ownerId, "token"),
            webBridgePassword = ProviderCredentialCipher.encryptField(webBridgePassword, ownerId, "webBridgePassword"),
            customHeaders = encHeaders,
            models = encModels,
        )
        is ProviderSetting.AICore -> copy(customHeaders = encHeaders, models = encModels)
        is ProviderSetting.LiteRtLocal -> copy(customHeaders = encHeaders, models = encModels)
        is ProviderSetting.LlamaCppLocal -> copy(customHeaders = encHeaders, models = encModels)
        is ProviderSetting.Codex -> copy(customHeaders = encHeaders, models = encModels)
        is ProviderSetting.Grok -> copy(customHeaders = encHeaders, models = encModels)
        is ProviderSetting.GeminiOAuth -> copy(customHeaders = encHeaders, models = encModels)
        is ProviderSetting.ChatGPT -> copy(customHeaders = encHeaders, models = encModels)
    }
    return encrypted.copyProvider(balanceOption = balanceOption.withEncryptedBalanceSecrets(ownerId))
}

internal fun ProviderSetting.withDecryptedSecrets(ownerIdOverride: String? = null): ProviderSetting {
    val ownerId = ownerIdOverride ?: id.toString()
    val decHeaders = customHeaders.mapIndexed { idx, h ->
        h.copy(value = ProviderCredentialCipher.decryptField(h.value, ownerId, "customHeaders[$idx:${h.name}]"))
    }
    val decModels = models.map { it.withDecryptedSecrets(ownerId) }
    val decrypted = when (this) {
        is ProviderSetting.OpenAI -> copy(
            apiKey = ProviderCredentialCipher.decryptField(apiKey, ownerId, "apiKey"),
            customHeaders = decHeaders,
            models = decModels,
        )
        is ProviderSetting.Google -> copy(
            apiKey = ProviderCredentialCipher.decryptField(apiKey, ownerId, "apiKey"),
            privateKey = ProviderCredentialCipher.decryptField(privateKey, ownerId, "privateKey"),
            customHeaders = decHeaders,
            models = decModels,
        )
        is ProviderSetting.Claude -> copy(
            apiKey = ProviderCredentialCipher.decryptField(apiKey, ownerId, "apiKey"),
            customHeaders = decHeaders,
            models = decModels,
        )
        is ProviderSetting.DeepSeek -> copy(
            apiKey = ProviderCredentialCipher.decryptField(apiKey, ownerId, "apiKey"),
            customHeaders = decHeaders,
            models = decModels,
        )
        is ProviderSetting.Backend -> copy(
            password = ProviderCredentialCipher.decryptField(password, ownerId, "password"),
            token = ProviderCredentialCipher.decryptField(token, ownerId, "token"),
            webBridgePassword = ProviderCredentialCipher.decryptField(webBridgePassword, ownerId, "webBridgePassword"),
            customHeaders = decHeaders,
            models = decModels,
        )
        is ProviderSetting.AICore -> copy(customHeaders = decHeaders, models = decModels)
        is ProviderSetting.LiteRtLocal -> copy(customHeaders = decHeaders, models = decModels)
        is ProviderSetting.LlamaCppLocal -> copy(customHeaders = decHeaders, models = decModels)
        is ProviderSetting.Codex -> copy(customHeaders = decHeaders, models = decModels)
        is ProviderSetting.Grok -> copy(customHeaders = decHeaders, models = decModels)
        is ProviderSetting.GeminiOAuth -> copy(customHeaders = decHeaders, models = decModels)
        is ProviderSetting.ChatGPT -> copy(customHeaders = decHeaders, models = decModels)
    }
    return decrypted.copyProvider(balanceOption = balanceOption.withDecryptedBalanceSecrets(ownerId))
}

private fun Model.withEncryptedSecrets(ownerId: String): Model = copy(
    customHeaders = customHeaders.mapIndexed { idx, h ->
        h.copy(
            value = ProviderCredentialCipher.encryptField(
                h.value,
                ownerId,
                "model($id).customHeaders[$idx:${h.name}]",
            ),
        )
    },
    providerOverwrite = providerOverwrite?.withEncryptedSecrets("$ownerId/model($id)"),
)

private fun Model.withDecryptedSecrets(ownerId: String): Model = copy(
    customHeaders = customHeaders.mapIndexed { idx, h ->
        h.copy(
            value = ProviderCredentialCipher.decryptField(
                h.value,
                ownerId,
                "model($id).customHeaders[$idx:${h.name}]",
            ),
        )
    },
    providerOverwrite = providerOverwrite?.withDecryptedSecrets("$ownerId/model($id)"),
)

/**
 * 备份导出脱敏（用于 `settings.json` 常规备份与云同步）：
 * - 非敏感配置（`id`、`name`、`baseUrl`、`models[]`、`balanceOption`、`routing` 等）完整保留；
 * - `$$凭证名` Vault 引用完整保留（引用名不含明文密钥）；
 * - 明文密钥与本机绑定的 `enc:v1:` 密文统一脱敏为空串 `""`，防止明文密钥随 `settings.json` 泄露，
 *   同时保证新装导入时非敏感配置 100% 恢复（跨机密钥迁移由口令加密的 `migration/providers.json` 负责）。
 */
internal fun withRedactedProviderSecretsForBackup(settings: Settings): Settings =
    settings.copy(providers = settings.providers.map { it.withRedactedSecretsForBackup() })

private val backupVaultRef = Regex("""\$\$[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_.\-]+)?""")
private val backupBalanceTemplate = Regex("""\{\{\s*(?:apiKey|baseUrl)\s*\}\}""")

// 凭证引用只认整串形态（$$名字 / $$名字.字段）；引用后混字面内容按明文脱敏。
private fun redactBackupSecret(v: String): String = if (backupVaultRef.matches(v.trim())) v else ""

// 余额头/体：纯模板、纯引用与结构性字面（Bearer 前缀、JSON 键名与标点）可保留；
// 模板与字面内容混写时无法区分字面部分是否敏感，整段脱敏，不整段保留。
private fun redactBackupBalanceValue(v: String): String {
    // 非敏感字面白名单大小写不敏感；Content-Type/Accept 常见参数只放行 charset/q，
    // 其余参数值仍按可能敏感处理，不整段保留。
    val safeLiteral = Regex(
        """(?:application/json|application/x-www-form-urlencoded|text/plain|\*/\*)""" +
            """(?:\s*;\s*(?:charset|q)=[a-z0-9._\-]+)*""",
    )
    if (v.isBlank() || safeLiteral.matches(v.trim().lowercase())) return v
    if (!backupBalanceTemplate.containsMatchIn(v) && !backupVaultRef.containsMatchIn(v)) return ""
    var remainder = backupBalanceTemplate.replace(v, "")
    remainder = backupVaultRef.replace(remainder, "")
    // JSON 键名是结构不是值；其余字母/数字字面一律视为可能敏感。
    remainder = Regex(""""[A-Za-z0-9_.\- ]+"\s*:""").replace(remainder, "")
    remainder = Regex("""(?i)\b(?:Bearer|Basic)\b""").replace(remainder, "")
    return if (remainder.all { it.isWhitespace() || it in "{}[]\"':,._-/=+;()" }) v else ""
}

// 余额地址：路径本身是非敏感配置保留；查询串里敏感参数的字面值脱敏，纯模板/纯引用值保留。
// 参数名敏感判断复用 ai 侧 isSecretKey（大小写不敏感、去分隔符后后缀匹配），
// apiKey/APIKEY/Authorization/accessToken/X-Api-Key 等写法同口径，不再本地维护词表。
private fun redactBackupBalancePath(v: String): String {
    val queryStart = v.indexOf('?')
    if (queryStart < 0) return v
    val fragmentStart = v.indexOf('#', queryStart)
    val queryEnd = if (fragmentStart >= 0) fragmentStart else v.length
    val query = v.substring(queryStart + 1, queryEnd)
    if (query.isEmpty()) return v
    val redactedQuery = Regex("""[^&;]+""").replace(query) { match ->
        val pair = match.value
        val eq = pair.indexOf('=')
        if (eq <= 0) {
            pair
        } else {
            val name = pair.substring(0, eq)
            val value = pair.substring(eq + 1)
            // 纯模板/纯引用（及 Bearer 前缀形态）与头/体同口径保留；
            // 模板混字面内容时 redactBackupBalanceValue 返回空串，整值脱敏。
            if (!isSecretKey(name) || redactBackupBalanceValue(value) == value) {
                pair
            } else {
                "$name="
            }
        }
    }
    return v.substring(0, queryStart + 1) + redactedQuery + v.substring(queryEnd)
}

internal fun ProviderSetting.withRedactedSecretsForBackup(): ProviderSetting {
    fun redact(v: String): String = redactBackupSecret(v)
    fun redactBalance(v: String): String = redactBackupBalanceValue(v)
    val cleanBalance = balanceOption.copy(
        apiPath = redactBackupBalancePath(balanceOption.apiPath),
        headers = balanceOption.headers.map { h -> h.copy(value = redactBalance(h.value)) },
        body = redactBalance(balanceOption.body),
    )
    val cleanHeaders = customHeaders.map { h -> h.copy(value = redact(h.value)) }
    val cleanModels = models.map { m ->
        m.copy(
            customHeaders = m.customHeaders.map { h -> h.copy(value = redact(h.value)) },
            providerOverwrite = m.providerOverwrite?.withRedactedSecretsForBackup(),
        )
    }
    val redacted = when (this) {
        is ProviderSetting.OpenAI -> copy(apiKey = redact(apiKey), customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Google -> copy(
            apiKey = redact(apiKey),
            privateKey = redact(privateKey),
            customHeaders = cleanHeaders,
            models = cleanModels,
        )
        is ProviderSetting.Claude -> copy(apiKey = redact(apiKey), customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.DeepSeek -> copy(apiKey = redact(apiKey), customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Backend -> copy(
            password = redact(password),
            token = redact(token),
            webBridgePassword = redact(webBridgePassword),
            customHeaders = cleanHeaders,
            models = cleanModels,
        )
        is ProviderSetting.AICore -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.LiteRtLocal -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.LlamaCppLocal -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Codex -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Grok -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.GeminiOAuth -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.ChatGPT -> copy(customHeaders = cleanHeaders, models = cleanModels)
    }
    return redacted.copyProvider(balanceOption = cleanBalance)
}

/**
 * 备份导入还原净化（用于从 `settings.json` 恢复到新装设备时）：
 * - 若条目中带有 `enc:v1:` 密文：能用本机密钥解开则还原明文；若新装设备无原密钥导致解不开，
 *   则清空该不可跨机密文为 `""` 并打印明确可见的恢复提示，保证非敏感配置全量恢复且不被外源坏密文锁死。
 */
internal fun withSanitizedProvidersFromBackup(settings: Settings): Settings {
    val missingKeyProviders = mutableListOf<String>()
    val sanitized = settings.providers.map { p ->
        val cleaned = p.sanitizeSecretFieldsFromBackup()
        if (cleaned.isEnabledRemoteProviderMissingKey()) {
            missingKeyProviders += cleaned.name.ifBlank { cleaned.id.toString().take(8) }
        }
        cleaned
    }
    if (missingKeyProviders.isNotEmpty()) {
        AppLog.w(
            TAG_PROVIDER_CRYPTO,
            "备份恢复完成：提供商 ${missingKeyProviders.joinToString(", ")} 的非敏感配置与模型列表已恢复，但密钥为空（请在设置 → 提供商中补填密钥）",
        )
    }
    return settings.copy(providers = sanitized)
}

private fun ProviderSetting.sanitizeSecretFieldsFromBackup(): ProviderSetting {
    fun sanitize(v: String): String =
        if (!v.startsWith(ProviderCredentialCipher.ENC_V1_PREFIX)) {
            v
        } else {
            ProviderCredentialCipher.decrypt(v.removePrefix(ProviderCredentialCipher.ENC_V1_PREFIX)).orEmpty()
        }
    val cleanHeaders = customHeaders.map { h -> CustomHeader(h.name, sanitize(h.value)) }
    val cleanBalance = balanceOption.copy(
        headers = balanceOption.headers.map { h -> CustomHeader(h.name, sanitize(h.value)) },
        body = sanitize(balanceOption.body),
    )
    val cleanModels = models.map { m ->
        m.copy(
            customHeaders = m.customHeaders.map { h -> CustomHeader(h.name, sanitize(h.value)) },
            providerOverwrite = m.providerOverwrite?.sanitizeSecretFieldsFromBackup(),
        )
    }
    val sanitized = when (this) {
        is ProviderSetting.OpenAI -> copy(apiKey = sanitize(apiKey), customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Google -> copy(
            apiKey = sanitize(apiKey),
            privateKey = sanitize(privateKey),
            customHeaders = cleanHeaders,
            models = cleanModels,
        )
        is ProviderSetting.Claude -> copy(apiKey = sanitize(apiKey), customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.DeepSeek -> copy(apiKey = sanitize(apiKey), customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Backend -> copy(
            password = sanitize(password),
            token = sanitize(token),
            webBridgePassword = sanitize(webBridgePassword),
            customHeaders = cleanHeaders,
            models = cleanModels,
        )
        is ProviderSetting.AICore -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.LiteRtLocal -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.LlamaCppLocal -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Codex -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.Grok -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.GeminiOAuth -> copy(customHeaders = cleanHeaders, models = cleanModels)
        is ProviderSetting.ChatGPT -> copy(customHeaders = cleanHeaders, models = cleanModels)
    }
    return sanitized.copyProvider(balanceOption = cleanBalance)
}

private fun ProviderSetting.isEnabledRemoteProviderMissingKey(): Boolean {
    if (!enabled) return false
    return when (this) {
        is ProviderSetting.OpenAI -> apiKey.isBlank() && customHeaders.none { it.value.isNotBlank() }
        is ProviderSetting.DeepSeek -> apiKey.isBlank() && customHeaders.none { it.value.isNotBlank() }
        is ProviderSetting.Google ->
            if (vertexAI && useServiceAccount) privateKey.isBlank() else apiKey.isBlank()
        is ProviderSetting.Claude -> apiKey.isBlank() && customHeaders.none { it.value.isNotBlank() }
        is ProviderSetting.Backend ->
            backendType != "cli" && password.isBlank() && token.isBlank() && customHeaders.none { it.value.isNotBlank() }
        else -> false
    }
}
