package me.rerere.rikkahub.data.ai.tools

import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "TaskAuthorization"

/**
 * Task-scoped authorisation for unattended runs: one grant bound to a single
 * task run, an exact tool-name allow-list, structured destination rules and
 * a bounded lifetime. It is an additional, opt-in mode next to the existing
 * YOLO / persistent-grant paths; nothing here changes those defaults.
 *
 * Invariants:
 *  - Forbidden tools (per-call-confirmation set, chat-scope-excluded set,
 *    ask_user) can never enter a task scope; registration rejects them.
 *  - No wildcards in the tool list.
 *  - Lifetime is capped (4h; 30min when a shell-class tool is included) and
 *    shell-class scopes also carry a low use cap, because command execution
 *    has no destination isolation to offer.
 *  - The registry is process memory only. A process restart drops every
 *    scope, so an ACTIVE grant never survives unrenewed (fail-closed).
 *  - Expansion (more tools, wider rules, longer lifetime) creates a new
 *    revision in PENDING state and needs an in-app confirmation; narrowing
 *    applies immediately. At most [MAX_EXPANSIONS] expansions per scope.
 *  - Every allowed call first records an intent keyed by commandId; a
 *    repeated commandId is denied instead of re-executed, so an unknown
 *    outcome is never silently retried.
 */
object TaskAuthorization {

    const val MAX_LIFETIME_MS: Long = 4L * 60 * 60 * 1000
    const val SHELL_MAX_LIFETIME_MS: Long = 30L * 60 * 1000
    const val SHELL_MAX_USES: Int = 20
    const val MAX_EXPANSIONS: Int = 3

    /** Tools that execute commands locally or remotely; no destination rule can isolate them. */
    val SHELL_TOOLS: Set<String> = setOf(
        "termux_run_command",
        "ssh_exec",
        "ssh_exec_saved",
        // Wrapper that sends an imported script to a saved SSH host for
        // execution; it inherits the underlying shell-class limits.
        "quick_script_run",
        "workspace_shell",
        "workspace_exec",
        "eval_javascript",
        "browser_eval_js",
        // Hands a whole task to an agent process on a saved SSH host.
        // It is also in the per-call-confirmation set, so task-scope
        // registration rejects it before these caps ever apply; the
        // shell-class listing keeps the caps attached to the tool if
        // that policy is ever revisited, instead of letting it enter a
        // scope as an ordinary tool.
        "acp_subagent",
    )

    enum class Origin { IN_APP, ASSISTANT_DRAFT, EXTERNAL }

    enum class State { PENDING, ACTIVE, REVOKED, EXPIRED }

    /** Structured destination rule for one tool. Bare regexes are not accepted anywhere. */
    sealed interface DestinationRule {
        /** Normalised scheme/host/port/path-prefix match for URL-bearing tools. */
        data class Http(
            val scheme: String,
            val host: String,
            val port: Int? = null,
            val pathPrefix: String = "/",
        ) : DestinationRule

        /** Canonical-path prefix match for file-bearing tools. */
        data class FilePath(val canonicalPrefix: String) : DestinationRule

        /** Binds the call to one saved SSH host entry. */
        data class SshHost(val savedHostId: String) : DestinationRule

        /** Tool has no destination dimension; the tool name itself is the boundary. */
        data object Unrestricted : DestinationRule
    }

    data class Scope(
        val taskRunId: String,
        val toolNames: Set<String>,
        val rules: Map<String, List<DestinationRule>> = emptyMap(),
        val origin: Origin = Origin.IN_APP,
        val state: State = State.PENDING,
        val createdAtWallMs: Long,
        val expiresAtWallMs: Long,
        val elapsedDeadlineMs: Long,
        val maxUses: Int? = null,
        val revision: Int = 1,
        val expansions: Int = 0,
        /** Resource versions the approval was bound to; a changed version voids the grant. */
        val resourceVersions: Map<String, String> = emptyMap(),
        /** Stable owner binding used for precise template replacement/revocation. */
        val ownerKey: String? = null,
    ) {
        val includesShell: Boolean get() = toolNames.any { it in SHELL_TOOLS }
    }

