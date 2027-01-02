package me.rerere.rikkahub.data.ai.tools.local

import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.BalanceField
import me.rerere.ai.provider.BalanceOption
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ConfigUndoConflictException
import me.rerere.rikkahub.data.ai.tools.ConfigUndoStore
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.vault.isVaultReference
import me.rerere.rikkahub.data.vault.normalizeVaultRefKey
import java.net.URI

/**
 * 提供商管理工具的共用面：解析、摘要、参数校验与子类字段写入。
 *
 * 凭证纪律：工具参数只接受 `$$凭证名` 引用，明文永不进参数、永不回显；
 * 没入凭证库的存量值保持原样，摘要只报状态（未设 / 引用名 / 已存），不报值。
 * 端点摘要只给 host，路径与查询串可能带模板或令牌，一律不回显。
 */

internal fun providerErr(
    error: String,
    message: String,
    hint: String? = null,
): List<UIMessagePart.Text> = listOf(
    UIMessagePart.Text(ToolErrors.envelopeFor(error = error, message = message, hint = hint).toString())
)

internal fun providerOk(json: JsonObject): List<UIMessagePart.Text> =
    listOf(UIMessagePart.Text(json.toString()))

/** 按 id 或名字解析提供商；名字走与图标工具同一套精确优先、忽略大小写唯一命中口径。 */
internal fun resolveProvider(settings: Settings, query: String): ProviderSetting? {
    settings.providers.firstOrNull { it.id.toString().equals(query, ignoreCase = true) }?.let { return it }
    val resolved = resolveProviderName(settings.providers.map { it.name }, query)
    val name = (resolved as? ProviderNameResolution.Found)?.name ?: return null
    return settings.providers.firstOrNull { it.name == name }
}

internal fun providerNotFound(query: String, settings: Settings): List<UIMessagePart.Text> =
    providerErr(
        error = ToolErrors.NOT_FOUND,
        message = "no provider matching '$query'",
        hint = "Use diagnostics kind=models to list providers; pass the exact name or uuid. " +
            "Available: " + settings.providers.joinToString(", ") { it.name },
    )

/** 端点 host：只回 host，不回路径/查询串（可能含模板变量或令牌）。 */
internal fun endpointHostOf(provider: ProviderSetting): String? {
    val baseUrl = when (provider) {
        is ProviderSetting.OpenAI -> provider.baseUrl
        is ProviderSetting.Google -> provider.baseUrl
        is ProviderSetting.Claude -> provider.baseUrl
        is ProviderSetting.DeepSeek -> provider.baseUrl
        is ProviderSetting.Backend -> provider.baseUrl
        else -> return null
    }
    if (baseUrl.isBlank() || isVaultReference(baseUrl)) return null
    return runCatching { URI(baseUrl).host }.getOrNull()
}

/** 钥匙状态摘要：未设 / 引用名 / 已存（存量明文或加密值，只报状态不报值）。 */
internal fun keyStateOf(provider: ProviderSetting): Pair<String, String?> {
    val raw = when (provider) {
        is ProviderSetting.OpenAI -> provider.apiKey
        is ProviderSetting.Google -> provider.apiKey
        is ProviderSetting.Claude -> provider.apiKey
        is ProviderSetting.DeepSeek -> provider.apiKey
        else -> return "not_applicable" to null
    }
    val trimmed = raw.trim()
    return when {
        trimmed.isEmpty() -> "unset" to null
        isVaultReference(trimmed) -> "vault_ref" to normalizeVaultRefKey(trimmed)
        else -> "stored" to null
    }
}

