package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.rikkahub.utils.JsonInstant

/** Missing values may use a schema default; present malformed values must propagate. */
internal inline fun <reified T> decodePersistedSetting(raw: String?, default: T): T =
    if (raw == null) default else JsonInstant.decodeFromString<T>(raw)

/**
 * 解码 DISPLAY_SETTING，并兼容旧键 `enableAutoScroll`：
 * 旧版关掉过自动滚动（`enableAutoScroll: false`）且还没有 `chatScrollMode` 的，映射成 PIN_MESSAGE，
 * 否则 ignoreUnknownKeys 会把旧键丢掉，升级后被改回默认的“跟随回复”。
 */
internal fun decodeDisplaySetting(raw: String?, default: DisplaySetting): DisplaySetting =
    migrateLegacyAutoScroll(raw, decodePersistedSetting(raw, default))

internal fun migrateLegacyAutoScroll(raw: String?, decoded: DisplaySetting): DisplaySetting {
    if (raw == null) return decoded
    val obj = runCatching { JsonInstant.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return decoded
    if ("chatScrollMode" in obj) return decoded
    val legacyAutoScroll = (obj["enableAutoScroll"] as? JsonPrimitive)?.booleanOrNull
    return if (legacyAutoScroll == false) decoded.copy(chatScrollMode = ChatScrollMode.PIN_MESSAGE) else decoded
}
