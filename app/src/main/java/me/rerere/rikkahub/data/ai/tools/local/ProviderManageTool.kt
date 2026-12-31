package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ConfigUndoStore
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.SettingsStore

/**
 * 提供商整理工具（普通面，会话级授权）：改名、开关、自定义头、余额配置与余额测试。
 *
 * 端点、钥匙引用、新建与删除不在这里，走 [manageProviderSensitiveTool] 逐次确认——
 * 审批分级按工具名判定，敏感动作拆开才能既给普通整理会话级便利、又不让删除搭便车。
 * 钥匙明文永不进参数：本工具不接受任何 key 字段。
 */
fun manageProviderTool(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
): Tool = Tool(
    name = "manage_provider",
    description = """
        Organize an existing provider: rename, enable/disable, set provider custom headers, configure balance query, or test balance. Partial edit: only fields you pass change. First inspect with diagnostics kind=models. Endpoint changes, key references, creation and deletion are in manage_provider_sensitive (per-call approval). Keys are never accepted here; stored keys stay untouched. After changes, verify with test_model.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", stringParam("update | toggle_enabled | test_balance"))
                put("provider", stringParam("Provider name (exact) or uuid."))
                put("name", stringParam("update only: new provider name."))
                put("enabled", boolParam("update/toggle_enabled: target enabled state. toggle_enabled without it flips."))
                put("custom_headers", arrayParam("update only: full replacement list of {name, value}; values may contain a vault reference token. Empty array clears.", "object"))
                put("balance", buildJsonObject {
                    put("type", "object")
                    put(
                        "description",
                        "update only: partial balance config {enabled, api_path, method GET|POST, result_path, fields:[{label,path,unit,suffix}], headers:[{name,value}], body}. Templates for the provider base url and key are supported in api_path/headers/body.",
                    )
                })
            },
            required = listOf("action", "provider"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val params = input.jsonObjectOrNull ?: JsonObject(emptyMap())
        val action = params.optString("action")?.trim()?.lowercase().orEmpty()
        val query = params.optString("provider")?.trim().orEmpty()
        if (query.isEmpty()) {
            return@Tool providerErr(ToolErrors.INVALID_ARGUMENT, "provider is required")
        }
        val settings = settingsStore.settingsFlow.first()
        val provider = resolveProvider(settings, query)
            ?: return@Tool providerNotFound(query, settings)
        when (action) {
            "update" -> updateProvider(settingsStore, provider, params)
            "toggle_enabled" -> toggleProvider(settingsStore, provider, params)
            "test_balance" -> testProviderBalance(providerManager, provider)
            else -> providerErr(
                ToolErrors.INVALID_ARGUMENT,
                "unknown action '$action'",
                "action must be update, toggle_enabled or test_balance. " +
                    "Create/delete/endpoint/key reference: use manage_provider_sensitive.",
            )
        }
    },
)

/**
 * 配置撤销快照：写入前存旧提供商对象（内存态，不落盘），顶栏清单可一键恢复。
 * 恢复时按 id 替换当前条目；条目已被删则重新加回。
 */
private fun recordProviderUndo(
    settingsStore: SettingsStore,
    label: String,
    previous: ProviderSetting?,
    createdId: kotlin.uuid.Uuid? = null,
) {
    ConfigUndoStore.record(label) {
        settingsStore.update { settings ->
            when {
                previous != null && settings.providers.any { it.id == previous.id } ->
                    settings.copy(
                        providers = settings.providers.map {
                            if (it.id == previous.id) previous else it
                        },
                    )
                previous != null ->
                    settings.copy(providers = settings.providers + previous)
                createdId != null ->
                    settings.copy(providers = settings.providers.filter { it.id != createdId })
                else -> settings
            }
        }
    }
}

private suspend fun updateProvider(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    val newName = params.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
    val enabled = params.optBoolean("enabled")
    val headers = if (params.containsKey("custom_headers")) {
        parseCustomHeaders(params["custom_headers"])
            ?: return providerErr(ToolErrors.INVALID_ARGUMENT, "custom_headers must be an array of {name, value}")
    } else {
        null
    }
    val balance = if (params.containsKey("balance")) {
        parseBalanceOption(params["balance"], provider.balanceOption)
            ?: return providerErr(ToolErrors.INVALID_ARGUMENT, "balance must be an object")
    } else {
        null
    }
    val nothingToUpdate = listOf(newName, enabled, headers, balance).all { it == null }
    if (nothingToUpdate) {
        return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "nothing to update",
            "Pass at least one of name, enabled, custom_headers, balance.",
        )
    }
    val updated = provider.copyProvider(
        name = newName ?: provider.name,
        enabled = enabled ?: provider.enabled,
        customHeaders = headers ?: provider.customHeaders,
        balanceOption = balance ?: provider.balanceOption,
    )
    recordProviderUndo(settingsStore, "manage_provider: ${provider.name}", provider)
    recordProviderUndo(settingsStore, "manage_provider_sensitive: ${provider.name}", provider)
    settingsStore.update { it.withProviderUpdated(updated) }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("provider", providerSummaryJson(updated))
    })
}

private suspend fun toggleProvider(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    val target = params.optBoolean("enabled") ?: !provider.enabled
    val updated = provider.copyProvider(enabled = target)
    recordProviderUndo(settingsStore, "manage_provider: ${provider.name}", provider)
    settingsStore.update { it.withProviderUpdated(updated) }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("provider", providerSummaryJson(updated))
    })
}

private suspend fun testProviderBalance(
    providerManager: ProviderManager,
    provider: ProviderSetting,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    if (!provider.balanceOption.enabled) {
        return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "balance query is not enabled for '${provider.name}'",
            "Configure it first with manage_provider action=update and balance.enabled=true.",
        )
    }
    val result = runCatching {
        providerManager.getProviderByType(provider).getBalance(provider)
    }
    return result.fold(
        onSuccess = { balance ->
            providerOk(buildJsonObject {
                put("ok", true)
                put("provider", provider.name)
                put("balance", balance)
            })
        },
        onFailure = { e ->
            if (e is CancellationException) throw e
            providerErr(
                ToolErrors.TOOL_FAILED,
                "balance query failed for '${provider.name}': ${e.message}",
                "Check balance api_path/method/fields, then retry. Endpoint or key changes go through manage_provider_sensitive.",
            )
        },
    )
}

/**
 * 提供商敏感面工具（逐次确认，不可会话级/持久放行）：
 * 新建、删除、改端点、改钥匙引用。钥匙只接受 `$$凭证名` 引用，明文拒绝；
 * 没入凭证库的存量值不读、不回显，留空即保持原样。
 */
fun manageProviderSensitiveTool(settingsStore: SettingsStore): Tool = Tool(
    name = "manage_provider_sensitive",
    description = """
        Sensitive provider operations, confirmed per call: create a provider (openai/google/claude/deepseek/backend), delete a provider, update endpoint fields (base_url, paths, use_response_api, vertex_ai, location, project_id), or set the key reference. api_key_ref accepts only a vault reference token; plaintext keys are rejected — store the key in the credential vault first. Omit api_key_ref to keep the stored value unchanged. Subscription providers (codex/grok/gemini_oauth/chatgpt) are created by their login flow, not here. Inspect first with diagnostics kind=models; verify after with test_model.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", stringParam("create | delete | update_endpoint | update_key_ref"))
                put("provider", stringParam("Existing provider name (exact) or uuid; for create, the new provider name."))
                put("type", stringParam("create only: openai | google | claude | deepseek | backend"))
                put("base_url", stringParam("create/update_endpoint: endpoint base url."))
                put("chat_completions_path", stringParam("update_endpoint: openai/deepseek chat path."))
                put("responses_path", stringParam("update_endpoint: openai responses path."))
                put("use_response_api", boolParam("update_endpoint: openai only."))
                put("vertex_ai", boolParam("update_endpoint: google only."))
                put("location", stringParam("update_endpoint: google vertex location."))
                put("project_id", stringParam("update_endpoint: google vertex project id."))
                put("api_key_ref", stringParam("create/update_key_ref: vault reference token only, never a plaintext key."))
            },
            required = listOf("action", "provider"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        val params = input.jsonObjectOrNull ?: JsonObject(emptyMap())
        val action = params.optString("action")?.trim()?.lowercase().orEmpty()
        val query = params.optString("provider")?.trim().orEmpty()
        if (query.isEmpty()) {
            return@Tool providerErr(ToolErrors.INVALID_ARGUMENT, "provider is required")
        }
        val settings = settingsStore.settingsFlow.first()
        when (action) {
            "create" -> createProvider(settingsStore, settings, query, params)
            "delete", "update_endpoint", "update_key_ref" -> {
                val provider = resolveProvider(settings, query)
                    ?: return@Tool providerNotFound(query, settings)
                when (action) {
                    "delete" -> deleteProvider(settingsStore, provider)
                    "update_endpoint" -> updateEndpoint(settingsStore, provider, params)
                    else -> updateKeyRef(settingsStore, provider, params)
                }
            }
            else -> providerErr(
                ToolErrors.INVALID_ARGUMENT,
                "unknown action '$action'",
                "action must be create, delete, update_endpoint or update_key_ref.",
            )
        }
    },
)

