package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.service.MAX_HISTORY_RETENTION
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.service.CronExpressionParser
import me.rerere.rikkahub.service.CronJobScheduler
import java.time.ZoneId

private fun textPart(s: String) = listOf(UIMessagePart.Text(s))
private fun errEnvelope(code: String, detail: String, extra: JsonObject? = null): String =
    ToolErrors.textFor(code, detail, extra = extra ?: emptyMap())

/**
 * Pure validator for schedule_job inputs. Returns null on success, a structured error
 * on the first failed check. Order of checks matters — we want to return the most
 * specific error possible (e.g. invalid_cron before bounds_inverted, since a malformed
 * cron expression makes bounds checking moot).
 *
 * Split validators: [validateDirect] for schedule_job_direct (mode fixed to 'direct'),
 * [validateLlm] for schedule_job_llm (mode fixed to 'llm'). [validate] keeps the
 * legacy schedule_job entrypoint working by dispatching on the mode field.
 */
object ScheduleJobValidator {
    data class ValidationError(val code: String, val detail: String, val extra: JsonObject? = null)

    fun validate(
        input: JsonObject,
        knownToolNames: List<String>,
        approval: ToolApprovalDefaults.HeadlessApprovalSnapshot,
    ): ValidationError? {
        val mode = resolvedMode(input)
            ?: return ValidationError(
                "bad_mode",
                "action must be 'llm' or 'direct' (legacy field name: mode)",
            )
        return when (mode) {
            "llm" -> validateLlm(input)
            else -> validateDirect(input, knownToolNames, approval)
        }
    }

    /**
     * Unified schedule_job mode: `action` is canonical, `mode` is the legacy
     * field name kept for compatibility. Both present and disagreeing, or
     * neither present, resolves to null.
     */
    fun resolvedMode(input: JsonObject): String? {
        val action = (input["action"] as? JsonPrimitive)?.contentOrNull
        val mode = (input["mode"] as? JsonPrimitive)?.contentOrNull
        if (action != null && mode != null && action != mode) return null
        val resolved = action ?: mode
        return resolved?.takeIf { it == "llm" || it == "direct" }
    }

    /** Validates mode='direct' inputs. Expects no 'mode' field (fixed by tool). */
    fun validateDirect(
        input: JsonObject,
        knownToolNames: List<String>,
        approval: ToolApprovalDefaults.HeadlessApprovalSnapshot,
    ): ValidationError? {
        val prompt = (input["prompt"] as? JsonPrimitive)?.contentOrNull
        val actions = input["actions"] as? kotlinx.serialization.json.JsonArray
        if (actions == null || prompt != null)
            return ValidationError("mutual_exclusive", "schedule_job_direct requires actions and forbids prompt")
        if (actions.isEmpty())
            return ValidationError("empty_actions", "schedule_job_direct requires non-empty actions array")
        if (actions.size > 50)
            return ValidationError("too_many_actions",
                "actions array capped at 50 (got ${actions.size})")
        for ((idx, el) in actions.withIndex()) {
            if (el !is JsonObject) return ValidationError("bad_action_shape", "action $idx is not an object")
            val toolName = (el["tool"] as? JsonPrimitive)?.contentOrNull
                ?: return ValidationError("missing_tool", "action $idx missing tool")
            val args = el["args"] as? JsonObject
                ?: return ValidationError("missing_args", "action $idx missing args object")
            if (toolName !in knownToolNames)
                return ValidationError("unknown_tool", "tool '$toolName' not registered for assistant")
            val hardline = HardlineCommandGuard.checkTool(toolName, args.toString())
            if (hardline != null)
                return ValidationError("hardline_blocked", "action $idx: $hardline")
        }
        // Headless authorisation, checked last so shape / unknown-tool /
        // HARDLINE errors (which the model can fix by editing the job) win
        // over the authorisation error (which needs the user, not the model).
        // Hard error, like the other validators: the model surfaces it to the
        // user, who grants the authorisation in a chat and retries creation.
        // Optional task-scoped authorisation bound at creation: tools it
        // covers do not need a blanket grant. The template starts
        // unconfirmed; fires hold those calls until the user confirms it
        // in Settings (and only when the unattended mode opts task scopes in).
        val (taskAuth, taskAuthError) =
            me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates.parse(
                "cron:pending", input["task_auth"],
            )
        if (taskAuthError != null) {
            return ValidationError("bad_task_auth", taskAuthError)
        }
        val coveredByTaskAuth = taskAuth?.toolNames.orEmpty()
        ToolApprovalDefaults.headlessAuthorizationDetail(
            toolNames = actions.mapNotNull { el ->
                (el as? JsonObject)?.let { (it["tool"] as? JsonPrimitive)?.contentOrNull }
            }.filter { it !in coveredByTaskAuth },
            snapshot = approval,
            kind = "job",
        )?.let { return ValidationError("authorization_required", it) }
        return validateCommon(input)
    }