    enum class DenyReason {
        NO_SCOPE,
        PENDING_CONFIRMATION,
        REVOKED,
        EXPIRED,
        EXHAUSTED,
        FORBIDDEN_TOOL,
        TOOL_NOT_IN_SCOPE,
        DESTINATION_OUT_OF_SCOPE,
        RESOURCE_VERSION_CHANGED,
        DUPLICATE_COMMAND,
    }

    sealed interface Decision {
        data object Allow : Decision
        data class Deny(val reason: DenyReason, val detail: String) : Decision
    }

    /** Added surface of a proposed expansion, for a confirmation card to highlight. */
    data class ScopeDiff(
        val addedTools: Set<String>,
        val addedRules: Map<String, List<DestinationRule>>,
        val lifetimeExtendedMs: Long,
        val isExpansion: Boolean,
    )

    internal class Entry(
        @Volatile var scope: Scope,
        val usedCount: java.util.concurrent.atomic.AtomicInteger =
            java.util.concurrent.atomic.AtomicInteger(0),
        val intents: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        @Volatile var outOfScopeNotified: Boolean = false,
    )

    internal val entries = ConcurrentHashMap<String, Entry>()

    internal val _scopesFlow = MutableStateFlow<List<Scope>>(emptyList())

    /** Live scope list for the settings surface and the risk reminder. */
    val scopesFlow: StateFlow<List<Scope>> = _scopesFlow


    /** Tools that may never enter a task scope. */
    fun isForbidden(toolName: String): Boolean =
        toolName == "ask_user" ||
            !ToolApprovalDefaults.isAutoApprovable(toolName) ||
            !ToolApprovalDefaults.allowsChatScope(toolName)

    /**
     * Validate and register [scope]. Returns validation errors; empty means
     * registered. IN_APP scopes may start ACTIVE when the caller passes an
     * ACTIVE scope; ASSISTANT_DRAFT / EXTERNAL scopes are forced to PENDING
     * until confirmed in-app via [activate].
     */
    fun register(scope: Scope, nowWallMs: Long = System.currentTimeMillis()): List<String> {
        val errors = validate(scope, nowWallMs)
        if (errors.isNotEmpty()) return errors
        val effective = if (scope.origin == Origin.IN_APP) {
            scope
        } else {
            scope.copy(state = State.PENDING)
        }
        entries[scope.taskRunId] = Entry(effective)
        publishScopes()
        AppLog.i(TAG, "registered task scope ${scope.taskRunId} state=${effective.state} tools=${scope.toolNames}")
        return emptyList()
    }

    fun validate(scope: Scope, nowWallMs: Long = System.currentTimeMillis()): List<String> {
        val errors = mutableListOf<String>()
        if (scope.taskRunId.isBlank()) errors += "taskRunId must not be blank"
        if (scope.toolNames.isEmpty()) errors += "toolNames must not be empty"
        scope.toolNames.forEach { tool ->
            if (tool.contains('*') || tool.contains('?')) {
                errors += "wildcard tool name not allowed: $tool"
            }
            if (isForbidden(tool)) {
                errors += "tool $tool can never enter a task scope (per-call confirmation required)"
            }
        }
        val lifetime = scope.expiresAtWallMs - nowWallMs
        if (lifetime <= 0) errors += "scope already expired"
        if (lifetime > MAX_LIFETIME_MS) errors += "lifetime exceeds ${MAX_LIFETIME_MS / 60000} minutes"
        if (scope.includesShell) {
            if (lifetime > SHELL_MAX_LIFETIME_MS) {
                errors += "shell-class scope lifetime exceeds ${SHELL_MAX_LIFETIME_MS / 60000} minutes"
            }
            val cap = scope.maxUses
            if (cap == null || cap > SHELL_MAX_USES) {
                errors += "shell-class scope needs maxUses <= $SHELL_MAX_USES"
            }
        }
        if (scope.maxUses != null && scope.maxUses <= 0) errors += "maxUses must be positive"
        scope.rules.keys.forEach { tool ->
            if (tool !in scope.toolNames) errors += "destination rule for tool not in scope: $tool"
        }
        return errors
    }

