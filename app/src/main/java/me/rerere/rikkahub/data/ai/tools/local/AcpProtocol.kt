package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.LogRedactor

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

/** Cap on auto-approved `session/request_permission` replies per sub-agent call. */
internal const val ACP_MAX_PERMISSION_GRANTS = 32

/** Cap on one stored permission-grant summary (chars). */
internal const val ACP_PERMISSION_SUMMARY_MAX_CHARS = 160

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

/**
 * `session/new` params for a working directory. [mcpServers] offers MCP
 * servers through the agent's supported extension mechanism; empty by
 * default so sessions mount nothing unless the user enabled it.
 */
internal fun acpSessionNewParams(
    cwd: String,
    mcpServers: JsonArray = JsonArray(emptyList()),
): JsonObject =
    buildJsonObject {
        put("cwd", cwd)
        put("mcpServers", mcpServers)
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

/** ACP notifications and permission requests must name the exact active session. */
internal fun acpParamsBelongToSession(params: JsonObject, expectedSessionId: String): Boolean {
    val sessionId = params["sessionId"] as? JsonPrimitive ?: return false
    return sessionId.isString && sessionId.content == expectedSessionId
}

private fun acpHasValidRequestId(id: JsonElement): Boolean {
    val primitive = id as? JsonPrimitive ?: return false
    return primitive.isString || primitive.intOrNull != null || primitive.longOrNull != null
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
    val version = obj["jsonrpc"] as? JsonPrimitive
    if (version?.isString != true || version.content != "2.0") return AcpIncoming.Garbage(trimmed)
    return if (obj.containsKey("method")) {
        acpDecodeMethodLine(obj, trimmed)
    } else {
        acpDecodeResponseLine(obj, trimmed)
    }
}

/** Params object of a method line; empty when absent, null when present but not an object. */
private fun acpParamsObject(obj: JsonObject): JsonObject? = when (val rawParams = obj["params"]) {
    null -> JsonObject(emptyMap())
    is JsonObject -> rawParams
    else -> null
}

private fun acpDecodeMethodLine(obj: JsonObject, trimmed: String): AcpIncoming {
    val method = obj["method"] as? JsonPrimitive ?: return AcpIncoming.Garbage(trimmed)
    if (!method.isString || method.content.isBlank()) return AcpIncoming.Garbage(trimmed)
    if (obj.containsKey("result") || obj.containsKey("error")) return AcpIncoming.Garbage(trimmed)
    val params = acpParamsObject(obj) ?: return AcpIncoming.Garbage(trimmed)
    val id = obj["id"] ?: return AcpIncoming.Notification(method.content, params)
    if (id is JsonNull || !acpHasValidRequestId(id)) return AcpIncoming.Garbage(trimmed)
    return AcpIncoming.ClientRequest(id, method.content, params)
}

/** Error object of a response line; null when malformed. */
private fun acpDecodeRpcError(obj: JsonObject): AcpRpcError? {
    val errorObj = obj["error"]?.jsonObjectOrNull ?: return null
    val codePrimitive = errorObj["code"] as? JsonPrimitive ?: return null
    if (codePrimitive.isString) return null
    val code = codePrimitive.intOrNull ?: return null
    val message = errorObj["message"] as? JsonPrimitive ?: return null
    if (!message.isString) return null
    return AcpRpcError(code, message.content)
}

private fun acpDecodeResponseLine(obj: JsonObject, trimmed: String): AcpIncoming {
    val responseId = obj["id"] as? JsonPrimitive ?: return AcpIncoming.Garbage(trimmed)
    if (responseId.isString) return AcpIncoming.Garbage(trimmed)
    val id = responseId.intOrNull ?: return AcpIncoming.Garbage(trimmed)
    val hasResult = obj.containsKey("result")
    val hasError = obj.containsKey("error")
    if (hasResult == hasError) return AcpIncoming.Garbage(trimmed)
    if (hasError) {
        val error = acpDecodeRpcError(obj) ?: return AcpIncoming.Garbage(trimmed)
        return AcpIncoming.Response(id, result = null, error = error)
    }
    val result = obj["result"]?.jsonObjectOrNull ?: return AcpIncoming.Garbage(trimmed)
    return AcpIncoming.Response(id, result = result, error = null)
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
internal fun acpClientRequestReply(
    request: AcpIncoming.ClientRequest,
    allowPermissionGrant: Boolean = true,
): Pair<String, Boolean> {
    if (request.method == "session/request_permission") {
        val optionId = if (allowPermissionGrant) acpAllowOnceOptionId(request.params) else null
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

/** Strip control characters from remote-supplied text before it is stored or shown. */
private fun acpSanitizeRemoteText(text: String): String =
    text.map { ch -> if (ch.isISOControl()) ' ' else ch }
        .joinToString("")
        .replace(Regex(" +"), " ")
        .trim()

/** Permission request kind (for example `execute`), sanitized; null when absent. */
internal fun acpPermissionKind(params: JsonObject): String? =
    params["toolCall"]?.jsonObjectOrNull?.optString("kind")
        ?.let { acpSanitizeRemoteText(it) }
        ?.takeIf { it.isNotEmpty() }

/** Cap on the command segment of a permission summary, so kind and option stay visible. */
private const val ACP_PERMISSION_COMMAND_MAX_CHARS = 100

/**
 * Compact audit summary for an auto-approved `session/request_permission`
 * request. The actual command (`toolCall.rawInput.command`) is what was
 * authorised, so it takes priority over the agent-supplied title; both come
 * from the remote agent, so control characters are stripped and credential
 * shaped values are masked before the summary is capped and stored.
 */
internal fun acpPermissionSummary(params: JsonObject, optionId: String?): String {
    val toolCall = params["toolCall"]?.jsonObjectOrNull
    val command = toolCall?.get("rawInput")?.jsonObjectOrNull?.optString("command")
        ?.let { LogRedactor.maskText(acpSanitizeRemoteText(it)) }
        ?.takeIf { it.isNotEmpty() }
        ?.let { if (it.length > ACP_PERMISSION_COMMAND_MAX_CHARS) it.take(ACP_PERMISSION_COMMAND_MAX_CHARS) + "…" else it }
    val title = toolCall?.optString("title")?.let { LogRedactor.maskText(acpSanitizeRemoteText(it)) }
        ?.takeIf { it.isNotEmpty() }
        ?: params.optString("title")?.let { LogRedactor.maskText(acpSanitizeRemoteText(it)) }
            ?.takeIf { it.isNotEmpty() }
    val toolCallId = toolCall?.optString("toolCallId")
        ?.let { acpSanitizeRemoteText(it) }
        ?.takeIf { it.isNotEmpty() }
    val cleanOption = optionId?.let { acpSanitizeRemoteText(it) }?.takeIf { it.isNotEmpty() }
    val parts = buildList {
        acpPermissionKind(params)?.let { add(it) }
        when {
            command != null -> add(command)
            title != null -> add(title)
            toolCallId != null -> add(toolCallId)
        }
        if (cleanOption != null) add("option=$cleanOption")
    }
    val summary = if (parts.isEmpty()) "session/request_permission" else parts.joinToString(": ")
    return summary.take(ACP_PERMISSION_SUMMARY_MAX_CHARS)
}

/**
 * Full permission detail for the approval dialog: the complete command
 * (or title) the user is about to authorise, sanitized and masked but
 * not truncated to summary length, so approval is never blind. The
 * dialog scrolls; only a generous safety cap applies, marked visibly.
 */
internal fun acpPermissionDetail(params: JsonObject): String {
    val toolCall = params["toolCall"]?.jsonObjectOrNull
    val raw = toolCall?.get("rawInput")?.jsonObjectOrNull?.optString("command")
        ?.takeIf { it.isNotBlank() }
        ?: toolCall?.optString("title")?.takeIf { it.isNotBlank() }
        ?: params.optString("title")?.takeIf { it.isNotBlank() }
        ?: return acpPermissionSummary(params, null)
    val cleaned = LogRedactor.maskText(
        raw.map { ch ->
            if (ch.isISOControl() && ch != '\n' && ch != '\t') ' ' else ch
        }.joinToString("").trim(),
    )
    val kind = acpPermissionKind(params)
    val body = if (cleaned.length > ACP_PERMISSION_DETAIL_MAX_CHARS) {
        cleaned.take(ACP_PERMISSION_DETAIL_MAX_CHARS) + "\n…"
    } else {
        cleaned
    }
    return if (kind != null) "$kind: $body" else body
}

private const val ACP_PERMISSION_DETAIL_MAX_CHARS = 8_000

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

/** Configuration is ready only while its selected saved SSH host still exists. */
internal fun acpConfigReady(
    hostName: String,
    command: String,
    savedHostNames: Collection<String>,
): Boolean =
    acpConfigComplete(hostName, command) && hostName in savedHostNames

/**
 * Forget a deleted host selection so recreating the same name later cannot
 * revive a stale ACP binding. Command, working directory and model stay.
 */
internal fun Settings.withAcpSubagentHostDeleted(hostName: String): Settings =
    if (acpSubagentHostName != hostName) this
    else copy(acpSubagentEnabled = false, acpSubagentHostName = "")

/** Preserve a valid ACP selection when the selected SSH host is renamed. */
internal fun Settings.withAcpSubagentHostRenamed(oldName: String?, newName: String): Settings =
    if (oldName.isNullOrBlank() || acpSubagentHostName != oldName || newName.isBlank()) this
    else copy(acpSubagentHostName = newName)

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
internal const val ACP_TURBO_FLAG = "--dangerously-skip-permissions"

/** Append the Turbo flag once when enabled; custom commands keep their form. */
internal fun acpCommandWithTurbo(command: String, turbo: Boolean): String {
    val trimmed = command.trim()
    val hasExactFlag = trimmed.split(Regex("\\s+")).any { it == ACP_TURBO_FLAG }
    if (!turbo || trimmed.isEmpty() || hasExactFlag) return command
    return "$trimmed $ACP_TURBO_FLAG"
}

internal fun acpEffectiveCommand(command: String, windows: Boolean?): String {
    val normalized = command.trim().replace(Regex("\\s+"), " ")
    val turbo = normalized.endsWith(" $ACP_TURBO_FLAG")
    val base = if (turbo) normalized.removeSuffix(" $ACP_TURBO_FLAG") else normalized
    val isBuiltInAcp = base == ACP_DEFAULT_COMMAND || base == "$ACP_DEFAULT_COMMAND --process-per-session"
    if (windows != false || !isBuiltInAcp) return command
    val args = base.removePrefix("agy ") + if (turbo) " $ACP_TURBO_FLAG" else ""
    return "if command -v agy >/dev/null 2>&1; then exec agy $args; " +
        "else exec \"\$HOME/.local/bin/agy\" $args; fi"
}

/**
 * Whether [cwd] is an absolute remote path: Unix `/...`, Windows drive
 * `C:\\...` / `C:/...`, or UNC `\\\\server\\share` with both parts present.
 * Relative forms (`.`, `~`, `C:work`, a bare UNC prefix) do not count.
 */
internal fun acpCwdIsAbsolute(cwd: String): Boolean {
    if (cwd.startsWith("/")) return true
    if (cwd.startsWith("\\\\")) {
        val parts = cwd.drop(2).split('\\', '/').filter { it.isNotEmpty() }
        return parts.size >= 2
    }
    return cwd.length >= 3 && cwd[0].isLetter() && cwd[1] == ':' &&
        (cwd[2] == '\\' || cwd[2] == '/')
}

/**
 * Command that prints the remote login directory on the same SSH session,
 * used when no working directory is configured. Windows goes through
 * PowerShell so both cmd and PowerShell default shells answer the same way.
 */
internal fun acpRemoteHomeCommand(windows: Boolean?): String =
    if (windows == true) {
        "powershell -NoProfile -NonInteractive -Command \"(Get-Location).Path\""
    } else {
        "pwd"
    }

/**
 * Pick the remote absolute path out of the probe output: the last non-empty
 * line that is an absolute path (tolerates PowerShell table headers).
 * Returns null when no such line is present.
 */
internal fun acpParseRemoteHome(output: String): String? =
    output.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && acpCwdIsAbsolute(it) }
        .lastOrNull()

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
        stage == "cwd" -> "invalid_argument"
        stage == "timeout" -> "acp_timeout"
        stage == "connect" -> "acp_connect_failed"
        stage == "permission" -> "acp_permission_limit"
        stage == "authorization" -> "acp_authorization_revoked"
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
    "invalid_argument" ->
        "Set an absolute remote working directory (cwd) in Settings or pass cwd, then retry."
    "acp_permission_limit" ->
        "The sub-agent exceeded the per-call permission approval cap. Narrow the task " +
            "or inspect the remote agent's actions before retrying."
    "acp_authorization_revoked" ->
        "The authorisation basis changed while the sub-agent was running (feature " +
            "disabled or destination edited), so further permission grants were refused. " +
            "Re-approve the call against the current configuration to run it again."
    else ->
        "The agent process returned a protocol error or exited early. Check the " +
            "configured command on the remote host, then retry."
}