    /** Validates mode='llm' inputs. Expects no 'mode' field (fixed by tool). */
    fun validateLlm(input: JsonObject): ValidationError? {
        val prompt = (input["prompt"] as? JsonPrimitive)?.contentOrNull
        val actions = input["actions"] as? kotlinx.serialization.json.JsonArray
        if (prompt.isNullOrBlank() || actions != null)
            return ValidationError("mutual_exclusive", "schedule_job_llm requires prompt and forbids actions")
        if (prompt.length > 4000)
            return ValidationError("prompt_too_long",
                "prompt capped at 4000 chars (got ${prompt.length})")
        return validateCommon(input)
    }

    /** Shared checks: name, schedule_type, timing, bounds, timezone, max_runs, catchup, tags. */
    @Suppress("CyclomaticComplexMethod") // 线性校验清单，拆分会把同一份口径割裂成多段
    fun validateCommon(input: JsonObject): ValidationError? {
        val name = (input["name"] as? JsonPrimitive)?.contentOrNull
        if (name.isNullOrBlank() || name.length > 80) return ValidationError("bad_name", "name required, ≤80 chars")

        val scheduleType = (input["schedule_type"] as? JsonPrimitive)?.contentOrNull
        if (scheduleType != "once" && scheduleType != "cron")
            return ValidationError("bad_schedule_type", "schedule_type must be 'once' or 'cron'")

        // Type-specific
        val atUnixMs = (input["at_unix_ms"] as? JsonPrimitive)?.longOrNull
        val cronExpression = (input["cron_expression"] as? JsonPrimitive)?.contentOrNull
        when (scheduleType) {
            "once" -> {
                if (atUnixMs == null || cronExpression != null)
                    return ValidationError("mutual_exclusive", "schedule_type='once' requires at_unix_ms and forbids cron_expression")
            }
            "cron" -> {
                if (cronExpression.isNullOrBlank() || atUnixMs != null)
                    return ValidationError("mutual_exclusive", "schedule_type='cron' requires cron_expression and forbids at_unix_ms")
                CronExpressionParser.parse(cronExpression).onFailure {
                    return ValidationError("invalid_cron", it.message ?: "cron parse failed",
                        buildJsonObject {
                            put("examples", buildJsonArray {
                                add("0 9 * * MON-FRI"); add("@every 30m"); add("*/15 * * * *"); add("@daily")
                            })
                        })
                }
            }
        }

        // Bounds (cron only)
        val startAt = (input["start_at_unix_ms"] as? JsonPrimitive)?.longOrNull
        val endAt = (input["end_at_unix_ms"] as? JsonPrimitive)?.longOrNull
        if (endAt != null && startAt != null && endAt <= startAt)
            return ValidationError("bounds_inverted", "end_at_unix_ms must be > start_at_unix_ms")
        if (endAt != null && endAt < System.currentTimeMillis())
            return ValidationError("bounds_past", "end_at_unix_ms is in the past")

        // Timezone
        val tz = (input["timezone"] as? JsonPrimitive)?.contentOrNull
        if (!tz.isNullOrBlank() && runCatching { ZoneId.of(tz) }.isFailure)
            return ValidationError("bad_timezone", "unknown IANA zone: '$tz'")

        // max_runs — capped at MAX_HISTORY_RETENTION so a job's target is always within
        // the run history trim() retains; above it countSuccessful() would stay below
        // max_runs and the job would fire forever instead of stopping.
        val maxRuns = (input["max_runs"] as? JsonPrimitive)?.intOrNull
        if (maxRuns != null && maxRuns < 1)
            return ValidationError("max_runs_invalid", "max_runs must be >= 1")
        if (maxRuns != null && maxRuns > MAX_HISTORY_RETENTION)
            return ValidationError("max_runs_invalid", "max_runs must be <= $MAX_HISTORY_RETENTION")

        // catchup
        val catchup = (input["catchup"] as? JsonPrimitive)?.contentOrNull
        if (catchup != null && catchup !in setOf("skip", "fire_once", "fire_all"))
            return ValidationError("bad_catchup", "catchup must be 'skip', 'fire_once', or 'fire_all'")

        // Tags — comma-joined; reject anything that would break the LIKE query
        val tags = input["tags"] as? kotlinx.serialization.json.JsonArray
        tags?.forEach { tag ->
            val v = (tag as? JsonPrimitive)?.contentOrNull ?: return ValidationError("bad_tag", "tag is not a string")
            if (!v.matches(Regex("^[a-z0-9-]{1,40}$")))
                return ValidationError("bad_tag", "tag '$v' must be lowercase alphanumeric or dash, ≤40 chars")
        }

        return null
    }
}