    /** In-app confirmation: PENDING -> ACTIVE. Returns false when unknown or not pending. */
    fun activate(taskRunId: String): Boolean {
        val entry = entries[taskRunId] ?: return false
        val newRevision = synchronized(entry) {
            if (entry.scope.state != State.PENDING) return false
            val updated = entry.scope.copy(state = State.ACTIVE)
            entry.scope = updated
            entry.outOfScopeNotified = false
            updated.revision
        }
        publishScopes()
        AppLog.i(TAG, "activated task scope $taskRunId revision=$newRevision")
        return true
    }

    fun revoke(taskRunId: String): Boolean {
        val entry = entries.remove(taskRunId) ?: return false
        synchronized(entry) {
            entry.scope = entry.scope.copy(state = State.REVOKED)
        }
        publishScopes()
        AppLog.i(TAG, "revoked task scope $taskRunId")
        return true
    }

    /** Immediately invalidate materialised run scopes bound to one workflow or cron owner. */
    fun revokeForOwner(ownerKey: String): Int {
        var revoked = 0
        entries.forEach { (taskRunId, entry) ->
            val matched = synchronized(entry) {
                if (entry.scope.ownerKey == ownerKey) {
                    entry.scope = entry.scope.copy(state = State.REVOKED)
                    true
                } else {
                    false
                }
            }
            if (matched && entries.remove(taskRunId, entry)) revoked++
        }
        if (revoked > 0) {
            publishScopes()
            AppLog.i(TAG, "revoked $revoked task scopes for $ownerKey")
        }
        return revoked
    }

    /** Drop a finished run's scope and its intent log. */
    fun finish(taskRunId: String) {
        entries.remove(taskRunId)
        publishScopes()
    }

    /** Test/restart hook: process restart drops every scope (fail-closed). */
    fun clearAll() {
        entries.clear()
        publishScopes()
    }

    /**
     * Propose a revised scope for the same run. Narrowing applies at once;
     * any expansion bumps the revision, returns the scope to PENDING and
     * needs [activate] again. Returns the diff, or null when the proposal
     * is invalid or the expansion budget is spent.
     */
    fun proposeRevision(
        revised: Scope,
        nowWallMs: Long = System.currentTimeMillis(),
    ): ScopeDiff? {
        val entry = entries[revised.taskRunId] ?: return null
        if (validate(revised, nowWallMs).isNotEmpty()) return null
        val diff = synchronized(entry) {
            val current = entry.scope
            val computed = diffOf(current, revised)
            if (computed.isExpansion && current.expansions >= MAX_EXPANSIONS) {
                AppLog.w(TAG, "task scope ${revised.taskRunId} expansion budget spent")
                return null
            }
            entry.scope = revised.copy(
                revision = current.revision + 1,
                expansions = current.expansions + if (computed.isExpansion) 1 else 0,
                state = if (computed.isExpansion) State.PENDING else current.state,
                origin = current.origin,
            )
            entry.outOfScopeNotified = false
            computed
        }
        publishScopes()
        return diff
    }

    /** Wired by the app layer to surface a status-change reminder; null in tests. */
    @Volatile
    var onOutOfScope: ((Scope, String) -> Unit)? = null

}

fun TaskAuthorization.diffOf(
    current: TaskAuthorization.Scope,
    revised: TaskAuthorization.Scope,
): TaskAuthorization.ScopeDiff {
    val addedTools = revised.toolNames - current.toolNames
    val addedRules = revised.rules.mapValues { (tool, rules) ->
        rules - current.rules[tool].orEmpty().toSet()
    }.filterValues { it.isNotEmpty() }
    val extended = (revised.expiresAtWallMs - current.expiresAtWallMs).coerceAtLeast(0)
    val usesRaised = (revised.maxUses ?: Int.MAX_VALUE) > (current.maxUses ?: Int.MAX_VALUE)
    return TaskAuthorization.ScopeDiff(
        addedTools = addedTools,
        addedRules = addedRules,
        lifetimeExtendedMs = extended,
        isExpansion = addedTools.isNotEmpty() || addedRules.isNotEmpty() ||
            extended > 0 || usesRaised,
    )
}

