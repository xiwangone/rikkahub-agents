package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "TaskAuthTemplate"
private const val PREFS_NAME = "task_auth_templates"

/**
 * Creation-time task-scope template bound to one scheduled job or workflow.
 * The template is the standing declaration ("when this fires, these tools
 * may run"); each fire materialises a single-run [TaskAuthorization.Scope]
 * from it. Templates drafted by the assistant start unconfirmed: fires
 * register a PENDING scope (calls held, reminder shown) until the user
 * confirms the template in Settings. Confirming once covers later fires of
 * the same definition; editing the definition re-drafts the template.
 */
data class TaskAuthTemplate(
    val ownerKey: String,
    val toolNames: Set<String>,
    val rules: Map<String, List<TaskAuthorization.DestinationRule>> = emptyMap(),
    val lifetimeMinutes: Int = 60,
    val maxUses: Int? = null,
    val confirmed: Boolean = false,
) {
    val includesShell: Boolean get() = toolNames.any { it in TaskAuthorization.SHELL_TOOLS }

    /** Materialise the single-run scope for one fire. */
    fun toScope(taskRunId: String, nowWallMs: Long = System.currentTimeMillis()): TaskAuthorization.Scope {
        val lifetimeMs = lifetimeMinutes.coerceIn(1, 240) * 60_000L
        return TaskAuthorization.Scope(
            taskRunId = taskRunId,
            ownerKey = ownerKey,
            toolNames = toolNames,
            rules = rules,
            origin = if (confirmed) {
                TaskAuthorization.Origin.IN_APP
            } else {
                TaskAuthorization.Origin.ASSISTANT_DRAFT
            },
            state = if (confirmed) {
                TaskAuthorization.State.ACTIVE
            } else {
                TaskAuthorization.State.PENDING
            },
            createdAtWallMs = nowWallMs,
            expiresAtWallMs = nowWallMs + lifetimeMs,
            elapsedDeadlineMs = TaskAuthorization.elapsedNowMs() + lifetimeMs,
            maxUses = maxUses,
        )
    }
}

object TaskAuthTemplates {

