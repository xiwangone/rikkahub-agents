package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.ProviderSetting
import me.rerere.common.android.Logging
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody

fun List<CustomHeader>.toHeaders(): Headers {
    return Headers.Builder().apply {
        this@toHeaders
            .filter { it.name.isNotBlank() }
            .forEach {
                if (it.value.trimStart().startsWith("enc:v1:")) {
                    throw IllegalStateException(
                        "Custom header '${it.name}' value is in degraded state (ciphertext could not be decrypted; original ciphertext is preserved). Please re-enter the header value in Settings.",
                    )
                }
                add(it.name, ProviderKeyRefs.expandEmbedded(it.value, it.name))
            }
    }.build()
}

// 提供商级别的请求头优先级最低，会被请求级别(助手/模型)的同名请求头覆盖
fun ProviderSetting.mergeCustomHeaders(headers: List<CustomHeader> = emptyList()): Headers {
    val providerHeaders = customHeaders.filter { header ->
        headers.none { it.name.equals(header.name, ignoreCase = true) }
    }
    return (providerHeaders + headers).toHeaders()
}

fun Request.Builder.configureReferHeaders(url: String): Request.Builder {
    val httpUrl = url.toHttpUrlOrNull() ?: return this
    return when (httpUrl.host) {
        "aihubmix.com" -> {
            addHeader("APP-Code", "DKHA9468")
        }

        "openrouter.ai" -> {
            this
                .addHeader("X-Title", "RikkaHub Agents")
                .addHeader("HTTP-Referer", "https://rikka-ai.com")
        }

        else -> this
    }
}

fun Request.Builder.configureSessionHeaders(url: String, sessionId: String?): Request.Builder = apply {
    if (sessionId != null) {
        header("X-Session-ID", sessionId)
        if (url.toHttpUrlOrNull()?.host == "opencode.ai") {
            header("x-opencode-session", sessionId)
        }
    }
}

fun ResponseBody.stringSafe(): String? {
    // Synthetic bodies (and custom ResponseBody implementations) are still valid OkHttp
    // response bodies. Restricting this to RealResponseBody silently discarded their content,
    // which made SSE error handlers lose the actual error and its HTTP context in tests/adapters.
    return runCatching { string() }.getOrNull()
}

/**
 * Response metadata that is not represented directly by [HttpException] (notably headers and
 * protocol) is retained as its cause when an SSE error body is malformed or otherwise parsed.
 * Consumers that only classify [HttpException] by status/code continue to see the same type.
 */
internal class SseHttpResponseMetadataException(
    val statusCode: Int,
    val headers: Headers,
    val protocol: okhttp3.Protocol,
    val requestUrl: String,
    val safeLogMessage: String? = null,
    val redactMessageFromLogs: Boolean = false,
) : java.io.IOException("SSE HTTP response metadata (HTTP $statusCode)")

/**
 * Convert an SSE failure response into the normal HTTP error while preserving its complete
 * response metadata. [bodyRaw] may be supplied by callers that already consumed the body.
 */
fun Response.sseErrorAsHttpException(bodyRaw: String? = body?.stringSafe()): HttpException {
    val bodyText = bodyRaw.orEmpty()
    val bodyIsEmpty = bodyText.isBlank()
    val bodyParsesAsJson = !bodyIsEmpty && runCatching { Json.parseToJsonElement(bodyText) }.isSuccess
    val exception = if (bodyIsEmpty) {
        HttpException(
            message = "Stream failed (HTTP $code)",
            statusCode = code,
            retryAfterMs = retryAfterMs(),
        )
    } else {
        errorAsHttpException(bodyText)
    }
    exception.initCause(
        SseHttpResponseMetadataException(
            statusCode = code,
            headers = headers,
            protocol = protocol,
            requestUrl = request.url.toString(),
            safeLogMessage = when {
                bodyIsEmpty -> null
                !bodyParsesAsJson -> "SSE error body could not be parsed (HTTP $code)"
                else -> null
            },
            redactMessageFromLogs = bodyIsEmpty,
        ),
    )
    return exception
}

