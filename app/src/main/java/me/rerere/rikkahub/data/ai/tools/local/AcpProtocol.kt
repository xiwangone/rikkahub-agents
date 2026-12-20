package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString

/**
 * Agent Client Protocol (ACP) wire layer: JSON-RPC 2.0 messages exchanged with an
 * ACP agent process over its stdin/stdout, one JSON object per line.
 *
 * This file is the pure protocol layer only: message encoding, line decoding,
 * session-update aggregation and permission replies. Transport (which SSH
 * session and exec channel carry the bytes) lives in AcpSubagentTool.kt, so
 * everything here is unit-testable on the JVM without a connection.
 *
 * Client capabilities are declared conservatively: no file-system access and
 * no terminal, so the agent does its own work on the remote host and only
 * streams text back. Requests the agent sends anyway are answered with a
 * JSON-RPC error instead of being left hanging (see [acpClientRequestReply]).
 */

/** Default remote command that starts the ACP agent process. */
internal const val ACP_DEFAULT_COMMAND = "agy acp"

/** ACP protocol version this client speaks in `initialize`. */
internal const val ACP_PROTOCOL_VERSION = 1

/** Cap on aggregated agent text kept for the tool result (chars). */
internal const val ACP_MAX_RESULT_CHARS = 60_000

/** Cap on a single protocol line accepted from the agent (chars). */
internal const val ACP_MAX_LINE_CHARS = 1_000_000

/** JSON-RPC error code for a client method this client does not implement. */
internal const val ACP_ERROR_METHOD_NOT_FOUND = -32601

private val acpJson = Json { ignoreUnknownKeys = true }

/** Encode one client -> agent request line (without the trailing newline). */
internal fun acpRequestLine(id: Int, method: String, params: JsonObject): String =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }.toString()

/** Encode one client -> agent notification line (no id, no reply expected). */
internal fun acpNotificationLine(method: String, params: JsonObject): String =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        put("params", params)
    }.toString()

/** `initialize` params: protocol version plus the conservative capability set. */
internal fun acpInitializeParams(clientName: String, clientVersion: String): JsonObject =
    buildJsonObject {
        put("protocolVersion", ACP_PROTOCOL_VERSION)
        put(
            "clientCapabilities",
            buildJsonObject {
                put(
                    "fs",
                    buildJsonObject {
                        put("readTextFile", false)
                        put("writeTextFile", false)
                    },
                )
                put("terminal", false)
            },
        )
        put(
            "clientInfo",
            buildJsonObject {
                put("name", clientName)
                put("version", clientVersion)
            },
        )
    }

/** `session/new` params for a working directory; no MCP servers are offered. */
internal fun acpSessionNewParams(cwd: String): JsonObject =
    buildJsonObject {
        put("cwd", cwd)
        put("mcpServers", JsonArray(emptyList()))
    }

/** `session/prompt` params carrying one plain-text prompt block. */
internal fun acpSessionPromptParams(sessionId: String, task: String): JsonObject =
    buildJsonObject {
        put("sessionId", sessionId)
        put(
            "prompt",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", task)
                    },
                ),
            ),
        )
    }

/** `session/set_model` params selecting one of the advertised models. */
internal fun acpSetModelParams(sessionId: String, modelId: String): JsonObject =
    buildJsonObject {
        put("sessionId", sessionId)
        put("modelId", modelId)
    }

/** `session/cancel` notification params. */
internal fun acpCancelParams(sessionId: String): JsonObject =
    buildJsonObject { put("sessionId", sessionId) }

/** One decoded agent -> client line, classified by shape. */
internal sealed interface AcpIncoming {
    /** Reply to a client request: [id] matches, exactly one of result/error set. */
    data class Response(val id: Int, val result: JsonObject?, val error: AcpRpcError?) : AcpIncoming

    /** Agent -> client request that expects a reply (e.g. permission). */
    data class ClientRequest(val id: JsonElement, val method: String, val params: JsonObject) : AcpIncoming

    /** Agent -> client notification (no reply), e.g. `session/update`. */
    data class Notification(val method: String, val params: JsonObject) : AcpIncoming