// ---------- Tool factories ----------

private fun jobToJson(j: ScheduledJobEntity): JsonObject = buildJsonObject {
    put("id", j.id); put("name", j.name); put("description", j.description)
    put("assistant_id", j.assistantId)
    put("mode", j.mode); j.prompt?.let { put("prompt", it) }
    j.actionsJson?.let { put("actions", kotlinx.serialization.json.Json.parseToJsonElement(it)) }
    put("schedule_type", j.scheduleType)
    j.atUnixMs?.let { put("at_unix_ms", it) }
    j.cronExpression?.let { put("cron_expression", it) }
    j.timezone?.let { put("timezone", it) }
    j.startAtUnixMs?.let { put("start_at_unix_ms", it) }
    j.endAtUnixMs?.let { put("end_at_unix_ms", it) }
    j.maxRuns?.let { put("max_runs", it) }
    put("runs_so_far", j.runsSoFar)
    put("catchup", j.catchup)
    j.tags?.let {
        put("tags", buildJsonArray { it.split(",").filter { t -> t.isNotBlank() }.forEach { t -> add(t) } })
    }
    put("enabled", j.enabled)
    put("created_at_ms", j.createdAtMs)
    j.lastRunAtMs?.let { put("last_run_at_ms", it) }
    j.nextRunAtMs?.let { put("next_run_at_ms", it) }
}

