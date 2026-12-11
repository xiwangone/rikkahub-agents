package me.rerere.common.http

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

val JsonElement.jsonObjectOrNull: JsonObject?
    get() = this as? JsonObject

/** Object view of this element, or an empty object when it is not an object. */
val JsonElement.jsonObjectOrEmpty: JsonObject
    get() = this as? JsonObject ?: JsonObject(emptyMap())

val JsonElement.jsonArrayOrNull: JsonArray?
    get() = this as? JsonArray

val JsonElement.jsonPrimitiveOrNull: JsonPrimitive?
    get() = this as? JsonPrimitive

fun JsonObject.getByKey(key: String): String = evaluateJsonExpr(key, this)