    // One monitor guards every template read/write and fire-time
    // materialisation (TaskAuthFire.begin synchronizes on this object),
    // so a confirm/replace/remove can never interleave with a fire
    // reading a half-updated template. Hardening only: the map itself
    // was already concurrent.
    private val templates = ConcurrentHashMap<String, TaskAuthTemplate>()
    @Volatile private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = p
        p.all.forEach { (key, value) ->
            val raw = value as? String ?: return@forEach
            runCatching { taskAuthDecode(key, raw) }
                .onSuccess { templates[key] = it }
                .onFailure { AppLog.w(TAG, "dropping unreadable template $key") }
        }
        AppLog.i(TAG, "restored ${templates.size} task auth templates")
    }

    @Synchronized
    fun get(ownerKey: String): TaskAuthTemplate? = templates[ownerKey]

    @Synchronized
    fun all(): List<TaskAuthTemplate> = templates.values.sortedBy { it.ownerKey }

    @Synchronized
    fun put(template: TaskAuthTemplate) {
        templates[template.ownerKey] = template
        prefs?.edit()?.putString(template.ownerKey, taskAuthEncode(template))?.apply()
    }

    @Synchronized
    fun remove(ownerKey: String) {
        templates.remove(ownerKey)
        prefs?.edit()?.remove(ownerKey)?.apply()
    }

    /** Replace or revoke a binding and invalidate every already-materialised run for it. */
    @Synchronized
    fun replace(ownerKey: String, template: TaskAuthTemplate?) {
        if (template == null) {
            remove(ownerKey)
        } else {
            put(template.copy(ownerKey = ownerKey))
        }
        TaskAuthorization.revokeForOwner(ownerKey)
    }

    @Synchronized
    fun setConfirmed(ownerKey: String, confirmed: Boolean): Boolean {
        val current = templates[ownerKey] ?: return false
        put(current.copy(confirmed = confirmed))
        return true
    }

    @Synchronized
    fun clearAllForTest() {
        templates.clear()
    }

    /**
     * Element-typed entry for callers holding the raw `task_auth` value:
     * absent (null element reference) means no template, while a present
     * non-object value is malformed and rejects instead of reading as absent.
     */
    fun parse(
        ownerKey: String,
        raw: kotlinx.serialization.json.JsonElement?,
    ): Pair<TaskAuthTemplate?, String?> = when (raw) {
        null -> null to null
        is JsonObject -> parse(ownerKey, raw)
        else -> null to "task_auth must be an object"
    }

    /**
     * Parse the optional `task_auth` creation parameter:
     * `{tools:[...], lifetime_minutes?:int, max_uses?:int,
     *   destinations?:{tool:[{kind:"http",scheme,host,port?,path_prefix?}|
     *                        {kind:"file",path_prefix}|{kind:"ssh_host",host_id}]}}`.
     * Returns the template (unconfirmed) or an error string. A present but
     * malformed field rejects the whole template rather than defaulting.
     */
    fun parse(ownerKey: String, raw: JsonObject?): Pair<TaskAuthTemplate?, String?> {
        if (raw == null) return null to null
        // A field that is present but malformed rejects the whole
        // template: silently treating it as absent would widen the
        // grant (no use cap, no destination rules) beyond what was
        // written. Only a genuinely absent optional field defaults.
        val unknownKeys = raw.keys - TASK_AUTH_KEYS
        if (unknownKeys.isNotEmpty()) {
            return null to "task_auth has unknown field(s): ${unknownKeys.sorted().joinToString()}"
        }
        val confirmedEl = raw["confirmed"]
        if (confirmedEl != null &&
            ((confirmedEl as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == null)
        ) {
            return null to "task_auth.confirmed must be a boolean"
        }
        val (tools, toolsError) = taskAuthParseTools(raw)
        if (tools == null) return null to toolsError
        val (limits, limitsError) = taskAuthParseLimits(raw, tools)
        if (limits == null) return null to limitsError
        val (lifetime, maxUses) = limits
        val destinationsEl = raw["destinations"]
        if (destinationsEl != null && destinationsEl !is JsonObject) {
            return null to "task_auth.destinations must be an object keyed by tool name"
        }
        val rules = taskAuthParseRules(destinationsEl, tools)
            ?: return null to "task_auth.destinations is malformed"
        return TaskAuthTemplate(
            ownerKey = ownerKey,
            toolNames = tools,
            rules = rules,
            lifetimeMinutes = lifetime,
            maxUses = maxUses,
            confirmed = false,
        ) to null
    }

}

