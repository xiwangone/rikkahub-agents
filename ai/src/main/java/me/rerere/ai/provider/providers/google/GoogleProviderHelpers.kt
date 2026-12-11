package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.ServerToolMetadata
import me.rerere.ai.ui.ServerToolProtocol
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import kotlin.time.Clock
import kotlin.uuid.Uuid
import me.rerere.common.android.Logging
import me.rerere.common.log.AppLogger


/**
 * 字符串字段守卫：只有真正的 JSON 字符串才读作字符串。JsonNull 不读作字面
 * "null"，数字/布尔不读作其文本，非标量不抛裸转型异常——形状畸形一律降级为 null。
 */
internal fun JsonElement?.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.boolOrNull(): Boolean? =
    (this as? JsonPrimitive)?.booleanOrNull

internal fun commonRoleToGoogleRole(role: MessageRole): String {
        return when (role) {
            MessageRole.USER -> "user"
            MessageRole.SYSTEM -> "system"
            MessageRole.ASSISTANT -> "model"
            MessageRole.TOOL -> "user" // google api中, tool结果是用户role发送的
        }
    }

internal fun googleRoleToCommonRole(role: String): MessageRole {
        return when (role) {
            "user" -> MessageRole.USER
            "system" -> MessageRole.SYSTEM
            "model" -> MessageRole.ASSISTANT
            // 兼容服务端返回非标准 role（如空串、"assistant"）：记日志后按 ASSISTANT 处理，
            // 避免整轮生成因一个未知 role 崩溃。
            else -> {
                AppLogger.w("GoogleProvider", "googleRoleToCommonRole: unknown role \"$role\", treating as assistant")
                MessageRole.ASSISTANT
            }
        }
    }

internal fun parseGoogleMessage(message: JsonObject): UIMessage {
        val role = googleRoleToCommonRole(
            message["role"].stringOrNull() ?: "model"
        )
        val content = message["content"] as? JsonObject ?: error("No content")
        val parts = parseMessageParts(content["parts"] as? JsonArray)

        val groundingMetadata = message["groundingMetadata"] as? JsonObject
        // Grounding metadata carries search-result snippets verbatim: only log
        // it on debug builds; release builds get the citation count.
        if (Logging.isDebugLoggingEnabled()) {
            AppLogger.i("GoogleProvider", "parseMessage: $groundingMetadata")
        } else {
            val chunkCount = (groundingMetadata?.get("groundingChunks") as? JsonArray)?.size ?: 0
            AppLogger.i("GoogleProvider", "parseMessage: $chunkCount grounding chunks")
        }
        val annotations = parseSearchGroundingMetadata(groundingMetadata)

        return UIMessage(
            role = role,
            parts = parts,
            annotations = annotations
        )
    }

private fun parseMessageParts(parts: JsonArray?): List<UIMessagePart> = buildList {
    parts.orEmpty().forEachIndexed { index, element ->
        val partObject = element as? JsonObject ?: return@forEachIndexed
        val part = parseMessagePart(partObject, index) ?: return@forEachIndexed
        if (part is UIMessagePart.Text && part.text.isEmpty() && part.metadata != null) {
            // 不带文本的签名 part：挂到前一个还没有签名的文本/思考 part 上，否则单独保留
            val previous = lastOrNull()
            when {
                previous is UIMessagePart.Text && previous.metadata == null ->
                    set(lastIndex, previous.copy(metadata = part.metadata))

                previous is UIMessagePart.Reasoning && previous.metadata == null ->
                    set(lastIndex, previous.copy(metadata = part.metadata))

                else -> add(part)
            }
            return@forEachIndexed
        }
        add(part)
    }
}

internal fun parseSearchGroundingMetadata(jsonObject: JsonObject?): List<UIMessageAnnotation> {
        if (jsonObject == null) return emptyList()
        val groundingChunks = jsonObject["groundingChunks"] as? JsonArray ?: emptyList()
        val chunks = groundingChunks.mapNotNull { chunk ->
            val web = (chunk as? JsonObject)?.get("web") as? JsonObject ?: return@mapNotNull null
            val uri = web["uri"].stringOrNull() ?: return@mapNotNull null
            val title = web["title"].stringOrNull() ?: return@mapNotNull null
            UIMessageAnnotation.UrlCitation(
                title = title,
                url = uri
            )
        }
        // Citation titles come from search results verbatim: only log them on
        // debug builds; release builds get the count.
        if (Logging.isDebugLoggingEnabled()) {
            AppLogger.i("GoogleProvider", "parseSearchGroundingMetadata: $chunks")
        } else {
            AppLogger.i("GoogleProvider", "parseSearchGroundingMetadata: ${chunks.size} citations")
        }
        return chunks
    }

    @Suppress("CyclomaticComplexMethod") // 多模态响应的各分片类型平铺分派，拆开反而难与协议字段对照
