package me.rerere.rikkahub.data.datastore.migration

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "SettingsJsonMigrator"

/**
 * 对备份文件中的 settings.json 应用与 DataStore migration 相同的迁移逻辑。
 *
 * DataStore migration 作用于分散的 key-value 存储，而备份文件中的 settings.json
 * 是整个 [me.rerere.rikkahub.data.datastore.Settings] 对象的序列化结果。
 * 此工具类负责在反序列化前对旧格式的 JSON 执行等价的迁移操作。
 */
object SettingsJsonMigrator {

    /**
     * 对 settings JSON 字符串依次应用所有版本的迁移。
     * 若发生异常则返回原始 JSON，不中断恢复流程。
     */
    fun migrate(settingsJson: String): String {
        return runCatching {
            val root = JsonInstant.parseToJsonElement(settingsJson).jsonObject.toMutableMap()

            // V0: 兼容导入含整包加密 providers 字符串的旧版备份 JSON
            (root["providers"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.let { raw ->
                val trimmed = raw.trimStart { it.isWhitespace() || it == '\uFEFF' }
                val jsonText = if (trimmed.startsWith("[")) {
                    trimmed
                } else {
                    me.rerere.rikkahub.data.datastore.ProviderCredentialCipher.decrypt(trimmed)
                        ?.trimStart { it.isWhitespace() || it == '\uFEFF' }
                        ?.takeIf { it.startsWith("[") }
                }
                if (jsonText != null) {
                    runCatching { JsonInstant.parseToJsonElement(jsonText) as? JsonArray }
                        .getOrNull()
                        ?.let { root["providers"] = it }
                }
            }

            // V1: 修复 mcpServers 中全限定类名的 type 字段
            root["mcpServers"]?.let { element ->
                val migrated = migrateMcpServersJson(JsonInstant.encodeToString(element))
                root["mcpServers"] = JsonInstant.parseToJsonElement(migrated)
            }

            // V2: 修复 assistants 中 UIMessagePart 的 type 字段。失败时保留
            // 原值并明确记日志：恢复流程继续走，后续解码对坏数据照常报错，
            // 不把未迁移的数据冒充已迁移。
            root["assistants"]?.let { element ->
                migrateAssistantsJsonResult(JsonInstant.encodeToString(element))
                    .onSuccess { migrated ->
                        root["assistants"] = JsonInstant.parseToJsonElement(migrated)
                    }
                    .onFailure {
                        AppLog.e(TAG, "V2 assistants migration failed; keeping original", it)
                    }
            }

            // V3: 将 assistants 中内嵌的 quickMessages 提取为全局 quickMessages。
            // 失败口径同 V2：保留原值、明确记日志，不冒充已迁移。
            root["assistants"]?.let { element ->
                val v3 = migrateAssistantsQuickMessagesResult(
                    JsonInstant.encodeToString(element)
                ).onFailure {
                    AppLog.e(TAG, "V3 quickMessages migration failed; keeping original", it)
                }.getOrNull()
                if (v3 != null) {
                    val (migratedAssistants, extractedQuickMessages) = v3
                    root["assistants"] = JsonInstant.parseToJsonElement(migratedAssistants)

                    if (extractedQuickMessages.isNotEmpty()) {
                        val existing = root["quickMessages"]
                        val existingArray = existing?.let {
                            runCatching { JsonInstant.parseToJsonElement(JsonInstant.encodeToString(it)) as? JsonArray }.getOrNull()
                        } ?: JsonArray(emptyList())
                        val existingIds = existingArray.mapNotNull {
                            (it as? JsonObject)?.get("id")?.toString()?.trim('"')
                        }.toSet()
                        val merged = JsonArray(
                            existingArray + extractedQuickMessages.filter { e ->
                                val id = (e as? JsonObject)?.get("id")?.toString()?.trim('"')
                                id != null && id !in existingIds
                            }
                        )
                        root["quickMessages"] = merged
                    }
                }
            }

            // V4/V5: the previous migration encoded the old model-dependent default as 2k.
            // Remove only that legacy value. A missing/null field means the new 1%-of-context
            // default and must remain unset so it can adapt to the active model.
            if (root["contextCompactionTargetTokensK"]?.toString() == "2") {
                root["contextCompactionTargetTokensK"] = JsonNull
            }

            migrateWriteTextFileSplit(root)

            JsonInstant.encodeToString(JsonObject(root))
        }.onFailure {
            AppLog.e(TAG, "migrate: Failed to migrate settings JSON, using original", it)
        }.getOrDefault(settingsJson)
    }

    /** V6: write_text_file split out of the Download group; expand stored
     * lists that had download so the tool stays enabled. */
    private fun migrateWriteTextFileSplit(root: MutableMap<String, kotlinx.serialization.json.JsonElement>) {
        root["assistants"]?.let { element ->
            expandWriteTextFileInToolLists(JsonInstant.encodeToString(element), "localTools")
                ?.let { root["assistants"] = JsonInstant.parseToJsonElement(it) }
        }
        root["localMcpProfiles"]?.let { element ->
            expandWriteTextFileInToolLists(JsonInstant.encodeToString(element), "allowedTools")
                ?.let { root["localMcpProfiles"] = JsonInstant.parseToJsonElement(it) }
        }
    }
}