private fun taskAuthParseTools(raw: JsonObject): Pair<Set<String>?, String?> {
    val toolsArray = raw["tools"] as? JsonArray
        ?: return null to "task_auth.tools must be a non-empty array of tool names"
    val toolNames = toolsArray.map { element ->
        (element as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: return null to "task_auth.tools must be a non-empty array of tool names"
    }
    val tools = toolNames.toSet()
    if (tools.isEmpty()) return null to "task_auth.tools must be a non-empty array of tool names"
    tools.forEach { tool ->
        if (tool.contains('*') || tool.contains('?')) {
            return null to "task_auth tool name must be exact, no wildcards: $tool"
        }
        if (TaskAuthorization.isForbidden(tool)) {
            return null to "tool $tool can never enter a task scope (per-call confirmation required)"
        }
    }
    return tools to null
}

private fun taskAuthParseLimits(
    raw: JsonObject,
    tools: Set<String>,
): Pair<Pair<Int, Int?>?, String?> {
    val lifetimeEl = raw["lifetime_minutes"]
    val lifetime = if (lifetimeEl == null) {
        60
    } else {
        taskAuthStrictInt(lifetimeEl)
            ?: return null to "task_auth.lifetime_minutes must be an integer within 1..240"
    }
    if (lifetime !in 1..240) return null to "task_auth.lifetime_minutes must be within 1..240"
    val maxUsesEl = raw["max_uses"]
    val maxUses = if (maxUsesEl == null) {
        null
    } else {
        taskAuthStrictInt(maxUsesEl)
            ?: return null to "task_auth.max_uses must be a positive integer"
    }
    if (maxUses != null && maxUses <= 0) return null to "task_auth.max_uses must be positive"
    val shell = tools.any { it in TaskAuthorization.SHELL_TOOLS }
    if (shell && lifetime > 30) {
        return null to "task_auth with shell-class tools is capped at 30 minutes"
    }
    if (shell && (maxUses == null || maxUses > TaskAuthorization.SHELL_MAX_USES)) {
        return null to "task_auth with shell-class tools needs max_uses <= ${TaskAuthorization.SHELL_MAX_USES}"
    }
    return (lifetime to maxUses) to null
}

/** Fields a `task_auth` object may carry; anything else is a typo that must not default silently. */
private val TASK_AUTH_KEYS = setOf("tools", "lifetime_minutes", "max_uses", "destinations", "confirmed")

/** Integer value of a JSON number element; strings, booleans and fractions are malformed here. */
private fun taskAuthStrictInt(element: kotlinx.serialization.json.JsonElement): Int? =
    (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

private fun taskAuthParseRules(
    raw: JsonObject?,
    tools: Set<String>,
): Map<String, List<TaskAuthorization.DestinationRule>>? {
    if (raw == null) return emptyMap()
    val out = mutableMapOf<String, List<TaskAuthorization.DestinationRule>>()
    for ((tool, value) in raw) {
        if (tool !in tools) return null
        val array = value as? JsonArray ?: return null
        // An explicitly empty rule list would read as "no restriction"
        // at decision time; reject it instead of widening the grant.
        if (array.isEmpty()) return null
        val rules = mutableListOf<TaskAuthorization.DestinationRule>()
        for (el in array) {
            val obj = el as? JsonObject ?: return null
            val rule = taskAuthParseRule(obj) ?: return null
            rules += rule
        }
        out[tool] = rules
    }
    return out
}

private fun taskAuthRuleStr(obj: JsonObject, key: String): String? =
    (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?.takeIf { it.isNotBlank() }

private fun taskAuthParseHttpRule(obj: JsonObject): TaskAuthorization.DestinationRule? {
    if (!obj.keys.all { it in setOf("kind", "scheme", "host", "port", "path_prefix") }) return null
    val scheme = taskAuthRuleStr(obj, "scheme") ?: return null
    val host = taskAuthRuleStr(obj, "host") ?: return null
    if (host.any { it.isWhitespace() || it == '/' }) return null
    val portEl = obj["port"]
    val port = if (portEl == null) {
        null
    } else {
        taskAuthStrictInt(portEl)?.takeIf { it in 1..65535 } ?: return null
    }
    val pathEl = obj["path_prefix"]
    val pathPrefix = if (pathEl == null) {
        "/"
    } else {
        taskAuthRuleStr(obj, "path_prefix")?.takeIf { it.startsWith("/") } ?: return null
    }
    return TaskAuthorization.DestinationRule.Http(
        scheme = scheme,
        host = host,
        port = port,
        pathPrefix = pathPrefix,
    )
}

private fun taskAuthParseRule(obj: JsonObject): TaskAuthorization.DestinationRule? {
    fun str(key: String): String? = taskAuthRuleStr(obj, key)
    fun keysExactly(vararg allowed: String): Boolean = obj.keys.all { it in allowed }
    return when (str("kind")) {
        "http" -> taskAuthParseHttpRule(obj)
        "file" -> {
            if (!keysExactly("kind", "path_prefix")) return null
            str("path_prefix")?.let { TaskAuthorization.DestinationRule.FilePath(it) }
        }
        "ssh_host" -> {
            if (!keysExactly("kind", "host_id")) return null
            str("host_id")?.let { TaskAuthorization.DestinationRule.SshHost(it) }
        }
        "unrestricted" -> {
            if (!keysExactly("kind")) return null
            TaskAuthorization.DestinationRule.Unrestricted
        }
        else -> null
    }
}

private fun taskAuthEncode(template: TaskAuthTemplate): String = buildJsonObject {
    put("tools", buildJsonArray {
        template.toolNames.sorted().forEach { add(JsonPrimitive(it)) }
    })
    put("lifetime_minutes", template.lifetimeMinutes)
    template.maxUses?.let { put("max_uses", it) }
    put("confirmed", template.confirmed)
    put("destinations", buildJsonObject {
        template.rules.forEach { (tool, rules) ->
            put(tool, buildJsonArray {
                rules.forEach { rule -> add(taskAuthEncodeRule(rule)) }
            })
        }
    })
}.toString()

private fun taskAuthEncodeRule(rule: TaskAuthorization.DestinationRule): JsonObject = when (rule) {
    is TaskAuthorization.DestinationRule.Http -> buildJsonObject {
        put("kind", "http")
        put("scheme", rule.scheme)
        put("host", rule.host)
        rule.port?.let { put("port", it) }
        put("path_prefix", rule.pathPrefix)
    }
    is TaskAuthorization.DestinationRule.FilePath -> buildJsonObject {
        put("kind", "file")
        put("path_prefix", rule.canonicalPrefix)
    }
    is TaskAuthorization.DestinationRule.SshHost -> buildJsonObject {
        put("kind", "ssh_host")
        put("host_id", rule.savedHostId)
    }
    is TaskAuthorization.DestinationRule.Unrestricted -> buildJsonObject {
        put("kind", "unrestricted")
    }
}

private fun taskAuthDecode(ownerKey: String, raw: String): TaskAuthTemplate {
    val obj = Json.parseToJsonElement(raw) as JsonObject
    val (template, error) = TaskAuthTemplates.parse(ownerKey, obj)
    val parsed = template ?: error(error ?: "unreadable template")
    val confirmed = (obj["confirmed"] as? JsonPrimitive)
        ?.takeIf { !it.isString }?.booleanOrNull == true
    return parsed.copy(confirmed = confirmed)
}

/**
 * Fire-time materialisation shared by the cron and workflow runners.
 * Returns the taskRunId to pass to the runner, or null when task scopes are
 * not opted in (mode stays YOLO) or no template is bound — in both cases
 * the existing YOLO / persistent-grant policy decides, unchanged.
 */
object TaskAuthFire {

    suspend fun begin(
        ownerKey: String,
        prefs: me.rerere.rikkahub.data.preferences.ToolApprovalPreferences,
    ): String? {
        if (prefs.currentUnattendedMode() !=
            me.rerere.rikkahub.data.preferences.ToolApprovalPreferences.MODE_TASK_SCOPE
        ) {
            return null
        }
        return synchronized(TaskAuthTemplates) {
            val template = TaskAuthTemplates.get(ownerKey) ?: return@synchronized null
            val taskRunId = "$ownerKey:${System.currentTimeMillis()}"
            val errors = TaskAuthorization.register(template.toScope(taskRunId))
            if (errors.isNotEmpty()) {
                AppLog.w(TAG, "task scope for $ownerKey rejected at fire: $errors")
                return@synchronized null
            }
            if (!template.confirmed) {
                AppLog.w(
                    TAG,
                    "task scope for $ownerKey is unconfirmed; calls held pending in-app confirmation",
                )
            }
            taskRunId
        }
    }

    fun end(taskRunId: String?) {
        if (taskRunId != null) TaskAuthorization.finish(taskRunId)
    }
}
