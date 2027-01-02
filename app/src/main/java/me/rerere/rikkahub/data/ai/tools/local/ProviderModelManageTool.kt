package me.rerere.rikkahub.data.ai.tools.local

import kotlin.uuid.Uuid

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optDouble
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.ui.components.ai.ModelKind
import me.rerere.rikkahub.ui.components.ai.modelKind

/**
 * 提供商模型整理工具（会话级授权）：拉远端列表、开关选择（加入/移出已选）、
 * 参数编辑、收藏与排序。模型本身没有 enabled 字段，开关的实际形态就是在不在已选列表里，
 * 与选择器 UI 同一口径。批量动作按 [ModelKind] 过滤，复用徽标同一份判定。
 */
fun manageProviderModelTool(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
    conversationId: Uuid? = null,
): Tool = Tool(
    name = "manage_provider_model",
    description = """
        Organize a provider's selected models: fetch_remote lists remote models (not yet selected marked), add/remove selects or deselects models by model_id, edit changes display name/type/modalities/abilities/custom headers/custom bodies/context length/prices, favorite toggles favorites, move reorders. Bulk: add_by_kind / remove_by_kind with kind chat|image|video|live_voice|music|embedding|translation|robotics|decision|transcription|tts (remove_by_kind works on selected, add_by_kind fetches remote first). Inspect first with diagnostics kind=models; verify a model with test_model after adding. Custom header values may contain a vault reference token; plaintext keys are never needed here.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", stringParam("fetch_remote | add | remove | edit | favorite | move | add_by_kind | remove_by_kind"))
                put("provider", stringParam("Provider name (exact) or uuid."))
                put("model_id", stringParam("add/remove/edit/favorite/move: model id, uuid or display name."))
                put("model_ids", arrayParam("add/remove: several model ids at once."))
                put("kind", stringParam("add_by_kind/remove_by_kind: model kind filter."))
                put("limit", intParam("fetch_remote: max remote models to return (default 100, 0 = all)."))
                put("display_name", stringParam("add/edit: display name."))
                put("type", stringParam("add/edit: CHAT | IMAGE | VIDEO | EMBEDDING"))
                put("input_modalities", arrayParam("add/edit: subset of TEXT, IMAGE, VIDEO."))
                put("output_modalities", arrayParam("add/edit: subset of TEXT, IMAGE, VIDEO."))
                put("abilities", arrayParam("add/edit: subset of TOOL, REASONING."))
                put("custom_headers", arrayParam("add/edit: full replacement [{name, value}]; values may contain a vault reference token.", "object"))
                put("custom_bodies", arrayParam("add/edit: full replacement [{key, value}] merged into request bodies, e.g. temperature.", "object"))
                put("context_length", intParam("add/edit: context length in tokens."))
                put("favorite", boolParam("favorite: target state; omit to flip."))
                put("to_index", intParam("move: target position in the selected list (0-based)."))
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
            "fetch_remote" -> fetchRemote(providerManager, provider, params)
            "add" -> addModels(settingsStore, provider, params, conversationId)
            "remove" -> removeModels(settingsStore, settings, provider, params, conversationId)
            "edit" -> editModel(settingsStore, provider, params, conversationId)
            "favorite" -> favoriteModel(settingsStore, settings, provider, params, conversationId)
            "move" -> moveModel(settingsStore, provider, params, conversationId)
            "add_by_kind" -> addByKind(settingsStore, providerManager, provider, params, conversationId)
            "remove_by_kind" -> removeByKind(settingsStore, settings, provider, params, conversationId)
            else -> providerErr(
                ToolErrors.INVALID_ARGUMENT,
                "unknown action '$action'",
                "action must be fetch_remote, add, remove, edit, favorite, move, add_by_kind or remove_by_kind.",
            )
        }
    },
)

private fun modelSummaryJson(model: Model, selected: Boolean, favorite: Boolean): JsonObject = buildJsonObject {
    put("uuid", model.id.toString())
    put("model_id", model.modelId)
    put("display_name", model.displayName)
    put("type", model.type.name)
    put("kind", model.modelKind().name.lowercase())
    put("selected", selected)
    put("favorite", favorite)
}

private fun findModel(provider: ProviderSetting, query: String): Model? =
    provider.models.firstOrNull {
        it.modelId == query || it.id.toString().equals(query, ignoreCase = true) ||
            it.displayName.equals(query, ignoreCase = true)
    }

private fun modelIdsOf(params: JsonObject): List<String> {
    val many = params.optStringArray("model_ids").orEmpty()
    val single = params.optString("model_id")?.trim()?.takeIf { it.isNotEmpty() }
    return (many + listOfNotNull(single)).distinct()
}

private fun kindOf(params: JsonObject): ModelKind? {
    val raw = params.optString("kind")?.trim()?.uppercase() ?: return null
    return runCatching { ModelKind.valueOf(raw) }.getOrNull()
}

private suspend fun fetchRemote(
    providerManager: ProviderManager,
    provider: ProviderSetting,
    params: JsonObject,
): List<UIMessagePart.Text> {
    val remote = runCatching {
        providerManager.getProviderByType(provider).listModels(provider)
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        return providerErr(
            ToolErrors.TOOL_FAILED,
            "fetching remote models for '${provider.name}' failed: ${e.message}",
            "Check endpoint and key reference (manage_provider_sensitive), then retry.",
        )
    }
    val selectedIds = provider.models.map { it.modelId }.toSet()
    val limit = (params.optInt("limit") ?: 100).coerceIn(0, 2000)
    val shown = if (limit > 0) remote.take(limit) else remote
    return providerOk(buildJsonObject {
        put("ok", true)
        put("provider", provider.name)
        put("remote_count", remote.size)
        put("selected_count", provider.models.size)
        put("models", buildJsonArray {
            shown.forEach { add(modelSummaryJson(it, it.modelId in selectedIds, false)) }
        })
        if (shown.size < remote.size) put("truncated", remote.size - shown.size)
    })
}

/** 按参数构造/更新模型字段（add 与 edit 共用，部分编辑）。 */
private fun applyModelParams(base: Model, params: JsonObject): Model {
    val type = params.optString("type")?.trim()?.uppercase()
        ?.let { runCatching { ModelType.valueOf(it) }.getOrNull() }
    fun modalities(key: String): List<Modality>? = params.optStringArray(key)
        ?.mapNotNull { runCatching { Modality.valueOf(it.uppercase()) }.getOrNull() }
        ?.takeIf { it.isNotEmpty() }
    val abilities = params.optStringArray("abilities")
        ?.mapNotNull { runCatching { ModelAbility.valueOf(it.uppercase()) }.getOrNull() }
    return base.copy(
        displayName = params.optString("display_name")?.trim()?.takeIf { it.isNotEmpty() } ?: base.displayName,
        type = type ?: base.type,
        inputModalities = modalities("input_modalities") ?: base.inputModalities,
        outputModalities = modalities("output_modalities") ?: base.outputModalities,
        abilities = abilities ?: base.abilities,
        customHeaders = if (params.containsKey("custom_headers")) {
            parseCustomHeaders(params["custom_headers"]) ?: base.customHeaders
        } else {
            base.customHeaders
        },
        customBodies = if (params.containsKey("custom_bodies")) {
            parseCustomBodies(params["custom_bodies"]) ?: base.customBodies
        } else {
            base.customBodies
        },
        contextLength = params.optInt("context_length") ?: base.contextLength,
        pricePromptPerToken = params.optDouble("price_prompt_per_token") ?: base.pricePromptPerToken,
        priceCompletionPerToken = params.optDouble("price_completion_per_token") ?: base.priceCompletionPerToken,
    )
}

private suspend fun addModels(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val ids = modelIdsOf(params)
    if (ids.isEmpty()) {
        return providerErr(ToolErrors.INVALID_ARGUMENT, "model_id or model_ids is required for add")
    }
    var updated = provider
    val added = mutableListOf<String>()
    val skipped = mutableListOf<String>()
    ids.forEach { id ->
        if (updated.models.any { it.modelId == id }) {
            skipped += id
        } else {
            val model = applyModelParams(Model(modelId = id, displayName = id), params)
            updated = updated.addModel(model)
            added += id
        }
    }
    settingsStore.update { it.withProviderUpdated(updated) }
    if (updated != provider) {
        recordProviderUndo(settingsStore, "manage_provider_model: ${provider.name}", provider, updated, conversationId)
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("added", JsonArray(added.map { JsonPrimitive(it) }))
        put("already_selected", JsonArray(skipped.map { JsonPrimitive(it) }))
        put("selected_count", updated.models.size)
    })
}

private suspend fun removeModels(
    settingsStore: SettingsStore,
    settings: Settings,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val ids = modelIdsOf(params)
    if (ids.isEmpty()) {
        return providerErr(ToolErrors.INVALID_ARGUMENT, "model_id or model_ids is required for remove")
    }
    var updated = provider
    val removed = mutableListOf<Model>()
    val missing = mutableListOf<String>()
    ids.forEach { id ->
        val model = findModel(updated, id)
        if (model == null) {
            missing += id
        } else {
            updated = updated.delModel(model)
            removed += model
        }
    }
    var favoritesBefore: List<Uuid>? = null
    var favoritesAfter: List<Uuid>? = null
    settingsStore.update { current ->
        favoritesBefore = current.favoriteModels
        val nextFavorites = current.favoriteModels.filter { fav -> removed.none { it.id == fav } }
        favoritesAfter = nextFavorites
        current.withProviderUpdated(updated).copy(favoriteModels = nextFavorites)
    }
    if (updated != provider) {
        recordProviderUndo(
            settingsStore,
            "manage_provider_model: ${provider.name}",
            provider,
            updated,
            conversationId,
            checkNotNull(favoritesBefore),
            checkNotNull(favoritesAfter),
        )
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("removed", JsonArray(removed.map { JsonPrimitive(it.modelId) }))
        put("not_selected", JsonArray(missing.map { JsonPrimitive(it) }))
        put("selected_count", updated.models.size)
        put("favorites_before", settings.favoriteModels.size)
    })
}

private suspend fun editModel(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val query = params.optString("model_id")?.trim().orEmpty()
    val model = findModel(provider, query)
        ?: return providerErr(
            ToolErrors.NOT_FOUND,
            "model '$query' is not selected in '${provider.name}'",
            "Add it first with action=add, or list selected models via diagnostics kind=models.",
        )
    val edited = applyModelParams(model, params)
    val updated = provider.editModel(edited)
    settingsStore.update { it.withProviderUpdated(updated) }
    if (updated != provider) {
        recordProviderUndo(settingsStore, "manage_provider_model: ${provider.name}", provider, updated, conversationId)
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("model", modelSummaryJson(edited, selected = true, favorite = false))
        put("custom_header_keys", buildJsonArray {
            edited.customHeaders.forEach { add(JsonPrimitive(it.name)) }
        })
        put("custom_body_keys", buildJsonArray {
            edited.customBodies.forEach { add(JsonPrimitive(it.key)) }
        })
        val contextLength = edited.contextLength
        if (contextLength == null) put("context_length", JsonNull) else put("context_length", contextLength)
    })
}

private suspend fun favoriteModel(
    settingsStore: SettingsStore,
    settings: Settings,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val query = params.optString("model_id")?.trim().orEmpty()
    val model = findModel(provider, query)
        ?: return providerErr(ToolErrors.NOT_FOUND, "model '$query' is not selected in '${provider.name}'")
    val target = params.optBoolean("favorite") ?: (model.id !in settings.favoriteModels)
    var favoritesBefore: List<Uuid>? = null
    var favoritesAfter: List<Uuid>? = null
    settingsStore.update { current ->
        favoritesBefore = current.favoriteModels
        val nextFavorites = if (target) {
            (current.favoriteModels + model.id).distinct()
        } else {
            current.favoriteModels - model.id
        }
        favoritesAfter = nextFavorites
        current.copy(favoriteModels = nextFavorites)
    }
    if (favoritesBefore != favoritesAfter) {
        recordProviderUndo(
            settingsStore,
            "manage_provider_model: ${provider.name}",
            provider,
            provider,
            conversationId,
            checkNotNull(favoritesBefore),
            checkNotNull(favoritesAfter),
        )
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("model", modelSummaryJson(model, selected = true, favorite = target))
    })
}

private suspend fun moveModel(
    settingsStore: SettingsStore,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val query = params.optString("model_id")?.trim().orEmpty()
    val model = findModel(provider, query)
        ?: return providerErr(ToolErrors.NOT_FOUND, "model '$query' is not selected in '${provider.name}'")
    val to = params.optInt("to_index")
        ?: return providerErr(ToolErrors.INVALID_ARGUMENT, "to_index is required for move")
    val from = provider.models.indexOfFirst { it.id == model.id }
    val target = to.coerceIn(0, provider.models.lastIndex)
    val updated = provider.moveMove(from, target)
    settingsStore.update { it.withProviderUpdated(updated) }
    if (updated != provider) {
        recordProviderUndo(settingsStore, "manage_provider_model: ${provider.name}", provider, updated, conversationId)
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("model_id", model.modelId)
        put("from_index", from)
        put("to_index", target)
    })
}

private suspend fun addByKind(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val kind = kindOf(params)
        ?: return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "kind is required and must be a known model kind",
            "kind: chat, image, video, live_voice, music, embedding, translation, robotics, decision, transcription, tts.",
        )
    val remote = runCatching {
        providerManager.getProviderByType(provider).listModels(provider)
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        return providerErr(
            ToolErrors.TOOL_FAILED,
            "fetching remote models for '${provider.name}' failed: ${e.message}",
            "Check endpoint and key reference (manage_provider_sensitive), then retry.",
        )
    }
    var updated = provider
    val added = mutableListOf<String>()
    remote.filter { it.modelKind() == kind }.forEach { model ->
        if (updated.models.none { it.modelId == model.modelId }) {
            updated = updated.addModel(model)
            added += model.modelId
        }
    }
    settingsStore.update { it.withProviderUpdated(updated) }
    if (updated != provider) {
        recordProviderUndo(settingsStore, "manage_provider_model: ${provider.name}", provider, updated, conversationId)
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("kind", kind.name.lowercase())
        put("added", JsonArray(added.map { JsonPrimitive(it) }))
        put("selected_count", updated.models.size)
    })
}

private suspend fun removeByKind(
    settingsStore: SettingsStore,
    settings: Settings,
    provider: ProviderSetting,
    params: JsonObject,
    conversationId: Uuid?,
): List<UIMessagePart.Text> {
    val kind = kindOf(params)
        ?: return providerErr(
            ToolErrors.INVALID_ARGUMENT,
            "kind is required and must be a known model kind",
            "kind: chat, image, video, live_voice, music, embedding, translation, robotics, decision, transcription, tts.",
        )
    val removed = provider.models.filter { it.modelKind() == kind }
    var updated = provider
    removed.forEach { updated = updated.delModel(it) }
    var favoritesBefore: List<Uuid>? = null
    var favoritesAfter: List<Uuid>? = null
    settingsStore.update { current ->
        favoritesBefore = current.favoriteModels
        val nextFavorites = current.favoriteModels.filter { fav -> removed.none { it.id == fav } }
        favoritesAfter = nextFavorites
        current.withProviderUpdated(updated).copy(favoriteModels = nextFavorites)
    }
    if (updated != provider) {
        recordProviderUndo(
            settingsStore,
            "manage_provider_model: ${provider.name}",
            provider,
            updated,
            conversationId,
            checkNotNull(favoritesBefore),
            checkNotNull(favoritesAfter),
        )
    }
    return providerOk(buildJsonObject {
        put("ok", true)
        put("kind", kind.name.lowercase())
        put("removed", JsonArray(removed.map { JsonPrimitive(it.modelId) }))
        put("selected_count", updated.models.size)
        put("favorites_before", settings.favoriteModels.size)
    })
}