/**
 * Decide one call. On Allow the use is counted and, when [commandId] is
 * given, the intent is recorded first; a repeated commandId is denied
 * so an unknown outcome is never auto-retried.
 */
fun TaskAuthorization.decide(
    taskRunId: String,
    toolName: String,
    args: JsonObject?,
    commandId: String? = null,
    resourceVersion: String? = null,
    nowWallMs: Long = System.currentTimeMillis(),
    nowElapsedMs: Long = elapsedNowMs(),
): TaskAuthorization.Decision {
    if (isForbidden(toolName)) {
        return TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.FORBIDDEN_TOOL, "$toolName requires per-call confirmation")
    }
    val entry = entries[taskRunId]
        ?: return TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.NO_SCOPE, "no task scope for run $taskRunId")
    var notifyPair: Pair<TaskAuthorization.Scope, String>? = null
    val decision: TaskAuthorization.Decision = synchronized(entry) {
        val scope = entry.scope
        val stateDeny = taskAuthStateDeny(scope, nowWallMs, nowElapsedMs)
        if (stateDeny != null) {
            stateDeny
        } else if (toolName !in scope.toolNames) {
            val detail = "$toolName is outside the task scope"
            if (!entry.outOfScopeNotified) {
                entry.outOfScopeNotified = true
                notifyPair = scope to detail
            }
            TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.TOOL_NOT_IN_SCOPE, detail)
        } else {
            val boundVersion = scope.resourceVersions[toolName]
            if (boundVersion != null && boundVersion != resourceVersion) {
                val detail = if (resourceVersion == null) {
                    "$toolName approval is bound to resource version $boundVersion, but caller did not supply a current version"
                } else {
                    "$toolName target changed since approval (version $boundVersion -> $resourceVersion)"
                }
                if (!entry.outOfScopeNotified) {
                    entry.outOfScopeNotified = true
                    notifyPair = scope to detail
                }
                TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.RESOURCE_VERSION_CHANGED, detail)
            } else {
                val rules = scope.rules[toolName].orEmpty()
                if (rules.isNotEmpty() && rules.none { it is TaskAuthorization.DestinationRule.Unrestricted } &&
                    rules.none { taskAuthRuleMatches(it, args) }
                ) {
                    val detail = "$toolName destination is outside the approved rules"
                    if (!entry.outOfScopeNotified) {
                        entry.outOfScopeNotified = true
                        notifyPair = scope to detail
                    }
                    TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.DESTINATION_OUT_OF_SCOPE, detail)
                } else {
                    val cap = scope.maxUses
                    if (cap != null && entry.usedCount.get() >= cap) {
                        TaskAuthorization.Decision.Deny(
                            TaskAuthorization.DenyReason.EXHAUSTED,
                            "task scope use cap $cap reached",
                        )
                    } else if (commandId != null && !entry.intents.add(commandId)) {
                        TaskAuthorization.Decision.Deny(
                            TaskAuthorization.DenyReason.DUPLICATE_COMMAND,
                            "command $commandId already recorded; outcome unknown, not re-run",
                        )
                    } else {
                        entry.usedCount.incrementAndGet()
                        TaskAuthorization.Decision.Allow
                    }
                }
            }
        }
    }
    notifyPair?.let { (scope, detail) ->
        AppLog.w(TAG, "task scope ${scope.taskRunId} out-of-scope call held: $detail")
        onOutOfScope?.invoke(scope, detail)
    }
    return decision
}

/** Monotonic clock; falls back to wall time where the platform clock is unavailable. */
fun TaskAuthorization.elapsedNowMs(): Long =
    runCatching { android.os.SystemClock.elapsedRealtime() }
        .getOrElse { System.currentTimeMillis() }