/** 提供商摘要（脱敏）：端点只给 host，参数只给键名，余额只给开关与方法。 */
internal fun providerSummaryJson(provider: ProviderSetting): JsonObject = buildJsonObject {
    put("id", provider.id.toString())
    put("name", provider.name)
    put("type", provider.providerKey)
    put("enabled", provider.enabled)
    put("built_in", provider.builtIn)
    put("model_count", provider.models.size)
    val host = endpointHostOf(provider)
    if (host == null) put("endpoint_host", JsonNull) else put("endpoint_host", host)
    val (keyState, keyRef) = keyStateOf(provider)
    put("key_state", keyState)
    if (keyRef != null) put("key_ref", "$$" + keyRef)
    put(
        "custom_header_keys",
        buildJsonArray { provider.customHeaders.forEach { add(JsonPrimitive(it.name)) } },
    )
    put("balance", buildJsonObject {
        put("enabled", provider.balanceOption.enabled)
        put("method", provider.balanceOption.method)
        put("field_count", provider.balanceOption.fields.size)
        put("header_keys", buildJsonArray {
            provider.balanceOption.headers.forEach { add(JsonPrimitive(it.name)) }
        })
    })
}

/**
 * 校验钥匙引用参数：只接受 `$$凭证名`（可带字段段），明文一律拒绝并引导先入凭证库。
 * 返回规范化后的引用串；非法时返回 null 并由调用方报错。
 */
internal fun validateKeyRef(raw: String): String? {
    val trimmed = raw.trim()
    if (!isVaultReference(trimmed)) return null
    val key = normalizeVaultRefKey(trimmed) ?: return null
    return "$$" + key
}

internal fun keyRefRejected(): List<UIMessagePart.Text> = providerErr(
    error = ToolErrors.INVALID_ARGUMENT,
    message = "api_key_ref must be a vault reference like '\$\$MY_KEY'; plaintext keys are never accepted",
    hint = "Store the key in the credential vault first, then pass '\$\$NAME'. " +
        "Leave the field out to keep the current stored value unchanged.",
)

/** 解析 custom_headers 参数：[{name, value}]；值可含 $$引用或 Bearer $$引用。 */
internal fun parseCustomHeaders(element: JsonElement?): List<CustomHeader>? {
    val array = (element as? JsonArray) ?: return null
    return array.mapNotNull { item ->
        val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
        val name = obj.optString("name")?.trim().orEmpty()
        val value = obj.optString("value") ?: return@mapNotNull null
        if (name.isEmpty()) null else CustomHeader(name = name, value = value)
    }
}

/** 解析 custom_bodies 参数：[{key, value}]，value 任意 JSON。 */
internal fun parseCustomBodies(element: JsonElement?): List<CustomBody>? {
    val array = (element as? JsonArray) ?: return null
    return array.mapNotNull { item ->
        val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
        val key = obj.optString("key")?.trim().orEmpty()
        val value = obj["value"] ?: return@mapNotNull null
        if (key.isEmpty()) null else CustomBody(key = key, value = value)
    }
}

/**
 * 解析 balance 参数（部分编辑）：只改给出的字段，未给的保持原值。
 * headers/body 值可含 {{apiKey}} / {{baseUrl}} 模板或 $$引用。
 */
internal fun parseBalanceOption(element: JsonElement?, current: BalanceOption): BalanceOption? {
    val obj = (element as? JsonObject) ?: return null
    val fields = (obj["fields"] as? JsonArray)?.mapNotNull { item ->
        val field = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
        BalanceField(
            label = field.optString("label").orEmpty(),
            path = field.optString("path").orEmpty(),
            unit = field.optString("unit").orEmpty(),
            suffix = field.optString("suffix").orEmpty(),
        )
    }
    val method = obj.optString("method")?.trim()?.uppercase()
    return current.copy(
        enabled = obj.optBoolean("enabled") ?: current.enabled,
        apiPath = obj.optString("api_path") ?: current.apiPath,
        resultPath = obj.optString("result_path") ?: current.resultPath,
        fields = fields ?: current.fields,
        method = if (method == "GET" || method == "POST") method else current.method,
        headers = parseCustomHeaders(obj["headers"]) ?: current.headers,
        body = obj.optString("body") ?: current.body,
    )
}

