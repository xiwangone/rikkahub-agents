package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull

private const val TAG = "PreferenceStoreV1Migration"

class PreferenceStoreV1Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val version = currentData[SettingsStore.VERSION]
        return version == null || version < 1
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()

        // 清理老的没有设置@SerialName的字段
        prefs[SettingsStore.MCP_SERVERS] = migrateMcpServersJson(prefs[SettingsStore.MCP_SERVERS] ?: "[]")

        // 更新版本
        prefs[SettingsStore.VERSION] = 1

        return prefs.toPreferences()
    }

    override suspend fun cleanUp() = Unit
}

/**
 * Rewrite legacy fully-qualified MCP transport type names to the short keys the
 * current deserializer expects.
 *
 * A stored value that is not a JSON array (or not JSON at all) can never decode
 * into a server list downstream: the settings read path decodes present values
 * fail-loud ([me.rerere.rikkahub.data.datastore.decodePersistedSetting]) and
 * MCP_SERVERS is excluded from quarantine, so passing such a value through
 * would only move the startup crash from this migration to the first settings
 * load. Reset it to an empty list instead and log the shape (never the value,
 * which may hold credentials).
 */
internal fun migrateMcpServersJson(json: String): String {
    return runCatching {
        val parsed = JsonInstant.parseToJsonElement(json)
        val root = parsed as? JsonArray ?: run {
            AppLog.w(
                TAG,
                "mcpServers value is not a JSON array " +
                    "(got ${parsed::class.simpleName}), resetting to []",
            )
            return@runCatching "[]"
        }
        val element = root.map { item ->
            val jsonObj = (item as? JsonObject)?.toMutableMap() ?: return@map item
            val type = jsonObj["type"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
            when (type) {
                "me.rerere.rikkahub.data.mcp.McpServerConfig.SseTransportServer" -> {
                    jsonObj["type"] = JsonPrimitive("sse")
                }

                "me.rerere.rikkahub.data.mcp.McpServerConfig.StreamableHTTPServer" -> {
                    jsonObj["type"] = JsonPrimitive("streamable_http")
                }
            }
            JsonObject(jsonObj)
        }
        JsonInstant.encodeToString(element)
    }.onFailure {
        AppLog.w(TAG, "migrateMcpServersJson failed, resetting mcpServers to []", it)
    }.getOrElse { "[]" }
}
