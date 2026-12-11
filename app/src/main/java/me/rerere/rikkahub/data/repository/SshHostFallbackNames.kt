package me.rerere.rikkahub.data.repository

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray

/**
 * `fallbackHostsJson`（主机名 JSON 数组）的编解码：改名改写引用、删除清理引用
 * 两处都要解析/回写同一字段，口径统一在这里——损坏的 JSON 一律视为不可改写
 * （返回 null，调用方原样不动），不猜、不丢条目。
 */
internal fun parseFallbackNameList(raw: String?): List<String>? {
    if (raw.isNullOrBlank()) return null
    return try {
        Json.parseToJsonElement(raw).jsonArray.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    } catch (_: Exception) {
        null
    }
}

/** 把主机名列表写回 fallbackHostsJson 的 JSON 数组形态。 */
internal fun buildFallbackNameListJson(names: List<String>): String =
    buildJsonArray { names.forEach { add(it) } }.toString()