internal fun parseMessagePart(jsonObject: JsonObject, index: Int = 0): UIMessagePart? {
        return when {
            jsonObject.containsKey("text") -> {
                val thought = jsonObject["thought"].boolOrNull() ?: false
                val thoughtSignature = jsonObject["thoughtSignature"].stringOrNull()
                val text = jsonObject["text"].stringOrNull() ?: ""
                if (thought) UIMessagePart.Reasoning(
                    reasoning = text,
                    createdAt = Clock.System.now(),
                    finishedAt = null,
                    metadata = thoughtSignature?.let {
                        buildJsonObject { put("thoughtSignature", JsonPrimitive(it)) }
                    },
                ) else UIMessagePart.Text(
                    text,
                    thoughtSignature?.let { GoogleThoughtMetadata(it).toMetadata() },
                )
            }

            jsonObject.containsKey("functionCall") -> {
                val functionCall = jsonObject["functionCall"] as? JsonObject
                val toolName = functionCall?.get("name").stringOrNull()
                if (functionCall == null || toolName.isNullOrBlank()) {
                    AppLogger.w("GoogleProvider", "parseMessagePart: skipping functionCall without name")
                    return null
                }
                UIMessagePart.Tool(
                    toolCallId = functionCall["id"].stringOrNull() ?: Uuid.random().toString(),
                    toolName = toolName,
                    input = json.encodeToString(functionCall["args"] ?: buildJsonObject {}),
                    output = emptyList(),
                    metadata = GoogleThoughtMetadata(
                        thoughtSignature = jsonObject["thoughtSignature"].stringOrNull()
                    ).toMetadata()
                )
            }

            jsonObject.containsKey("toolCall") -> {
                // containsKey 只保证键存在，值仍可能是 null：用安全转型，取不到对象就跳过该分片。
                val call = jsonObject["toolCall"] as? JsonObject
                if (call == null) {
                    AppLogger.w("GoogleProvider", "parseMessagePart: skipping toolCall with null value")
                    return null
                }
                UIMessagePart.ServerTool(call["id"].stringOrNull() ?: "google-server-$index", call["toolType"].stringOrNull() ?: "", call["args"], status = ServerToolStatus.IN_PROGRESS, metadata = ServerToolMetadata(protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT, call = jsonObject, callIndex = index).toMetadata())
            }
            jsonObject.containsKey("toolResponse") -> {
                val response = jsonObject["toolResponse"] as? JsonObject
                if (response == null) {
                    AppLogger.w("GoogleProvider", "parseMessagePart: skipping toolResponse with null value")
                    return null
                }
                UIMessagePart.ServerTool(response["id"].stringOrNull() ?: "google-server-$index", response["toolType"].stringOrNull() ?: "", output = response["response"], status = ServerToolStatus.COMPLETED, metadata = ServerToolMetadata(protocol = ServerToolProtocol.GOOGLE_GENERATE_CONTENT, result = jsonObject, resultIndex = index).toMetadata())
            }
            jsonObject.containsKey("inlineData") -> {
                val inlineData = jsonObject["inlineData"] as? JsonObject
                if (inlineData == null) {
                    AppLogger.w("GoogleProvider", "parseMessagePart: skipping inlineData with null value")
                    return null
                }
                val mime = inlineData["mimeType"].stringOrNull() ?: "image/png"
                val data = inlineData["data"].stringOrNull() ?: ""
                val thought = jsonObject["thought"].boolOrNull() ?: false
                val thoughtSignature = jsonObject["thoughtSignature"].stringOrNull()
                require(mime.startsWith("image/")) {
                    "Only image mime type is supported"
                }
                // 如果是思考过程中的草稿图，直接忽略
                if (thought) {
                    return UIMessagePart.Reasoning(
                        reasoning = "[Draft Image]\n",
                        createdAt = Clock.System.now(),
                        finishedAt = null
                    )
                }
                if (data.isBlank()) {
                    AppLogger.w("GoogleProvider", "parseMessagePart: skipping inlineData without data")
                    return null
                }
                UIMessagePart.Image(
                    // Every other producer/consumer in this codebase (Base64ImageToLocalFileTransformer,
                    // FileEncoder.encodeBase64, etc.) expects a proper data URL, not a bare payload -
                    // see issue #37.
                    url = "data:$mime;base64,$data",
                    metadata = GoogleThoughtMetadata(thoughtSignature = thoughtSignature).toMetadata()
                )
            }

            // Gemini 可能单独下发只含 thoughtSignature 的 part
            jsonObject.containsKey("thoughtSignature") -> UIMessagePart.Text(
                text = "",
                metadata = jsonObject["thoughtSignature"].stringOrNull()?.let {
                    GoogleThoughtMetadata(thoughtSignature = it).toMetadata()
                },
            )

            else -> {
                AppLogger.w("GoogleProvider", "parseMessagePart: skipping unrecognized part, keys=${jsonObject.keys}")
                null
            }
        }
    }

