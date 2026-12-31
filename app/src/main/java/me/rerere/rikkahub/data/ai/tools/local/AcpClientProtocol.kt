package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.jsonArrayOrNull
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optString

/**
 * Pure parsing layer for the ACP client surface and the agy sign-in binding.
 *
 * The client renders agent events with the app's own message components, but
 * rendering never changes semantics: text, tool titles, parameters and
 * permission options are carried through exactly as the agent sent them.
 * Nothing here touches credentials; the sign-in code the user pastes is
 * forwarded to the agent process by the transport layer and never parsed,
 * stored or logged here.
 */

/** One entry from `session/list`. */
internal data class AcpSessionSummary(
    val sessionId: String,
    val cwd: String?,
    val title: String?,
    val updatedAt: String?,
)

/** Parse a `session/list` result; malformed entries are skipped, not fatal. */
internal fun acpParseSessionList(result: JsonObject): List<AcpSessionSummary> {
    val sessions = result["sessions"]?.jsonArrayOrNull ?: return emptyList()
    return sessions.mapNotNull { entry ->
        val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
        val id = obj.optString("sessionId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AcpSessionSummary(
            sessionId = id,
            cwd = obj.optString("cwd")?.takeIf { it.isNotBlank() },
            title = obj.optString("title")?.takeIf { it.isNotBlank() },
            updatedAt = obj.optString("updatedAt")?.takeIf { it.isNotBlank() },
        )
    }.distinctBy { it.sessionId }
}

/** `authenticate` params for one advertised auth method. */
internal fun acpAuthenticateParams(methodId: String): JsonObject =
    buildJsonObject { put("methodId", methodId) }

/** `session/load` params replaying one stored session. */
internal fun acpSessionLoadParams(
    sessionId: String,
    cwd: String,
    mcpServers: JsonArray = JsonArray(emptyList()),
): JsonObject =
    buildJsonObject {
        put("sessionId", sessionId)
        put("cwd", cwd)
        put("mcpServers", mcpServers)
    }

/** `session/list` params, optionally scoped to one working directory. */
internal fun acpSessionListParams(cwd: String?): JsonObject =
    buildJsonObject { if (cwd != null) put("cwd", cwd) }

/** One rendered item in an ACP client conversation. */
internal sealed interface AcpClientItem {
    val key: String

    data class UserText(override val key: String, val text: String) : AcpClientItem
    data class AgentText(override val key: String, val text: String) : AcpClientItem
    data class ThoughtText(override val key: String, val text: String) : AcpClientItem

    data class ToolCall(
        override val key: String,
        val toolCallId: String,
        val title: String,
        val kind: String?,
        val status: String?,
        val rawInput: String?,
        val contentText: String?,
        val diffText: String? = null,
        val rawOutput: String? = null,
        val locations: List<String> = emptyList(),
    ) : AcpClientItem

    data class Plan(override val key: String, val entries: List<String>) : AcpClientItem
    data class Notice(override val key: String, val text: String) : AcpClientItem
}

/**
 * Folds `session/update` notifications into rendered items. Consecutive text
 * chunks of one role merge into the trailing item; tool calls are keyed by
 * toolCallId and updated in place as status/content arrive. Unknown update
 * kinds become a plain notice carrying the kind name, never dropped silently.
 */
internal class AcpClientItemFolder {
    private val items = mutableListOf<AcpClientItem>()
    private var sequence = 0

    /** Mode id last reported by the agent (`current_mode_update`). */
    var currentModeId: String? = null
        private set

    /** Model id last reported by the agent (`current_model_update`). */
    var currentModelId: String? = null
        private set

    /** Slash commands last advertised by the agent, names without the slash. */
    var availableCommands: List<AcpSlashCommand> = emptyList()
        private set

    /** Latest `usage_update` summary, when the agent reports one. */
    var lastUsage: AcpUsageSummary? = null
        private set

    fun snapshot(): List<AcpClientItem> = items.toList()

    /** Opaque backup so a failed session switch can restore the view. */
    internal class Backup internal constructor(
        val items: List<AcpClientItem>,
        val modeId: String?,
        val modelId: String?,
        val commands: List<AcpSlashCommand>,
        val usage: AcpUsageSummary?,
    )

    fun backup(): Backup = Backup(
        items.toList(), currentModeId, currentModelId, availableCommands, lastUsage,
    )