private suspend fun createProvider(
    settingsStore: SettingsStore,
    settings: me.rerere.rikkahub.data.datastore.Settings,
    name: String,
    params: JsonObject,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    val type = params.optString("type")?.trim()?.lowercase().orEmpty()
    if (params.containsKey("api_key_ref") && validateKeyRef(params.optString("api_key_ref").orEmpty()) == null) {
        return keyRefRejected()
    }
    if (settings.providers.any { it.name.equals(name, ignoreCase = true) }) {
        return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "a provider named '$name' already exists",
            "Pick a different name, or update the existing provider instead.",
        )
    }
    val created = buildNewProvider(type, name, params)
        ?: return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "unsupported provider type '$type'",
            "type must be openai, google, claude, deepseek or backend. " +
                "Subscription providers are created by their login flow in settings.",
        )
    recordProviderUndo(settingsStore, "manage_provider_sensitive: $name", null, created.id)
    settingsStore.update { it.copy(providers = it.providers + created) }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("provider", providerSummaryJson(created))
        put("next", "Add models with manage_provider_model action=fetch_remote, then verify with test_model.")
    })
}

private suspend fun deleteProvider(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    if (provider.builtIn) {
        return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "'${provider.name}' is a built-in provider and cannot be deleted",
            "Disable it instead with manage_provider action=toggle_enabled enabled=false.",
        )
    }
    recordProviderUndo(settingsStore, "manage_provider_sensitive: ${provider.name}", provider)
    settingsStore.update { settings ->
        settings.copy(
            providers = settings.providers.filter { it.id != provider.id },
            favoriteModels = settings.favoriteModels.filter { fav -> provider.models.none { it.id == fav } },
        )
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("deleted", provider.name)
        put("model_count", provider.models.size)
    })
}