/** 把更新后的提供商写回 settings（按 id 替换），返回新 settings。 */
internal fun Settings.withProviderUpdated(updated: ProviderSetting): Settings =
    copy(providers = providers.map { if (it.id == updated.id) updated else it })

/** Record a provider/favorite snapshot and refuse to restore it over newer state. */
internal fun recordProviderUndo(
    settingsStore: SettingsStore,
    label: String,
    previous: ProviderSetting?,
    after: ProviderSetting?,
    conversationId: Uuid? = null,
    favoritesBefore: List<Uuid>? = null,
    favoritesAfter: List<Uuid>? = null,
) {
    val providerId = previous?.id ?: after?.id ?: return
    require((favoritesBefore == null) == (favoritesAfter == null))
    ConfigUndoStore.record(
        label = label,
        conversationId = conversationId,
        canUndo = {
            val current = settingsStore.settingsFlow.first()
            current.providers.firstOrNull { it.id == providerId } == after &&
                (favoritesAfter == null || current.favoriteModels == favoritesAfter)
        },
    ) {
        settingsStore.updateOrThrow { current ->
            if (current.providers.firstOrNull { it.id == providerId } != after ||
                (favoritesAfter != null && current.favoriteModels != favoritesAfter)
            ) {
                throw ConfigUndoConflictException()
            }
            val providers = when {
                previous == null -> current.providers.filterNot { it.id == providerId }
                current.providers.any { it.id == providerId } ->
                    current.providers.map { if (it.id == providerId) previous else it }
                else -> current.providers + previous
            }
            current.copy(
                providers = providers,
                favoriteModels = favoritesBefore ?: current.favoriteModels,
            )
        }
    }
}

/** 端点类字段写入（敏感面）：只改给出的字段，不支持的类型字段忽略并在结果里报未应用。 */
internal data class EndpointUpdate(val provider: ProviderSetting, val applied: List<String>, val ignored: List<String>)

private data class EndpointFields(
    val baseUrl: String?,
    val chatPath: String?,
    val responsesPath: String?,
    val useResponseApi: Boolean?,
    val vertexAI: Boolean?,
    val location: String?,
    val projectId: String?,
)

private fun endpointFields(params: JsonObject): EndpointFields {
    fun str(key: String): String? = params.optString(key)?.trim()?.takeIf { it.isNotEmpty() }
    return EndpointFields(
        baseUrl = str("base_url"),
        chatPath = str("chat_completions_path"),
        responsesPath = str("responses_path"),
        useResponseApi = params.optBoolean("use_response_api"),
        vertexAI = params.optBoolean("vertex_ai"),
        location = str("location"),
        projectId = str("project_id"),
    )
}

private fun withEndpointFields(provider: ProviderSetting, f: EndpointFields): ProviderSetting = when (provider) {
    is ProviderSetting.OpenAI -> provider.copy(
        baseUrl = f.baseUrl ?: provider.baseUrl,
        chatCompletionsPath = f.chatPath ?: provider.chatCompletionsPath,
        responsesPath = f.responsesPath ?: provider.responsesPath,
        useResponseApi = f.useResponseApi ?: provider.useResponseApi,
    )
    is ProviderSetting.Google -> provider.copy(
        baseUrl = f.baseUrl ?: provider.baseUrl,
        vertexAI = f.vertexAI ?: provider.vertexAI,
        location = f.location ?: provider.location,
        projectId = f.projectId ?: provider.projectId,
    )
    is ProviderSetting.Claude -> provider.copy(baseUrl = f.baseUrl ?: provider.baseUrl)
    is ProviderSetting.DeepSeek -> provider.copy(
        baseUrl = f.baseUrl ?: provider.baseUrl,
        chatCompletionsPath = f.chatPath ?: provider.chatCompletionsPath,
    )
    is ProviderSetting.Backend -> provider.copy(baseUrl = f.baseUrl ?: provider.baseUrl)
    else -> provider
}