    fun restore(backup: Backup) {
        items.clear()
        items.addAll(backup.items)
        currentModeId = backup.modeId
        currentModelId = backup.modelId
        availableCommands = backup.commands
        lastUsage = backup.usage
    }

    /** Drop all folded items and metadata, e.g. before replaying a session. */
    fun clear() {
        items.clear()
        currentModeId = null
        currentModelId = null
        availableCommands = emptyList()
        lastUsage = null
    }

    /** Append a locally-sent user prompt before the agent echoes it back. */
    fun addLocalUserText(text: String) {
        items.add(AcpClientItem.UserText(nextKey("user"), text))
    }

    fun addNotice(text: String) {
        items.add(AcpClientItem.Notice(nextKey("notice"), text))
    }

    /** Feed one `session/update` params object. */
    fun onSessionUpdate(params: JsonObject) {
        val update = params["update"]?.jsonObjectOrNull ?: return
        when (val kind = update.optString("sessionUpdate")) {
            "user_message_chunk" -> appendChunk(update, user = true)
            "agent_message_chunk" -> appendChunk(update, user = false)
            "agent_thought_chunk" -> appendThought(update)
            "tool_call" -> upsertToolCall(update, isUpdate = false)
            "tool_call_update" -> upsertToolCall(update, isUpdate = true)
            "plan" -> upsertPlan(update)
            "current_mode_update" ->
                currentModeId = update.optString("currentModeId")?.takeIf { it.isNotBlank() }
                    ?: currentModeId
            "current_model_update" ->
                currentModelId = update.optString("currentModelId")?.takeIf { it.isNotBlank() }
                    ?: currentModelId
            "available_commands_update" ->
                availableCommands = acpParseAvailableCommands(update)
            "usage_update" -> lastUsage = acpUsageSummary(update) ?: lastUsage
            "session_info_update", "config_option_update" ->
                Unit // Session metadata with no client surface yet.
            else -> if (kind != null) addNotice(kind)
        }
    }

    private fun nextKey(prefix: String): String = "$prefix-${sequence++}"

    private fun chunkText(update: JsonObject): String? {
        val content = update["content"]?.jsonObjectOrNull ?: return null
        return when (content.optString("type")) {
            "text" -> content.optString("text")
            else -> content.optString("type")?.let { "[$it]" }
        }
    }

    private fun appendChunk(update: JsonObject, user: Boolean) {
        val text = chunkText(update) ?: return
        val last = items.lastOrNull()
        when {
            user && last is AcpClientItem.UserText ->
                items[items.lastIndex] = last.copy(text = last.text + text)
            !user && last is AcpClientItem.AgentText ->
                items[items.lastIndex] = last.copy(text = last.text + text)
            user -> items.add(AcpClientItem.UserText(nextKey("user"), text))
            else -> items.add(AcpClientItem.AgentText(nextKey("agent"), text))
        }
    }

    private fun appendThought(update: JsonObject) {
        val text = chunkText(update) ?: return
        val last = items.lastOrNull()
        if (last is AcpClientItem.ThoughtText) {
            items[items.lastIndex] = last.copy(text = last.text + text)
        } else {
            items.add(AcpClientItem.ThoughtText(nextKey("thought"), text))
        }
    }

    private fun upsertToolCall(update: JsonObject, isUpdate: Boolean) {
        val toolCallId = update.optString("toolCallId")?.takeIf { it.isNotBlank() }
            ?: nextKey("tool")
        val index = items.indexOfFirst {
            it is AcpClientItem.ToolCall && it.toolCallId == toolCallId
        }
        val previous = items.getOrNull(index) as? AcpClientItem.ToolCall
        val merged = mergeToolCall(update, toolCallId, previous)
        if (index >= 0) {
            items[index] = merged
        } else {
            items.add(merged)
        }
    }