private suspend fun updateEndpoint(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    val result = applyEndpointUpdate(provider, params)
    if (result.applied.isEmpty()) {
        return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "no endpoint field applied for type ${provider.providerKey}",
            "Pass a field this provider type supports (base_url, chat_completions_path, " +
                "responses_path, use_response_api, vertex_ai, location, project_id).",
        )
    }
    recordProviderUndo(settingsStore, "manage_provider_sensitive: ${provider.name}", provider)
    settingsStore.update { it.withProviderUpdated(result.provider) }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("applied", buildJsonArray { result.applied.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("ignored", buildJsonArray { result.ignored.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("provider", providerSummaryJson(result.provider))
    })
}

private suspend fun updateKeyRef(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
): List<me.rerere.ai.ui.UIMessagePart.Text> {
    val raw = params.optString("api_key_ref")?.trim().orEmpty()
    if (raw.isEmpty()) {
        return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "api_key_ref is required",
            "Pass a vault reference token, or omit this action to keep the stored value unchanged.",
        )
    }
    val keyRef = validateKeyRef(raw) ?: return keyRefRejected()
    val updated = applyKeyRef(provider, keyRef)
        ?: return providerErr(
            ToolErrors.UNSUPPORTED,
            "provider type ${provider.providerKey} has no api key field",
            "Subscription and on-device providers manage credentials through their own login flow.",
        )
    settingsStore.update { it.withProviderUpdated(updated) }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("provider", providerSummaryJson(updated))
    })
}