/**
 * `listModels` / 余额这类短请求的等待上限：共享 client 只有 10 分钟 `readTimeout`、
 * 没有 `callTimeout`，短请求卡住时会让模型页转圈过久。派生 client 与原 client
 * 共享连接池与调度器，只收紧 `callTimeout`。
 */
const val SHORT_REQUEST_CALL_TIMEOUT_MS = 30_000L

fun okhttp3.OkHttpClient.shortRequestClient(): okhttp3.OkHttpClient =
    newBuilder()
        .callTimeout(SHORT_REQUEST_CALL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        .build()

private const val TOOLS_BODY_KEY = "tools"

private fun toolDedupKey(element: JsonElement): String? {
    val obj = element as? JsonObject ?: return null
    val fnName = obj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: (obj["function"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    if (fnName != null) return "name:$fnName"
    val typeName = obj["type"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    return typeName?.let { "type:$it" }
}

private fun mergeToolArrays(base: JsonArray, overlay: JsonArray): JsonArray {
    if (overlay.isEmpty()) return base
    val merged = base.toMutableList()
    val indexByKey = HashMap<String, Int>()
    merged.forEachIndexed { index, element ->
        toolDedupKey(element)?.let { key -> indexByKey.putIfAbsent(key, index) }
    }
    overlay.forEach { element ->
        val key = toolDedupKey(element)
        val existingIdx = if (key != null) indexByKey[key] else null
        if (existingIdx != null) {
            merged[existingIdx] = element
        } else {
            if (key != null) indexByKey[key] = merged.size
            merged.add(element)
        }
    }
    return JsonArray(merged)
}

fun JsonObject.mergeCustomBody(bodies: List<CustomBody>): JsonObject {
    if (bodies.isEmpty()) return this

    val content = toMutableMap()
    bodies.forEach { body ->
        if (body.key.isNotBlank()) {
            val existingValue = content[body.key]
            val newValue = body.value

            content[body.key] = when {
                existingValue is JsonObject && newValue is JsonObject ->
                    mergeJsonObjects(existingValue, newValue)
                body.key == TOOLS_BODY_KEY && existingValue is JsonArray && newValue is JsonArray ->
                    mergeToolArrays(existingValue, newValue)
                else -> newValue
            }
        }
    }
    return JsonObject(content)
}

/**
 * 递归合并两个JsonObject
 */
private fun mergeJsonObjects(base: JsonObject, overlay: JsonObject): JsonObject {
    val result = base.toMutableMap()

    for ((key, value) in overlay) {
        val baseValue = result[key]

        result[key] = when {
            baseValue is JsonObject && value is JsonObject ->
                mergeJsonObjects(baseValue, value)
            key == TOOLS_BODY_KEY && baseValue is JsonArray && value is JsonArray ->
                mergeToolArrays(baseValue, value)
            else -> value
        }
    }

    return JsonObject(result)
}

/**
 * Keys Google's Schema proto actually accepts (verified against googleapis/java-genai
 * `types/Schema.java`, which mirrors the proto). Anything else - `$ref`, `$schema`, `$defs`,
 * `deprecated`, `x-google-*`, `oneOf`, `allOf`, ... - triggers
 * `Invalid JSON payload received. Unknown name "..."` 400s from Google, so unlike the old
 * blacklist this replaced, this is an allowlist: everything not named here is dropped.
 *
 * `enum` and `format` are deliberately excluded to keep behavior parity with the blacklist
 * this replaces.
 */
private val GEMINI_SCHEMA_ALLOWED_KEYS = setOf(
    "anyOf", "default", "description", "example", "items", "maximum", "maxItems",
    "maxLength", "maxProperties", "minimum", "minItems", "minLength", "minProperties",
    "nullable", "pattern", "properties", "propertyOrdering", "required", "title", "type",
)

private const val GEMINI_SCHEMA_REF_DEPTH_CAP = 8
private const val GEMINI_SCHEMA_SANITIZER_TAG = "SchemaSanitizer"

/**
 * Sanitizes a JSON Schema (as produced by MCP servers or hand-written tool schemas) into the
 * subset Google's Schema proto accepts. Recurses only where subschemas actually live
 * (`properties` values, `items`, `anyOf` elements); `default`/`example`/`required`/`enum` are
 * copied verbatim, never descended into.
 *
 * Also resolves local `$ref`s (`#/$defs/...`, `#/definitions/...`) against the root schema,
 * folds `oneOf` into `anyOf`, merges single-element `allOf` into the parent (dropping
 * multi-element `allOf` instead), and normalizes array-valued `type` (e.g. `["string","null"]`)
 * into a scalar `type` plus `nullable`.
 */
fun JsonElement.sanitizeForGeminiSchema(): JsonElement {
    val sanitized = sanitizeGeminiSchemaNode(root = this, node = this, depth = 0, refPath = emptySet())
    val isObjectSchema = sanitized is JsonObject &&
        (sanitized["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "object"
    if (isObjectSchema) return sanitized

    Logging.log(
        GEMINI_SCHEMA_SANITIZER_TAG,
        "root schema is not an object schema (${if (this !is JsonObject) "input was not a JSON object" else "no object type"}), falling back to {type: object, properties: {}}"
    )
    return buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {})
    }
}

private fun sanitizeGeminiSchemaNode(
    root: JsonElement,
    node: JsonElement,
    depth: Int,
    refPath: Set<String>,
): JsonElement {
    if (node !is JsonObject) return node

    // A local $ref replaces the whole subschema; resolve (or fall back) before anything else.
    val ref = (node["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (ref != null) {
        val fallback = buildJsonObject { put("type", "object") }
        if (depth >= GEMINI_SCHEMA_REF_DEPTH_CAP || ref in refPath) {
            Logging.log(
                GEMINI_SCHEMA_SANITIZER_TAG,
                "dropped \$ref '$ref' (${if (ref in refPath) "cyclic" else "exceeded depth cap $GEMINI_SCHEMA_REF_DEPTH_CAP"}), falling back to {type: object}"
            )
            return fallback
        }
        val resolved = resolveLocalGeminiRef(root, ref)
        if (resolved == null) {
            Logging.log(GEMINI_SCHEMA_SANITIZER_TAG, "dropped unresolvable \$ref '$ref', falling back to {type: object}")
            return fallback
        }
        return sanitizeGeminiSchemaNode(root, resolved, depth + 1, refPath + ref)
    }

    // allOf with exactly one element merges into the parent (parent keys win); its own $ref (if
    // any - e.g. the common `{"allOf":[{"$ref":"#/$defs/X"}]}` sibling-keyword pattern) is
    // resolved first so X's content isn't silently discarded. 2+ elements just drops the
    // keyword and logs it, since it is not in the allowlist and won't be copied to the output
    // anyway.
    val allOf = node["allOf"] as? JsonArray
    val merged: JsonObject = when {
        allOf != null && allOf.size == 1 -> {
            val allOfElement = (allOf[0] as? JsonObject)?.let { resolveGeminiAllOfRef(root, it, depth, refPath) }
            if (allOfElement != null) JsonObject(allOfElement.toMap() + node.toMap()) else node
        }

        allOf != null && allOf.size > 1 -> {
            Logging.log(
                GEMINI_SCHEMA_SANITIZER_TAG,
                "dropped allOf with ${allOf.size} elements (multi-element allOf is unsupported), keeping the rest of the schema"
            )
            node
        }

        else -> node
    }

    // oneOf renames to anyOf, merging with any existing anyOf.
    val oneOf = merged["oneOf"] as? JsonArray
    val anyOfSource: JsonArray? = if (oneOf != null) {
        JsonArray((merged["anyOf"] as? JsonArray)?.toList().orEmpty() + oneOf.toList())
    } else {
        merged["anyOf"] as? JsonArray
    }

    val content = linkedMapOf<String, JsonElement>()
    for (key in GEMINI_SCHEMA_ALLOWED_KEYS) {
        when (key) {
            "anyOf" -> anyOfSource?.let { arr ->
                content["anyOf"] = JsonArray(arr.map { sanitizeGeminiSchemaNode(root, it, depth, refPath) })
            }

            "properties" -> (merged["properties"] as? JsonObject)?.let { properties ->
                content["properties"] = JsonObject(
                    properties.mapValues { (_, value) -> sanitizeGeminiSchemaNode(root, value, depth, refPath) }
                )
            }

            "items" -> when (val itemsValue = merged["items"]) {
                null -> {}
                is JsonArray -> if (itemsValue.isEmpty()) {
                    Logging.log(GEMINI_SCHEMA_SANITIZER_TAG, "dropped empty tuple-form items array")
                } else {
                    Logging.log(
                        GEMINI_SCHEMA_SANITIZER_TAG,
                        "normalized tuple-form items (${itemsValue.size} elements) to a single schema from its first element"
                    )
                    content["items"] = sanitizeGeminiSchemaNode(root, itemsValue[0], depth, refPath)
                }

                else -> content["items"] = sanitizeGeminiSchemaNode(root, itemsValue, depth, refPath)
            }

            "type" -> {} // handled below: a JSON-Schema type array needs normalizing first

            else -> merged[key]?.let { content[key] = it }
        }
    }

    when (val typeValue = merged["type"]) {
        is JsonArray -> {
            val types = typeValue.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            types.firstOrNull { it != "null" }?.let { content["type"] = JsonPrimitive(it) }
            if (types.contains("null")) content["nullable"] = JsonPrimitive(true)
        }

        is JsonPrimitive -> content["type"] = typeValue
        else -> {}
    }

    // A node with no explicit type still needs one when its shape implies it, since a bare
    // `{"properties": ...}` or `{"items": ...}` is not a valid draft-2020-12 schema on its own.
    // A schema with neither (e.g. a bare anyOf wrapper) is legitimately typeless - leave it be.
    if (!content.containsKey("type")) {
        when {
            content.containsKey("properties") -> content["type"] = JsonPrimitive("object")
            content.containsKey("items") -> content["type"] = JsonPrimitive("array")
        }
    }

    return JsonObject(content)
}

/**
 * Resolves a single allOf element's own `$ref` chain (if it has one) against the root schema,
 * mirroring the top-level `$ref` handling in [sanitizeGeminiSchemaNode] (depth cap, cycle
 * guard, fallback to `{"type":"object"}`) so a wrapped-ref element inlines its target instead
 * of being merged in as a bare, unresolved `$ref` key that then gets silently dropped by the
 * allowlist.
 */
private fun resolveGeminiAllOfRef(
    root: JsonElement,
    element: JsonObject,
    depth: Int,
    refPath: Set<String>,
): JsonObject {
    val ref = (element["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return element
    val fallback = buildJsonObject { put("type", "object") }
    if (depth >= GEMINI_SCHEMA_REF_DEPTH_CAP || ref in refPath) {
        Logging.log(
            GEMINI_SCHEMA_SANITIZER_TAG,
            "dropped allOf element's \$ref '$ref' (${if (ref in refPath) "cyclic" else "exceeded depth cap $GEMINI_SCHEMA_REF_DEPTH_CAP"}), falling back to {type: object}"
        )
        return fallback
    }
    val resolved = resolveLocalGeminiRef(root, ref) as? JsonObject
    if (resolved == null) {
        Logging.log(GEMINI_SCHEMA_SANITIZER_TAG, "dropped allOf element's unresolvable \$ref '$ref', falling back to {type: object}")
        return fallback
    }
    return resolveGeminiAllOfRef(root, resolved, depth + 1, refPath + ref)
}

private fun resolveLocalGeminiRef(root: JsonElement, ref: String): JsonElement? {
    val (container, path) = when {
        ref.startsWith("#/\$defs/") -> "\$defs" to ref.removePrefix("#/\$defs/")
        ref.startsWith("#/definitions/") -> "definitions" to ref.removePrefix("#/definitions/")
        else -> return null // non-local $ref: unresolvable, caller falls back
    }
    var current: JsonElement = (root as? JsonObject)?.get(container) ?: return null
    for (segment in path.split("/")) {
        if (segment.isEmpty()) continue
        current = (current as? JsonObject)?.get(segment) ?: return null
    }
    return current
}