/** 各端点字段对该提供商类型是否可应用：(字段名, 是否给出, 是否支持)。 */
private fun endpointSupport(provider: ProviderSetting, f: EndpointFields): List<Triple<String, Boolean, Boolean>> {
    val isOpenAi = provider is ProviderSetting.OpenAI
    val isGoogle = provider is ProviderSetting.Google
    val supportsBase = isOpenAi || isGoogle || provider is ProviderSetting.Claude ||
        provider is ProviderSetting.DeepSeek || provider is ProviderSetting.Backend
    return listOf(
        Triple("base_url", f.baseUrl != null, supportsBase),
        Triple(
            "chat_completions_path", f.chatPath != null,
            isOpenAi || provider is ProviderSetting.DeepSeek,
        ),
        Triple("responses_path", f.responsesPath != null, isOpenAi),
        Triple("use_response_api", f.useResponseApi != null, isOpenAi),
        Triple("vertex_ai", f.vertexAI != null, isGoogle),
        Triple("location", f.location != null, isGoogle),
        Triple("project_id", f.projectId != null, isGoogle),
    )
}

internal fun applyEndpointUpdate(provider: ProviderSetting, params: JsonObject): EndpointUpdate {
    val fields = endpointFields(params)
    val support = endpointSupport(provider, fields)
    val applied = support.filter { it.second && it.third }.map { it.first }
    val ignored = support.filter { it.second && !it.third }.map { it.first }
    return EndpointUpdate(withEndpointFields(provider, fields), applied, ignored)
}

/** 钥匙引用写入（敏感面）：只写 $$引用；不支持钥匙的类型返回 null。 */
internal fun applyKeyRef(provider: ProviderSetting, keyRef: String): ProviderSetting? = when (provider) {
    is ProviderSetting.OpenAI -> provider.copy(apiKey = keyRef)
    is ProviderSetting.Google -> provider.copy(apiKey = keyRef)
    is ProviderSetting.Claude -> provider.copy(apiKey = keyRef)
    is ProviderSetting.DeepSeek -> provider.copy(apiKey = keyRef)
    else -> null
}

/** 新建提供商（敏感面）：类型限可由端点+引用构建的五类，订阅类走登录流程不在此建。 */
internal fun buildNewProvider(type: String, name: String, params: JsonObject): ProviderSetting? {
    val baseUrl = params.optString("base_url")?.trim()?.takeIf { it.isNotEmpty() }
    val keyRef = params.optString("api_key_ref")?.let { validateKeyRef(it) }.orEmpty()
    return when (type.lowercase()) {
        "openai" -> ProviderSetting.OpenAI(
            name = name,
            apiKey = keyRef,
            baseUrl = baseUrl ?: "https://api.openai.com/v1",
        )
        "google" -> ProviderSetting.Google(
            name = name,
            apiKey = keyRef,
            baseUrl = baseUrl ?: "https://generativelanguage.googleapis.com/v1beta",
        )
        "claude" -> ProviderSetting.Claude(
            name = name,
            apiKey = keyRef,
            baseUrl = baseUrl ?: "https://api.anthropic.com/v1",
        )
        "deepseek" -> ProviderSetting.DeepSeek(
            name = name,
            apiKey = keyRef,
            baseUrl = baseUrl ?: "https://api.deepseek.com/v1",
        )
        "backend" -> ProviderSetting.Backend(name = name, baseUrl = baseUrl.orEmpty())
        else -> null
    }
}

/** 参数 schema 片段：字符串字段。 */
internal fun stringParam(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

internal fun boolParam(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

internal fun intParam(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

/** 参数 schema 片段：数组字段（带 items，工具 schema 校验要求）。 */
internal fun arrayParam(description: String, itemType: String = "string"): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", buildJsonObject { put("type", itemType) })
}

/** 读取字符串数组参数（模型 id 列表等）。 */
internal fun JsonObject.optStringArray(key: String): List<String>? =
    (this[key] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }?.filter { it.isNotEmpty() }

internal fun JsonObject.optIntOrNull(key: String): Int? = optInt(key)
