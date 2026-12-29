package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.utils.JsonInstant

/**
 * write_text_file split out of the Download tool group into its own switch.
 * Installs that had Download enabled also had write_text_file, so expand
 * stored assistant tool lists and local MCP profiles once: wherever
 * "download" is present without "write_text_file", add the new option.
 * After this migration the two switches are independent.
 */
class PreferenceStoreV6Migration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val version = currentData[SettingsStore.VERSION]
        return version == null || version < 6
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        prefs[SettingsStore.ASSISTANTS]?.let { raw ->
            expandWriteTextFileInToolLists(raw, "localTools")?.let { prefs[SettingsStore.ASSISTANTS] = it }
        }
        prefs[SettingsStore.LOCAL_MCP_PROFILES]?.let { raw ->
            expandWriteTextFileInToolLists(raw, "allowedTools")?.let { prefs[SettingsStore.LOCAL_MCP_PROFILES] = it }
        }
        prefs[SettingsStore.VERSION] = 6
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() = Unit
}

/**
 * Expand every `<field>` tool-option list in a JSON array of objects
 * (assistants / MCP profiles). Returns the rewritten JSON, or null when
 * nothing changed or the input does not parse (callers keep the original;
 * a malformed list must not fail the whole settings migration).
 */
internal fun expandWriteTextFileInToolLists(rawJson: String, field: String): String? {
    val root = runCatching { JsonInstant.parseToJsonElement(rawJson) as? JsonArray }.getOrNull()
        ?: return null
    var changed = false
    val migrated = JsonArray(
        root.map { item ->
            val obj = item as? JsonObject ?: return@map item
            val tools = obj[field] as? JsonArray ?: return@map item
            val types = tools.mapNotNull { entry ->
                ((entry as? JsonObject)?.get("type") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
            }
            if ("download" !in types || "write_text_file" in types) {
                item
            } else {
                changed = true
                JsonObject(
                    obj + (field to JsonArray(tools + JsonObject(mapOf("type" to JsonPrimitive("write_text_file"))))),
                )
            }
        },
    )
    return if (changed) JsonInstant.encodeToString(migrated) else null
}