    /** A line that is not a JSON-RPC object (banner text, partial output). */
    data class Garbage(val line: String) : AcpIncoming
}

/** JSON-RPC error object from the agent. */
internal data class AcpRpcError(val code: Int, val message: String) {
    fun describe(): String = "ACP error $code: $message"
}

/**
 * Decode one line from the agent. Blank lines read as [AcpIncoming.Garbage]
 * with empty text so callers can skip them without special-casing.
 */
internal fun acpDecodeLine(line: String): AcpIncoming {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return AcpIncoming.Garbage("")
    val obj = runCatching { acpJson.parseToJsonElement(trimmed).jsonObjectOrNull }.getOrNull()
        ?: return AcpIncoming.Garbage(trimmed)
    val method = obj.optString("method")
    val idElement = obj["id"]
    if (method != null) {
        val params = obj["params"]?.jsonObjectOrNull ?: JsonObject(emptyMap())
        return if (idElement != null && idElement !is JsonNull) {
            AcpIncoming.ClientRequest(idElement, method, params)
        } else {
            AcpIncoming.Notification(method, params)
        }
    }
    val id = (idElement as? JsonPrimitive)?.intOrNull
        ?: return AcpIncoming.Garbage(trimmed)
    val errorObj = obj["error"]?.jsonObjectOrNull
    if (errorObj != null) {
        val code = (errorObj["code"] as? JsonPrimitive)?.intOrNull ?: 0
        val message = errorObj.optString("message") ?: "unknown error"
        return AcpIncoming.Response(id, result = null, error = AcpRpcError(code, message))
    }
    return AcpIncoming.Response(id, result = obj["result"]?.jsonObjectOrNull ?: JsonObject(emptyMap()), error = null)
}

/** Model ids advertised in a `session/new` result (`models.availableModels`). */
internal fun acpAvailableModelIds(sessionNewResult: JsonObject): List<String> {
    val models = sessionNewResult["models"]?.jsonObjectOrNull ?: return emptyList()
    val available = models["availableModels"]?.jsonArrayOrNull ?: return emptyList()
    return available.mapNotNull { entry ->
        entry.jsonObjectOrNull?.optString("modelId")?.takeIf { it.isNotBlank() }
    }
}

/** Currently selected model id in a `session/new` result, when reported. */
internal fun acpCurrentModelId(sessionNewResult: JsonObject): String? =
    sessionNewResult["models"]?.jsonObjectOrNull?.optString("currentModelId")?.takeIf { it.isNotBlank() }

/**
 * Aggregates `session/update` notifications for one prompt turn: agent message
 * text chunks in arrival order, plus the latest usage snapshot when reported.
 * Text is capped at [ACP_MAX_RESULT_CHARS]; overflow is flagged, never silent.
 */
internal class AcpTurnAggregator(private val maxChars: Int = ACP_MAX_RESULT_CHARS) {
    private val text = StringBuilder()
    var truncated: Boolean = false
        private set
    var usage: JsonObject? = null
        private set
    var chunkCount: Int = 0
        private set

    /** Feed one `session/update` params object; returns the new text chunk, if any. */
    fun onSessionUpdate(params: JsonObject): String? {
        val update = params["update"]?.jsonObjectOrNull ?: return null
        return when (update.optString("sessionUpdate")) {
            "agent_message_chunk" -> {
                val content = update["content"]?.jsonObjectOrNull ?: return null
                if (content.optString("type") != "text") return null
                val chunk = content.optString("text") ?: return null
                chunkCount++
                appendCapped(chunk)
                chunk
            }
            "usage_update" -> {
                usage = update
                null
            }
            else -> null
        }
    }

    private fun appendCapped(chunk: String) {
        if (truncated) return
        val room = maxChars - text.length
        if (chunk.length <= room) {
            text.append(chunk)
        } else {
            if (room > 0) text.append(chunk, 0, room)
            truncated = true
        }
    }

    fun resultText(): String = text.toString()
}