/** Shared job-creation core used by schedule_job_direct, schedule_job_llm and the legacy shim. */
private suspend fun createScheduledJob(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    settingsStore: SettingsStore,
    obj: JsonObject,
    mode: String,
): String {
    val scheduleType = (obj["schedule_type"] as? JsonPrimitive)?.contentOrNull ?: error("schedule_type is required")
    val assistantId = (obj["assistant_id"] as? JsonPrimitive)?.contentOrNull
        ?: settingsStore.settingsFlow.value.getCurrentAssistant().id.toString()
    val tagsCsv = (obj["tags"] as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.joinToString(",")
    val nowMs = System.currentTimeMillis()

    val job = ScheduledJobEntity(
        id = Uuid.random().toString(),
        name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: error("name is required"),
        description = (obj["description"] as? JsonPrimitive)?.contentOrNull?.take(500),
        assistantId = assistantId,
        scheduleType = scheduleType,
        atUnixMs = (obj["at_unix_ms"] as? JsonPrimitive)?.longOrNull,
        cronExpression = (obj["cron_expression"] as? JsonPrimitive)?.contentOrNull,
        timezone = (obj["timezone"] as? JsonPrimitive)?.contentOrNull,
        startAtUnixMs = (obj["start_at_unix_ms"] as? JsonPrimitive)?.longOrNull,
        endAtUnixMs = (obj["end_at_unix_ms"] as? JsonPrimitive)?.longOrNull,
        maxRuns = (obj["max_runs"] as? JsonPrimitive)?.intOrNull,
        catchup = (obj["catchup"] as? JsonPrimitive)?.contentOrNull ?: "fire_once",
        mode = mode,
        prompt = (obj["prompt"] as? JsonPrimitive)?.contentOrNull,
        actionsJson = (obj["actions"] as? kotlinx.serialization.json.JsonArray)?.toString(),
        tags = tagsCsv,
        enabled = true,
        createdAtMs = nowMs,
    )
    repo.upsert(job)
    // Bind the creation-time task-scope template to this job (unconfirmed
    // until the user confirms it in Settings). Absent task_auth, any stale
    // template for a reused id is dropped.
    val (taskAuth, _) = me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates.parse(
        "cron:${job.id}", obj["task_auth"],
    )
    if (taskAuth != null && mode == "direct") {
        me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates.put(taskAuth)
    } else {
        me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates.remove("cron:${job.id}")
    }
    scheduler.schedule(job)
    return buildJsonObject { put("success", true); put("job", jobToJson(job)) }.toString()
}

private fun taskAuthProperty(): JsonObject = buildJsonObject {
    put("type", "object")
    put(
        "description",
        "Optional task-scoped authorisation for direct actions: {tools:[exact tool names], " +
            "lifetime_minutes?:1..240, max_uses?:int, destinations?:{tool:[{kind:http,scheme,host," +
            "path_prefix?}|{kind:file,path_prefix}|{kind:ssh_host,host_id}]}}. Covered tools need " +
            "no blanket grant; the scope starts unconfirmed and the user confirms it in Settings. " +
            "Shell-class tools are capped at 30 minutes and 20 uses. Per-call-confirmation tools " +
            "can never be included.",
    )
}

private fun scheduleTimingProperties(): JsonObject = buildJsonObject {
    put("schedule_type", buildJsonObject {
        put("type","string"); put("enum", buildJsonArray { add("once"); add("cron") })
        put("description", "once = fire a single time at at_unix_ms; cron = recur per cron_expression")
    })
    put("at_unix_ms", buildJsonObject {
        put("type","integer")
        put("description", "Absolute fire time in epoch milliseconds (required for schedule_type=once)")
    })
    put("cron_expression", buildJsonObject {
        put("type","string")
        put("description", "5-field UNIX cron (min hour dom mon dow); aliases @hourly/@daily/@weekly/@monthly/@yearly and @every 30m are accepted (required for schedule_type=cron)")
    })
    put("timezone", buildJsonObject {
        put("type","string")
        put("description", "IANA zone id (e.g. Asia/Shanghai) used for cron evaluation; defaults to the device zone")
    })
    put("start_at_unix_ms", buildJsonObject {
        put("type","integer")
        put("description", "Optional earliest fire time (epoch ms); cron fires before this are suppressed")
    })
    put("end_at_unix_ms", buildJsonObject {
        put("type","integer")
        put("description", "Optional latest fire time (epoch ms); the job is disabled after it")
    })
    put("max_runs", buildJsonObject {
        put("type","integer"); put("minimum", 1); put("maximum", MAX_HISTORY_RETENTION)
        put("description", "Optional cap on total executions; the job auto-disables after reaching it")
    })
    put("catchup", buildJsonObject {
        put("type","string"); put("enum", buildJsonArray { add("skip"); add("fire_once"); add("fire_all") })
        put("description", "What to do about missed fire windows after reboot/process kill: skip them, fire once collapsed, or fire every missed window")
    })
}

private fun scheduleMetaProperties(): JsonObject = buildJsonObject {
    put("name", buildJsonObject {
        put("type","string")
        put("description", "Unique human-readable job name used for listing and updates")
    })
    put("description", buildJsonObject {
        put("type","string")
        put("description", "Optional free-text note about what this job does (not shown to the fired run)")
    })
    put("tags", buildJsonObject {
        put("type","array"); put("items", buildJsonObject { put("type","string") })
        put("description", "Optional labels for grouping/filtering jobs")
    })
    put("assistant_id", buildJsonObject {
        put("type","string")
        put("description", "Assistant the job runs as; defaults to the current assistant")
    })
}

/**
 * Schedule a job with a fixed list of tool calls. Prefer for deterministic side
 * effects — the exact actions run at fire time with no model reasoning involved.
 */
fun scheduleJobDirectTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    settingsStore: SettingsStore,
    knownToolNamesProvider: () -> List<String>,
    approvalSnapshot: suspend () -> ToolApprovalDefaults.HeadlessApprovalSnapshot,
): Tool = Tool(
    name = "schedule_job_direct",
    description = """
        Alias of schedule_job with action="direct"; prefer schedule_job for new callers.
        Schedule a recurring or one-shot job that runs a fixed list of tool calls at
        fire time. Deterministic — no model reasoning involved. timing: 'once'
        (at_unix_ms) or cron (5-field, aliases @hourly/@daily/@every 30m). Timezone
        defaults to device; pass IANA id to override. catchup governs missed windows
        after reboot/process kill: skip / fire_once / fire_all.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                scheduleMetaProperties().forEach { (k, v) -> put(k, v) }
                put("actions", buildJsonObject {
                    put("type","array")
                    put("items", buildJsonObject {
                        put("type","object")
                        put("properties", buildJsonObject {
                            put("tool", buildJsonObject {
                                put("type","string")
                                put("description", "Tool name to invoke; must be registered for the assistant")
                            })
                            put("args", buildJsonObject {
                                put("type","object")
                                put("description", "Arguments object matching that tool's input schema")
                            })
                        })
                        put("required", buildJsonArray { add("tool"); add("args") })
                    })
                })
                scheduleTimingProperties().forEach { (k, v) -> put(k, v) }
                put("task_auth", taskAuthProperty())
            },
            required = listOf("name","actions","schedule_type"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        ScheduleJobValidator.validateDirect(obj, knownToolNamesProvider(), approvalSnapshot())?.let { err ->
            return@Tool textPart(errEnvelope(err.code, err.detail, err.extra))
        }
        textPart(createScheduledJob(repo, scheduler, settingsStore, obj, "direct"))
    },
)

/**
 * Schedule a job that prompts an assistant at fire time. Prefer for reasoning
 * tasks where the exact steps can't be fixed in advance.
 */
fun scheduleJobLlmTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    settingsStore: SettingsStore,
): Tool = Tool(
    name = "schedule_job_llm",
    description = """
        Alias of schedule_job with action="llm"; prefer schedule_job for new callers.
        Schedule a recurring or one-shot job that prompts an assistant at fire time.
        The assistant reasons about what to do when the job fires — prefer for tasks
        where the exact steps can't be fixed in advance. timing: 'once' (at_unix_ms)
        or cron (5-field, aliases @hourly/@daily/@every 30m). Timezone defaults to
        device; pass IANA id to override. catchup governs missed windows after
        reboot/process kill: skip / fire_once / fire_all.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                scheduleMetaProperties().forEach { (k, v) -> put(k, v) }
                put("prompt", buildJsonObject {
                    put("type","string")
                    put("description", "Prompt sent to the assistant when the job fires")
                })
                scheduleTimingProperties().forEach { (k, v) -> put(k, v) }
            },
            required = listOf("name","prompt","schedule_type"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        ScheduleJobValidator.validateLlm(obj)?.let { err ->
            return@Tool textPart(errEnvelope(err.code, err.detail, err.extra))
        }
        textPart(createScheduledJob(repo, scheduler, settingsStore, obj, "llm"))
    },
)