    /** Merge one tool-call update over the previously folded item, if any. */
    private fun mergeToolCall(
        update: JsonObject,
        toolCallId: String,
        previous: AcpClientItem.ToolCall?,
    ): AcpClientItem.ToolCall = AcpClientItem.ToolCall(
        key = previous?.key ?: nextKey("tool"),
        toolCallId = toolCallId,
        title = update.optString("title")?.takeIf { it.isNotBlank() }
            ?: previous?.title ?: toolCallId,
        kind = update.optString("kind") ?: previous?.kind,
        status = update.optString("status") ?: previous?.status,
        rawInput = update["rawInput"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            ?.toString() ?: previous?.rawInput,
        contentText = toolContentText(update) ?: previous?.contentText,
        diffText = toolDiffText(update) ?: previous?.diffText,
        rawOutput = update["rawOutput"]
            ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
            ?.let { acpRawText(it) }
            ?: previous?.rawOutput,
        locations = update["locations"]?.jsonArrayOrNull
            ?.mapNotNull { it.jsonObjectOrNull?.optString("path")?.takeIf { p -> p.isNotBlank() } }
            ?.takeIf { it.isNotEmpty() } ?: previous?.locations ?: emptyList(),
    )

    /** Flatten tool-call text content blocks for display; diffs go to [toolDiffText]. */
    private fun toolContentText(update: JsonObject): String? {
        val content = update["content"]?.jsonArrayOrNull ?: return null
        val parts = content.mapNotNull { entry ->
            val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
            when (obj.optString("type")) {
                "content" -> obj["content"]?.jsonObjectOrNull?.optString("text")
                "diff" -> null
                "terminal" -> obj.optString("terminalId")?.let { "[terminal $it]" }
                else -> obj.optString("type")?.let { "[$it]" }
            }
        }
        return parts.joinToString("\n").takeIf { it.isNotBlank() }
    }

    /** Unified-diff text from tool-call diff blocks, for the diff renderer. */
    private fun toolDiffText(update: JsonObject): String? {
        val content = update["content"]?.jsonArrayOrNull ?: return null
        val diffs = content.mapNotNull { entry ->
            val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
            if (obj.optString("type") != "diff") return@mapNotNull null
            acpUnifiedDiff(
                path = obj.optString("path").orEmpty(),
                oldText = obj.optString("oldText").orEmpty(),
                newText = obj.optString("newText").orEmpty(),
            )
        }
        return diffs.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun upsertPlan(update: JsonObject) {
        val entries = update["entries"]?.jsonArrayOrNull ?: return
        val lines = entries.mapNotNull { entry ->
            val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
            val content = obj.optString("content")?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val status = obj.optString("status")
            val priority = obj.optString("priority")?.takeIf { it.isNotBlank() }
            val tags = listOfNotNull(status, priority).joinToString(" · ")
            if (tags.isNotEmpty()) "[$tags] $content" else content
        }
        if (lines.isEmpty()) return
        val index = items.indexOfFirst { it is AcpClientItem.Plan }
        if (index >= 0) {
            items[index] = AcpClientItem.Plan(items[index].key, lines)
        } else {
            items.add(AcpClientItem.Plan(nextKey("plan"), lines))
        }
    }
}

/** One slash command advertised by the agent (`available_commands_update`). */
internal data class AcpSlashCommand(val name: String, val description: String?)

/** Slash commands from an `available_commands_update` payload. */
internal fun acpParseAvailableCommands(update: JsonObject): List<AcpSlashCommand> {
    val commands = update["availableCommands"]?.jsonArrayOrNull ?: return emptyList()
    return commands.mapNotNull { entry ->
        val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
        val name = obj.optString("name")?.trim()?.trimStart('/')
            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AcpSlashCommand(name, obj.optString("description")?.takeIf { it.isNotBlank() })
    }
}

/** Minimal unified diff for one file change, suitable for the diff renderer. */
internal fun acpUnifiedDiff(path: String, oldText: String, newText: String): String =
    buildString {
        if (path.isNotBlank()) {
            append("--- a/").append(path).append('\n')
            append("+++ b/").append(path).append('\n')
        }
        if (oldText.isNotEmpty()) {
            oldText.lineSequence().forEach { append('-').append(it).append('\n') }
        }
        if (newText.isNotEmpty()) {
            newText.lineSequence().forEach { append('+').append(it).append('\n') }
        }
    }.trimEnd('\n')

/** One mode or model option advertised in a session result. */
internal data class AcpSessionOption(val id: String, val name: String)

/** Mode options with display names from a session result. */
internal fun acpAvailableModes(sessionResult: JsonObject): List<AcpSessionOption> {
    val available = sessionResult["modes"]?.jsonObjectOrNull
        ?.get("availableModes")?.jsonArrayOrNull ?: return emptyList()
    return available.mapNotNull { entry ->
        val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
        val id = obj.optString("id")?.takeIf { it.isNotBlank() }
            ?: obj.optString("modeId")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        AcpSessionOption(id, obj.optString("name")?.takeIf { it.isNotBlank() } ?: id)
    }
}

/** Model options with display names from a session result. */
internal fun acpAvailableModels(sessionResult: JsonObject): List<AcpSessionOption> {
    val available = sessionResult["models"]?.jsonObjectOrNull
        ?.get("availableModels")?.jsonArrayOrNull ?: return emptyList()
    return available.mapNotNull { entry ->
        val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
        val id = obj.optString("modelId")?.takeIf { it.isNotBlank() }
            ?: obj.optString("id")?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        AcpSessionOption(id, obj.optString("name")?.takeIf { it.isNotBlank() } ?: id)
    }
}

/** `session/close` params releasing one stored session on the agent. */
internal fun acpSessionCloseParams(sessionId: String): JsonObject =
    buildJsonObject { put("sessionId", sessionId) }

/**
 * Whether sign-in output means the `acp --login` form is unsupported by this
 * CLI build, so the caller can retry with `login --no-browser`.
 */
internal fun agyLoginFormUnsupported(output: String): Boolean {
    val low = output.lowercase()
    return "unknown flag" in low || "unknown command" in low ||
        "unrecognized" in low || "invalid argument" in low ||
        ("--login" in low && ("not supported" in low || "no such" in low))
}

/** Sandbox libc kind from a probe line (`LIBC=musl` / `LIBC=glibc`). */
internal fun agySandboxLibc(output: String): String? =
    Regex("LIBC=(musl|glibc)").find(output)?.groupValues?.get(1)

/** One option offered by a `session/request_permission` request. */
internal data class AcpPermissionOption(
    val optionId: String,
    val name: String,
    val kind: String?,
)

/** Permission options exactly as offered; the user picks, nothing preselects. */
internal fun acpPermissionOptions(params: JsonObject): List<AcpPermissionOption> {
    val options = params["options"]?.jsonArrayOrNull ?: return emptyList()
    return options.mapNotNull { entry ->
        val obj = entry.jsonObjectOrNull ?: return@mapNotNull null
        val id = obj.optString("optionId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        AcpPermissionOption(
            optionId = id,
            name = obj.optString("name")?.takeIf { it.isNotBlank() } ?: id,
            kind = obj.optString("kind"),
        )
    }
}

/** Reply line selecting one permission option, or cancelling when null. */
internal fun acpPermissionReplyLine(requestId: JsonElement, optionId: String?): String =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", requestId)
        put(
            "result",
            buildJsonObject {
                put(
                    "outcome",
                    buildJsonObject {
                        if (optionId != null) {
                            put("outcome", "selected")
                            put("optionId", optionId)
                        } else {
                            put("outcome", "cancelled")
                        }
                    },
                )
            },
        )
    }.toString()

private val AGY_LOGIN_URL_REGEX = Regex("""https://[^\s"'<>]+""")

/**
 * First https URL in agent sign-in output. The login command prints one
 * authorization URL; surrounding prose and terminal escapes are ignored.
 */
internal fun agyExtractLoginUrl(output: String): String? =
    AGY_LOGIN_URL_REGEX.find(output)?.value?.trimEnd('.', ',', ')', ']')

/** Signed-in email from `agy login --status` output, when present. */
internal fun agyParseSignedInEmail(output: String): String? =
    Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""").find(output)?.value

/** Mask an email for display: first character plus domain. */
internal fun agyMaskEmail(email: String): String {
    val at = email.indexOf('@')
    if (at <= 0) return "***"
    return email.first() + "***" + email.substring(at)
}

/** Whether remote output means the agent binary is not installed. */
internal fun agyLooksNotInstalled(output: String, exitCode: Int?): Boolean {
    if (exitCode == 127) return true
    val low = output.lowercase()
    return "command not found" in low || "no such file or directory" in low
}

/**
 * Remote command running the agent binary with [args], falling back to the
 * per-user install location on POSIX hosts when PATH lookup misses. Args are
 * fixed literals chosen by the caller, never user text.
 */
internal fun agyRemoteCommand(args: String, windows: Boolean?): String {
    if (windows == true) return "agy $args"
    return "if command -v agy >/dev/null 2>&1; then exec agy $args; " +
        "else exec \"\$HOME/.local/bin/agy\" $args; fi"
}

/** `session/set_mode` params; mode ids are passed through exactly as offered. */
internal fun acpSetModeParams(sessionId: String, modeId: String): JsonObject =
    buildJsonObject {
        put("sessionId", sessionId)
        put("modeId", modeId)
    }

/** Mode ids advertised in a session result (`modes.availableModes`). */
internal fun acpAvailableModeIds(sessionResult: JsonObject): List<String> {
    val modes = sessionResult["modes"]?.jsonObjectOrNull ?: return emptyList()
    val available = modes["availableModes"]?.jsonArrayOrNull ?: return emptyList()
    return available.mapNotNull { entry ->
        entry.jsonObjectOrNull?.optString("id")?.takeIf { it.isNotBlank() }
            ?: entry.jsonObjectOrNull?.optString("modeId")?.takeIf { it.isNotBlank() }
    }
}

/** Currently selected mode id in a session result, when reported. */
internal fun acpCurrentModeId(sessionResult: JsonObject): String? =
    sessionResult["modes"]?.jsonObjectOrNull?.optString("currentModeId")
        ?.takeIf { it.isNotBlank() }

/** One quota bucket from `agy usage --json` (remaining fraction 0..1). */
internal data class AgyUsageBucket(
    val group: String,
    val name: String,
    val remainingFraction: Double?,
    val resetTime: String?,
)

/**
 * Parse `agy usage --json` tolerantly: fields may be missing (for example
 * API-key sessions have no quota table), unknown shapes yield an empty list
 * so the caller can say so instead of inventing zeros.
 */
internal fun parseAgyUsage(text: String): List<AgyUsageBucket> {
    val root = runCatching { Json.parseToJsonElement(text.trim()) }.getOrNull()
        ?.jsonObjectOrNull ?: return emptyList()
    val data = root["command"]?.jsonObjectOrNull?.get("data")?.jsonObjectOrNull
        ?: root["data"]?.jsonObjectOrNull ?: root
    val groups = data["groups"]?.jsonArrayOrNull ?: return emptyList()
    val out = mutableListOf<AgyUsageBucket>()
    for (groupEntry in groups) {
        val group = groupEntry.jsonObjectOrNull ?: continue
        val groupName = group.optString("name").orEmpty()
        val buckets = group["buckets"]?.jsonArrayOrNull ?: continue
        for (bucketEntry in buckets) {
            val bucket = bucketEntry.jsonObjectOrNull ?: continue
            out += AgyUsageBucket(
                group = groupName,
                name = bucket.optString("name").orEmpty(),
                remainingFraction = bucket["remaining_fraction"]
                    ?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() },
                resetTime = bucket.optString("reset_time"),
            )
        }
    }
    return out
}

/** Numeric field of a usage payload, tolerating string-encoded numbers. */
private fun JsonObject.usageLong(vararg keys: String): Long? =
    keys.firstNotNullOfOrNull { key ->
        (this[key] as? JsonPrimitive)?.content?.toLongOrNull()
    }

/** Compact token count for usage lines: 999, 12.5K, 1M. */
internal fun acpFormatTokenCount(value: Long): String {
    fun trim(v: Double): String =
        String.format(java.util.Locale.US, "%.1f", v).removeSuffix(".0")
    return when {
        value < 1_000 -> value.toString()
        value < 1_000_000 -> trim(value / 1_000.0) + "K"
        else -> trim(value / 1_000_000.0) + "M"
    }
}

/** Structured token usage; labels are applied at display time. */
internal data class AcpUsageSummary(
    val contextUsed: Long? = null,
    val contextSize: Long? = null,
    val input: Long? = null,
    val output: Long? = null,
    val thinking: Long? = null,
    val cache: Long? = null,
    val total: Long? = null,
)

/** Parse a `usage_update` payload or a prompt result's usage object. */
internal fun acpUsageSummary(update: JsonObject): AcpUsageSummary? {
    val usage = update["usage"]?.jsonObjectOrNull ?: update
    val summary = AcpUsageSummary(
        contextUsed = update.usageLong("used"),
        contextSize = update.usageLong("size")?.takeIf { it > 0 },
        input = usage.usageLong("inputTokens", "input_tokens"),
        output = usage.usageLong("outputTokens", "output_tokens"),
        thinking = usage.usageLong(
            "thinkingTokens", "thinking_tokens", "thoughtTokens", "thought_tokens",
        ),
        cache = usage.usageLong(
            "cacheReadTokens", "cache_read_tokens", "cachedReadTokens",
        ),
        total = usage.usageLong("totalTokens", "total_tokens"),
    )
    return summary.takeIf {
        listOf(
            it.contextUsed, it.input, it.output, it.thinking, it.cache, it.total,
        ).any { value -> value != null }
    }
}

/** Localized one-line usage summary for display. */
internal fun acpFormatUsageSummary(
    summary: AcpUsageSummary,
    labels: AcpUsageLabels,
): String {
    val parts = mutableListOf<String>()
    if (summary.contextUsed != null && summary.contextSize != null) {
        parts += labels.context + " " + acpFormatTokenCount(summary.contextUsed) +
            " / " + acpFormatTokenCount(summary.contextSize)
    }
    listOf(
        labels.input to summary.input,
        labels.output to summary.output,
        labels.thinking to summary.thinking,
        labels.cache to summary.cache,
        labels.totalShort to summary.total,
    ).forEach { (label, value) ->
        if (value != null) parts += label + " " + acpFormatTokenCount(value)
    }
    return parts.joinToString(" · ")
}

/** Per-turn token usage from a `session/prompt` result, when reported. */
internal fun acpPromptUsageLine(result: JsonObject): String? {
    val usage = result["usage"]?.jsonObjectOrNull ?: return null
    val fields = listOf(
        "in" to usage.usageLong("inputTokens", "input_tokens"),
        "out" to usage.usageLong("outputTokens", "output_tokens"),
        "think" to usage.usageLong(
            "thinkingTokens", "thinking_tokens", "thoughtTokens", "thought_tokens",
        ),
        "cache" to usage.usageLong(
            "cacheReadTokens", "cache_read_tokens", "cachedReadTokens",
        ),
        "total" to usage.usageLong("totalTokens", "total_tokens"),
    )
    return fields.mapNotNull { (label, value) -> value?.let { "$label $it" } }
        .takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

/**
 * Display text for a raw tool payload. A JSON object is flattened entry by
 * entry with primitive values unescaped; serializing it back to JSON would
 * show literal escape sequences (backslash-r backslash-n) instead of lines.
 * Known text fields win so terminal output reads as the agent produced it.
 */
internal fun acpRawText(element: JsonElement): String? = when (element) {
    is JsonPrimitive -> element.content.takeIf { it.isNotBlank() }
    is JsonArray -> element.mapNotNull { acpRawText(it) }
        .joinToString("\n").takeIf { it.isNotBlank() }
    is JsonObject -> {
        val known = listOf("stdout", "output", "text", "result", "content", "stderr")
            .firstNotNullOfOrNull { key -> element[key]?.let { acpRawText(it) } }
        known ?: element.entries.mapNotNull { (key, value) ->
            acpRawText(value)?.let { "$key: $it" }
        }.joinToString("\n").takeIf { it.isNotBlank() }
    }
    else -> null
}

/**
 * Restore escape sequences an agent double-encoded into display text.
 * Only fires when a literal carriage-return/line-feed pair is present, the
 * strong signal of JSON-escaped output; ordinary backslashes stay intact.
 */
internal fun acpUnescapeDisplayText(text: String): String {
    if (!text.contains("\\r\\n")) return text
    return text
        .replace("\\r\\n", "\n")
        .replace("\\n", "\n")
        .replace("\\r", "\n")
        .replace("\\t", "\t")
}

/**
 * Canonical label key for a well-known agent option, or null to show the
 * agent's own wording. Matching is by id, kind or name with case and
 * separators normalized; the protocol value itself is never changed.
 */
/**
 * Auto-reconnect backoff. Defaults reproduce the original fixed schedule
 * (2s, 5s, 10s, then manual retry); a larger attempt budget keeps the
 * last interval, and 0 attempts disables auto-reconnect.
 */
internal fun acpReconnectDelayMillis(
    attempt: Int,
    maxAttempts: Int = 3,
    baseDelaySeconds: Int = 2,
): Long? {
    if (attempt < 1 || attempt > maxAttempts.coerceIn(0, 20)) return null
    val base = baseDelaySeconds.coerceIn(1, 120) * 1_000L
    return when (attempt) {
        1 -> base
        2 -> base * 5 / 2
        else -> base * 5
    }
}

/** Canonical label key for a well-known slash command, or null to show the
 * agent's own command name. Display only: tapping a chip still fills the
 * original "/name" text, unchanged. */
internal fun acpKnownSlashCommandKey(name: String): String? {
    val normalized = name.trim().removePrefix("/").lowercase()
        .filter { it.isLetterOrDigit() }
    val known = setOf(
        "goal", "compact", "schedule", "background", "usage", "clear",
        "help", "resume", "model", "mode", "status", "context",
        "memory", "review", "new", "exit",
        "browser", "permissions", "agents", "settings", "login", "logout",
        "plan", "grillme", "boost",
        "teamwork", "learn", "agycustomizations", "antigravityguide",
        "runworkflow", "swarm",
    )
    return normalized.takeIf { it in known }
}

internal fun acpKnownOptionLabelKey(id: String?, name: String?, kind: String? = null): String? {
    fun norm(value: String?): String = value.orEmpty().lowercase()
        .filter { it.isLetterOrDigit() }
    val candidates = listOf(norm(id), norm(kind), norm(name))
    val table = mapOf(
        "default" to "mode_default",
        "acceptedits" to "mode_accept_edits",
        "acceptedit" to "mode_accept_edits",
        "plan" to "mode_plan",
        "auto" to "mode_auto",
        "bypasspermissions" to "mode_bypass_permissions",
        "dontask" to "mode_dont_ask",
        "yolo" to "mode_yolo",
        "allow" to "allow",
        "allowonce" to "allow_once",
        "allowalways" to "allow_always",
        "deny" to "deny",
        "reject" to "deny",
        "rejectonce" to "reject_once",
        "rejectalways" to "reject_always",
    )
    return candidates.firstNotNullOfOrNull { table[it] }
}

/** One chat-page message folded from consecutive client items. */
internal data class AcpRenderedMessage(
    val key: String,
    val role: MessageRole,
    val parts: List<UIMessagePart>,
)

private const val ACP_TOOL_OUTPUT_MAX_CHARS = 20_000

/**
 * Map folded client items onto the chat page's message parts so the client
 * page renders with the same Markdown, reasoning and tool-card components
 * as a normal conversation. Consecutive agent items form one assistant
 * message; each user item starts its own message. Long tool output is
 * capped with an explicit notice instead of being dropped silently.
 */
internal fun acpRenderMessages(
    items: List<AcpClientItem>,
    truncatedNotice: String,
): List<AcpRenderedMessage> {
    val messages = mutableListOf<AcpRenderedMessage>()
    var currentKey: String? = null
    var currentParts = mutableListOf<UIMessagePart>()
    fun flush() {
        val key = currentKey ?: return
        if (currentParts.isNotEmpty()) {
            messages.add(AcpRenderedMessage(key, MessageRole.ASSISTANT, currentParts.toList()))
        }
        currentKey = null
        currentParts = mutableListOf()
    }
    items.forEach { item ->
        if (item is AcpClientItem.UserText) {
            flush()
            messages.add(
                AcpRenderedMessage(
                    item.key,
                    MessageRole.USER,
                    listOf(UIMessagePart.Text(item.text)),
                ),
            )
        } else {
            if (currentKey == null) currentKey = item.key
            acpAgentPart(item, truncatedNotice)?.let { currentParts.add(it) }
        }
    }
    flush()
    return messages
}

/** One agent-side item as a chat-page message part. */
private fun acpAgentPart(item: AcpClientItem, truncatedNotice: String): UIMessagePart? =
    when (item) {
        is AcpClientItem.AgentText -> UIMessagePart.Text(item.text)
        is AcpClientItem.ThoughtText -> UIMessagePart.Reasoning(item.text)
        is AcpClientItem.ToolCall -> acpToolPart(item, truncatedNotice)
        is AcpClientItem.Plan -> UIMessagePart.Text(
            item.entries.joinToString("\n") { "- $it" },
        )
        is AcpClientItem.Notice -> UIMessagePart.Text(item.text)
        is AcpClientItem.UserText -> null
    }

/** Tool call as a chat-page tool part; long output capped with a notice. */
private fun acpToolPart(
    item: AcpClientItem.ToolCall,
    truncatedNotice: String,
): UIMessagePart.Tool {
    val output = buildList {
        item.contentText?.let { add(acpUnescapeDisplayText(it)) }
        item.rawOutput?.let { add(acpUnescapeDisplayText(it)) }
        item.diffText?.let { add("```diff\n$it\n```") }
        if (item.locations.isNotEmpty()) add(item.locations.joinToString("\n"))
    }.joinToString("\n\n")
    val capped = if (output.length > ACP_TOOL_OUTPUT_MAX_CHARS) {
        output.take(ACP_TOOL_OUTPUT_MAX_CHARS) + "\n" + truncatedNotice
    } else {
        output
    }
    return UIMessagePart.Tool(
        toolCallId = item.toolCallId,
        toolName = item.kind?.takeIf { it.isNotBlank() } ?: item.title,
        input = item.rawInput ?: "{}",
        output = if (capped.isBlank()) {
            emptyList()
        } else {
            listOf(UIMessagePart.Text(capped))
        },
    )
}

/** Model options grouped by base model, tiers kept in agent order. */
internal fun acpGroupModels(
    models: List<AcpSessionOption>,
): List<Pair<String, List<AcpSessionOption>>> =
    models.groupBy { it.name.substringBefore(" (").trim() }
        .map { (base, options) -> base to options }

/** Tier suffix of a model name, e.g. High in "Gemini Neon (High)". */
internal fun acpModelTier(name: String): String? =
    name.substringAfter(" (", "").removeSuffix(")").trim().takeIf { it.isNotEmpty() }

/** Canonical label key for a well-known model tier suffix, or null. */
internal fun acpModelTierKey(tier: String?): String? =
    when (tier?.trim()?.lowercase()?.filter { it.isLetterOrDigit() }) {
        "low" -> "tier_low"
        "medium" -> "tier_medium"
        "high" -> "tier_high"
        "xhigh", "extra" -> "tier_xhigh"
        "max" -> "tier_max"
        else -> null
    }

/** Localized labels for the agent usage report; values stay untouched. */
internal data class AcpUsageLabels(
    val session: String,
    val quota: String,
    val context: String,
    val totalTokens: String,
    val geminiModels: String,
    val claudeGptModels: String,
    val weeklyRemaining: String,
    val fiveHourRemaining: String,
    val resets: String,
    val input: String = "in",
    val output: String = "out",
    val thinking: String = "think",
    val cache: String = "cache",
    val totalShort: String = "total",
)

/**
 * Localize the agent's usage report headings and labels, and compact raw
 * token counts. Only fires on text carrying both report markers, so normal
 * agent replies are never rewritten.
 */
internal fun acpLocalizeUsageText(text: String, labels: AcpUsageLabels): String {
    if (!text.contains("Quota") || !text.contains("Context:")) return text
    var out = text
    out = Regex("""(?m)^(\s*#{0,6}\s*)Session\s*$""")
        .replace(out) { it.groupValues[1] + labels.session }
    out = Regex("""(?m)^(\s*#{0,6}\s*)Quota\s*$""")
        .replace(out) { it.groupValues[1] + labels.quota }
    out = Regex("""Context:\s*([\d,]+)\s*/\s*([\d,]+)\s*tokens\s*\(([\d.]+)%\)""")
        .replace(out) { m ->
            val used = m.groupValues[1].replace(",", "").toLongOrNull()
            val size = m.groupValues[2].replace(",", "").toLongOrNull()
            if (used == null || size == null) {
                m.value
            } else {
                labels.context + ": " + acpFormatTokenCount(used) + " / " +
                    acpFormatTokenCount(size) + " (" + m.groupValues[3] + "%)"
            }
        }
    out = Regex("""Total tokens:\s*([\d,]+)""").replace(out) { m ->
        val total = m.groupValues[1].replace(",", "").toLongOrNull()
        if (total == null) m.value
        else labels.totalTokens + ": " + acpFormatTokenCount(total)
    }
    out = out.replace("Gemini Models", labels.geminiModels)
    out = out.replace("Claude and GPT models", labels.claudeGptModels)
    out = Regex("""Weekly Limit Remaining:\s*([\d.]+)%(\s*\(resets\s*([^)]+)\))?""")
        .replace(out) { m ->
            labels.weeklyRemaining + ": " + m.groupValues[1] + "%" +
                if (m.groupValues[3].isNotEmpty()) {
                    " (" + labels.resets + " " + m.groupValues[3].trim() + ")"
                } else {
                    ""
                }
        }
    out = Regex("""Five Hour Limit Remaining:\s*([\d.]+)%(\s*\(resets\s*([^)]+)\))?""")
        .replace(out) { m ->
            labels.fiveHourRemaining + ": " + m.groupValues[1] + "%" +
                if (m.groupValues[3].isNotEmpty()) {
                    " (" + labels.resets + " " + m.groupValues[3].trim() + ")"
                } else {
                    ""
                }
        }
    return out
}