/**
 * Reply line for an agent -> client request.
 *
 * `session/request_permission` is answered with the `allow_once` option when
 * offered (the outer tool approval already covered this task; the grant is
 * per-request, never standing). Any other method (file system, terminal, ...)
 * gets a method-not-found error so the agent fails visibly instead of waiting
 * on a reply that never comes.
 *
 * Returns the reply line plus whether it was a permission grant, so the caller
 * can count grants for the tool result.
 */
internal fun acpClientRequestReply(request: AcpIncoming.ClientRequest): Pair<String, Boolean> {
    if (request.method == "session/request_permission") {
        val optionId = acpAllowOnceOptionId(request.params)
        if (optionId != null) {
            val line = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", request.id)
                put(
                    "result",
                    buildJsonObject {
                        put(
                            "outcome",
                            buildJsonObject {
                                put("outcome", "selected")
                                put("optionId", optionId)
                            },
                        )
                    },
                )
            }.toString()
            return line to true
        }
        // No allow-once option offered: cancel rather than grant a standing allow.
        val line = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", request.id)
            put(
                "result",
                buildJsonObject {
                    put("outcome", buildJsonObject { put("outcome", "cancelled") })
                },
            )
        }.toString()
        return line to false
    }
    val line = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", request.id)
        put(
            "error",
            buildJsonObject {
                put("code", ACP_ERROR_METHOD_NOT_FOUND)
                put("message", "client method not supported: ${request.method}")
            },
        )
    }.toString()
    return line to false
}

/** The `optionId` whose kind is `allow_once` in a permission request, if any. */
internal fun acpAllowOnceOptionId(params: JsonObject): String? {
    val options = params["options"]?.jsonArrayOrNull ?: return null
    for (option in options) {
        val obj = option.jsonObjectOrNull ?: continue
        if (obj.optString("kind") == "allow_once") {
            return obj.optString("optionId")?.takeIf { it.isNotBlank() }
        }
    }
    return null
}

/**
 * Whether the ACP sub-agent configuration is complete enough to enable:
 * a saved-host name and a non-blank remote command are both required.
 * Working directory and model stay optional (remote defaults apply).
 */
internal fun acpConfigComplete(hostName: String, command: String): Boolean =
    hostName.isNotBlank() && command.isNotBlank()

/**
 * Remote command actually executed for one ACP call.
 *
 * SSH exec channels run a non-login shell, whose PATH often lacks the
 * per-user bin directory the agent installer uses, so the bare default
 * command can fail with "command not found" even though the agent is
 * installed. On a known POSIX host the default command therefore falls
 * back to the per-user install location when PATH lookup misses. Windows
 * hosts, unknown platforms and any customised command run unchanged.
 */
internal fun acpEffectiveCommand(command: String, windows: Boolean?): String {
    val normalized = command.trim().replace(Regex("\\s+"), " ")
    if (windows != false || normalized != ACP_DEFAULT_COMMAND) return command
    return "if command -v agy >/dev/null 2>&1; then exec agy acp; " +
        "else exec \"\$HOME/.local/bin/agy\" acp; fi"
}

/**
 * Map a protocol-stage failure to a stable error code for the tool envelope.
 * Authentication-shaped failures get their own code so the hint can point at
 * signing in on the remote host instead of generic retry advice.
 */
internal fun acpErrorCode(stage: String, message: String): String {
    val low = message.lowercase()
    return when {
        "auth" in low || "login" in low || "sign in" in low || "unauthorized" in low ||
            "credential" in low -> "acp_not_authenticated"
        stage == "timeout" -> "acp_timeout"
        stage == "connect" -> "acp_connect_failed"
        else -> "acp_protocol_error"
    }
}

/** Human hint paired with [acpErrorCode] for the tool error envelope. */
internal fun acpErrorHint(code: String): String = when (code) {
    "acp_not_authenticated" ->
        "The agent on the remote host is not signed in. Sign in on that host first " +
            "(run the agent command interactively over SSH once), then retry."
    "acp_timeout" ->
        "The sub-agent did not finish within the timeout. Retry with a larger " +
            "timeout_seconds or a narrower task."
    "acp_connect_failed" ->
        "Check the saved host connection and that the configured command exists on " +
            "the remote host, then retry."
    else ->
        "The agent process returned a protocol error or exited early. Check the " +
            "configured command on the remote host, then retry."
}