/**
 * Unified scheduling entrypoint. `action` selects direct (fixed tool calls)
 * or llm (prompt at fire time); the legacy `mode` field is still accepted.
 * schedule_job_direct / schedule_job_llm remain as aliases for compatibility.
 */
fun scheduleJobTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
    settingsStore: SettingsStore,
    knownToolNamesProvider: () -> List<String>,
    approvalSnapshot: suspend () -> ToolApprovalDefaults.HeadlessApprovalSnapshot,
): Tool = Tool(
    name = "schedule_job",
    description = """
        Schedule a recurring or one-shot job. action: 'direct' (fixed tool calls at fire
        time — prefer for deterministic side effects) or 'llm' (prompts an assistant for
        reasoning tasks); the legacy field name 'mode' is accepted as an alias for action.
        timing: 'once' or cron (5-field, aliases @hourly/@daily/@every 30m).
        Timezone defaults to device; pass IANA id to override. catchup governs missed
        windows after reboot/process kill: skip / fire_once / fire_all.
        Example: {"name":"morning","action":"llm","prompt":"Summarize today","schedule_type":"cron","cron_expression":"@daily"}
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type","string") })
                put("description", buildJsonObject { put("type","string") })
                put("tags", buildJsonObject { put("type","array"); put("items", buildJsonObject { put("type","string") }) })
                put("assistant_id", buildJsonObject { put("type","string") })
                put("action", buildJsonObject {
                    put("type","string"); put("enum", buildJsonArray { add("llm"); add("direct") })
                    put("description", "direct = fixed tool calls at fire time; llm = prompt an assistant")
                })
                put("mode", buildJsonObject {
                    put("type","string"); put("enum", buildJsonArray { add("llm"); add("direct") })
                    put("description", "Legacy alias for action; prefer action")
                })
                put("prompt", buildJsonObject {
                    put("type","string")
                    put("description", "Prompt sent to the assistant when the job fires")
                })
                put("actions", buildJsonObject {
                    put("type","array")
                    put("items", buildJsonObject {
                        put("type","object")
                        put("properties", buildJsonObject {
                            put("tool", buildJsonObject {
                                put("type","string")
                                put("description", "Tool name to invoke; must be registered for the assistant")
                            })
                            put("args", buildJsonObject {
                                put("type","object")
                                put("description", "Arguments object matching that tool's input schema")
                            })
                        })
                        put("required", buildJsonArray { add("tool"); add("args") })
                    })
                })
                scheduleTimingProperties().forEach { (k, v) -> put(k, v) }
                put("task_auth", taskAuthProperty())
            },
            required = listOf("name","schedule_type"),
        )
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        ScheduleJobValidator.validate(obj, knownToolNamesProvider(), approvalSnapshot())?.let { err ->
            return@Tool textPart(errEnvelope(err.code, err.detail, err.extra))
        }
        val mode = ScheduleJobValidator.resolvedMode(obj) ?: error("action is required")
        textPart(createScheduledJob(repo, scheduler, settingsStore, obj, mode))
    },
)

fun listJobsTool(repo: ScheduledJobRepository): Tool = Tool(
    name = "list_jobs",
    description = "List scheduled jobs. Optional filters: tag, mode, enabled.".trimIndent(),
    parameters = {
        InputSchema.Obj(properties = buildJsonObject {
            put("tag", buildJsonObject {
                put("type","string")
                put("description", "Optional: only list jobs carrying this tag")
            })
            put("mode", buildJsonObject { put("type","string"); put("enum", buildJsonArray { add("llm"); add("direct") }) })
            put("enabled", buildJsonObject {
                put("type","boolean")
                put("description", "Optional filter: true = only enabled jobs, false = only paused jobs")
            })
        })
    },
    execute = { input ->
        val obj = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val tag = (obj["tag"] as? JsonPrimitive)?.contentOrNull
        val mode = (obj["mode"] as? JsonPrimitive)?.contentOrNull
        val enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull
        val rows = repo.listFiltered(tag, mode, enabled)
        textPart(buildJsonObject {
            put("jobs", buildJsonArray { rows.forEach { add(jobToJson(it)) } })
        }.toString())
    },
)

/**
 * Deletes a scheduled job and reports the outcome as tool-output JSON. The job
 * row goes first, judged by affected rows: a missing id reports not_found
 * without touching the scheduler or run history. A fire racing the delete
 * finds no row and no-ops in the worker, so cancelling after the row delete
 * cannot resurrect the job.
 */
internal suspend fun deleteScheduledJob(
    repo: ScheduledJobRepository,
    runRepo: ScheduledJobRunRepository,
    cancelScheduled: (String) -> Unit,
    id: String,
): String {
    if (repo.deleteById(id) == 0) {
        return errEnvelope("not_found", "no job with id '$id'")
    }
    cancelScheduled(id)
    runRepo.deleteAllForJob(id)
    return buildJsonObject { put("success", true); put("id", id) }.toString()
}

fun deleteJobTool(
    repo: ScheduledJobRepository,
    runRepo: ScheduledJobRunRepository,
    scheduler: CronJobScheduler,
): Tool = Tool(
    name = "delete_job",
    description = "Permanently delete a scheduled job and its run history.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type","string"); put("description","Job id from list_jobs / create response") })
            },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObjectOrNull?.optString("id")
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        textPart(deleteScheduledJob(repo, runRepo, scheduler::cancel, id))
    },
)

fun pauseJobTool(repo: ScheduledJobRepository, scheduler: CronJobScheduler): Tool = Tool(
    name = "pause_job",
    description = "Pause a job — keeps the row but stops future fires until resume_job.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type","string"); put("description","Job id from list_jobs / create response") }) },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObjectOrNull?.optString("id")
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        repo.update(job.copy(enabled = false))
        scheduler.cancel(id)
        textPart(buildJsonObject { put("success", true); put("id", id) }.toString())
    },
)

fun resumeJobTool(repo: ScheduledJobRepository, scheduler: CronJobScheduler): Tool = Tool(
    name = "resume_job",
    description = "Resume a paused job — re-enables future fires.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type","string"); put("description","Job id from list_jobs / create response") }) },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObjectOrNull?.optString("id")
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        val updated = job.copy(enabled = true)
        repo.update(updated)
        scheduler.schedule(updated)
        textPart(buildJsonObject { put("success", true); put("id", id) }.toString())
    },
)

fun triggerJobNowTool(
    repo: ScheduledJobRepository,
    scheduler: CronJobScheduler,
): Tool = Tool(
    name = "trigger_job_now",
    description = "Manually fire a scheduled job immediately. Goes through the normal worker (HARDLINE checks, history row, concurrent-skip semantics). Does NOT affect the regular schedule.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", buildJsonObject { put("type","string"); put("description","Job id from list_jobs / create response") }) },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObjectOrNull?.optString("id")
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        val job = repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        if (!job.enabled) {
            return@Tool textPart(errEnvelope("job_disabled",
                "job '$id' is paused; resume it with resume_job first"))
        }
        scheduler.triggerNow(id)
        textPart(buildJsonObject {
            put("success", true)
            put("run_id", Uuid.random().toString())          // synthetic placeholder; the real row is written by the worker
            put("fired_at_ms", System.currentTimeMillis())
        }.toString())
    },
)

fun getJobHistoryTool(
    repo: ScheduledJobRepository,
    runRepo: ScheduledJobRunRepository,
): Tool = Tool(
    name = "get_job_history",
    description = "Return the most recent fires of a scheduled job, newest first. NOTE: despite the name, this lists history entries (list semantics); the canonical name going forward is list_job_history.".trimIndent(),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject { put("type","string"); put("description","Job id from list_jobs / create response") })
                put("limit", buildJsonObject { put("type","integer"); put("minimum", 1); put("maximum", 100) })
            },
            required = listOf("id"),
        )
    },
    execute = { input ->
        val id = input.jsonObjectOrNull?.optString("id")
            ?: return@Tool textPart(errEnvelope("missing_id", "id is required"))
        repo.getById(id)
            ?: return@Tool textPart(errEnvelope("not_found", "no job with id '$id'"))
        val limit = (input.jsonObjectOrNull?.get("limit") as? JsonPrimitive)?.intOrNull?.coerceIn(1, 100) ?: 20
        val rows = runRepo.getRecent(id, limit)
        textPart(buildJsonObject {
            put("runs", buildJsonArray {
                rows.forEach { r -> add(buildJsonObject {
                    put("id", r.id); put("scheduled_at_ms", r.scheduledAtMs)
                    put("started_at_ms", r.startedAtMs)
                    r.finishedAtMs?.let { put("finished_at_ms", it) }
                    put("outcome", r.outcome); put("mode", r.mode)
                    r.conversationId?.let { put("conversation_id", it) }
                    r.errorMessage?.let { put("error_message", it) }
                }) }
            })
        }.toString())
    },
)