private fun taskAuthStateDeny(
    scope: TaskAuthorization.Scope,
    nowWallMs: Long,
    nowElapsedMs: Long,
): TaskAuthorization.Decision.Deny? =
    when (scope.state) {
        TaskAuthorization.State.PENDING -> TaskAuthorization.Decision.Deny(
            TaskAuthorization.DenyReason.PENDING_CONFIRMATION,
            "task scope awaits in-app confirmation",
        )
        TaskAuthorization.State.REVOKED -> TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.REVOKED, "task scope was revoked")
        TaskAuthorization.State.EXPIRED -> TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.EXPIRED, "task scope expired")
        TaskAuthorization.State.ACTIVE ->
            if (nowWallMs >= scope.expiresAtWallMs || nowElapsedMs >= scope.elapsedDeadlineMs) {
                TaskAuthorization.Decision.Deny(TaskAuthorization.DenyReason.EXPIRED, "task scope lifetime elapsed")
            } else {
                null
            }
    }

// Out-of-scope notifications are emitted outside synchronized(entry) in decide().

private fun taskAuthRuleMatches(
    rule: TaskAuthorization.DestinationRule,
    args: JsonObject?,
): Boolean = when (rule) {
    is TaskAuthorization.DestinationRule.Unrestricted -> true
    is TaskAuthorization.DestinationRule.Http -> taskAuthHttpMatches(rule, args)
    is TaskAuthorization.DestinationRule.FilePath -> taskAuthFileMatches(rule, args)
    is TaskAuthorization.DestinationRule.SshHost -> taskAuthSshMatches(rule, args)
}

private fun taskAuthArgString(args: JsonObject?, vararg keys: String): String? {
    if (args == null) return null
    for (key in keys) {
        val value = (args[key] as? JsonPrimitive)?.contentOrNull
        if (!value.isNullOrBlank()) return value
    }
    return null
}

private fun taskAuthHttpMatches(
    rule: TaskAuthorization.DestinationRule.Http,
    args: JsonObject?,
): Boolean {
    val raw = taskAuthArgString(args, "url", "uri", "endpoint", "href") ?: return false
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    val host = uri.host?.lowercase() ?: return false
    if (scheme != rule.scheme.lowercase() || host != rule.host.lowercase()) return false
    if (rule.port != null && uri.port != rule.port) return false
    val path = uri.path.orEmpty().ifEmpty { "/" }
    return path == rule.pathPrefix || path.startsWith(rule.pathPrefix.trimEnd('/') + "/") ||
        rule.pathPrefix == "/"
}

private fun taskAuthFileMatches(
    rule: TaskAuthorization.DestinationRule.FilePath,
    args: JsonObject?,
): Boolean {
    val raw = taskAuthArgString(args, "path", "file_path", "filepath", "cwd", "directory", "dir")
        ?: return false
    val canonical = runCatching { File(raw).canonicalPath }.getOrNull() ?: return false
    val prefix = runCatching { File(rule.canonicalPrefix).canonicalPath }.getOrNull()
        ?: return false
    return canonical == prefix || canonical.startsWith(prefix.trimEnd('/') + "/")
}

private fun taskAuthSshMatches(
    rule: TaskAuthorization.DestinationRule.SshHost,
    args: JsonObject?,
): Boolean {
    val hostId = taskAuthArgString(args, "host_id", "saved_host_id", "hostId") ?: return false
    return hostId == rule.savedHostId
}

internal fun TaskAuthorization.publishScopes() {
    _scopesFlow.value = entries.values.map { it.scope }.sortedBy { it.taskRunId }
}

fun TaskAuthorization.scopeOf(taskRunId: String): TaskAuthorization.Scope? =
    entries[taskRunId]?.scope

fun TaskAuthorization.activeScopes(): List<TaskAuthorization.Scope> =
    entries.values.map { it.scope }

fun TaskAuthorization.pendingScopes(): List<TaskAuthorization.Scope> =
    activeScopes().filter { it.state == TaskAuthorization.State.PENDING }
