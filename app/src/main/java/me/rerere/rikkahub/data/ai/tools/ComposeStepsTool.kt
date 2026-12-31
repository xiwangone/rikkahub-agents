package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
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

/**
 * Lightweight step composition: run a short ordered list of already-enabled
 * tools in one call, referencing earlier outputs, with simple conditions.
 * Deliberately not a scripting language: no loops, no variables beyond
 * `$ref`, at most [MAX_STEPS] steps and one total timeout.
 *
 * Approval grading: the compose call asks once for the whole batch
 * whenever any step would ask (the card shows every step). Any batch —
 * read-only or with write steps — may be granted for the chat session
 * ([isComposeStepsChatScopeEligible]); compose_steps itself is never
 * yolo / always-allow (NO_ALWAYS_ALLOW), and steps that require their own
 * per-call confirmation (NO_ALWAYS_ALLOW, e.g. delete-class tools) are
 * refused here and must be called directly, unless the step is a
 * dry_run preview. Hardline checks run per step on the resolved args.
 */
internal const val COMPOSE_STEPS_TOOL_NAME = "compose_steps"
internal const val COMPOSE_MAX_STEPS = 50
internal const val COMPOSE_DEFAULT_TIMEOUT_MS = 120_000L
internal const val COMPOSE_MAX_TIMEOUT_MS = 600_000L
private const val COMPOSE_OUTPUT_CAP_CHARS = 64_000
private const val COMPOSE_DISPLAY_CAP_CHARS = 4_000

/** Tools whose approval depends on the resolved path (needsApprovalForPath*). */
private val COMPOSE_PATH_GATED_TOOLS = setOf(
    "workspace_write_file",
    "workspace_edit_file",
    "workspace_create_folder",
    "workspace_delete_file",
    "workspace_move_file",
    "workspace_copy_file",
    "workspace_apply_edits",
)

private fun argsContainRef(element: JsonElement): Boolean = when (element) {
    is JsonPrimitive -> element.isString && element.content.contains("\$ref:")
    is JsonArray -> element.any { argsContainRef(it) }
    is JsonObject -> element.containsKey("\$ref") ||
        element.values.any { argsContainRef(it) }
    else -> false
}

private data class ComposeStep(
    val index: Int,
    val toolName: String,
    val args: JsonObject,
    val condition: JsonElement?,
)

private data class StepOutcome(
    val index: Int,
    val toolName: String,
    val status: String,
    val output: JsonElement?,
    val errorText: String?,
)

fun composeStepsTool(toolsProvider: () -> List<Tool>): Tool = Tool(
    name = COMPOSE_STEPS_TOOL_NAME,
    description =
        "Run a short ordered sequence of other enabled tools in one call. Use when the steps are " +
            "known up front and later steps only need values from earlier outputs; prefer plain " +
            "sequential calls when you need to reason between steps. Each step: {tool, args, when?}. " +
            "Reference an earlier output field inside args with a string \"\$ref:<stepIndex>.<field.path>\" " +
            "(whole string keeps the typed value), embedded in a larger string such as " +
            "\"prefix \$ref:0.stdout suffix\" (scalars render as text, objects/arrays as JSON), " +
            "or {\"\$ref\": \"<stepIndex>.<field.path>\"}. when gates a step: " +
            "\"success\"/\"failure\" (previous step), or {step, status: \"success\"|\"failure\"}, or " +
            "{step, field, equals}. Without when, a step runs unless an earlier step failed " +
            "(when-gated steps still evaluate, so a recovery step can run after a failure). " +
            "At most $COMPOSE_MAX_STEPS steps; timeout_ms caps the whole sequence " +
            "(default $COMPOSE_DEFAULT_TIMEOUT_MS, max $COMPOSE_MAX_TIMEOUT_MS). No loops and no " +
            "nesting compose_steps or ask_user. Embedded \$ref is a plain text substitution: " +
            "when the referenced value may contain newlines or quotes, pass it as a whole-string " +
            "reference rather than embedding it in a command. Approval is one card for the whole " +
            "batch; any batch (read-only or with writes) can be allowed for the chat session, " +
            "and compose_steps never gets a persistent always-allow. Steps needing their own " +
            "per-call confirmation " +
            "(for example delete-class tools) are refused here; call those directly. " +
            "Example: {\"steps\":[{\"tool\":\"list_files\",\"args\":{\"path\":\"/sdcard/Download\"}}," +
            "{\"tool\":\"write_text_file\",\"args\":{\"path\":\"/sdcard/Download/index.txt\"," +
            "\"content\":\"\$ref:0.files\"},\"when\":\"success\"}]}",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("steps", buildJsonObject {
                    put("type", "array")
                    put("description", "Ordered steps, 1..$COMPOSE_MAX_STEPS")
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("tool", buildJsonObject {
                                put("type", "string")
                                put("description", "Name of an enabled tool")
                            })
                            put("args", buildJsonObject {
                                put("type", "object")
                                put("description", "Arguments for that tool; \$ref strings reference earlier outputs")
                            })
                            put("when", buildJsonObject {
                                put(
                                    "description",
                                    "\"success\"/\"failure\", or {step, status}, or {step, field, equals}",
                                )
                            })
                        })
                        put("required", buildJsonArray { add("tool") })
                    })
                })
                put("timeout_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Total timeout for the sequence in milliseconds")
                })
            },
            required = listOf("steps"),
        )
    },
    needsApproval = { input ->
        // Ask when any step would ask on its own (dry_run previews do not).
        // Path-gated steps whose args carry a $ref also ask: the approval
        // check sees the placeholder path (e.g. /workspace/$ref:0.name looks
        // writable), while the resolved path may land outside writable
        // roots. This stays chat-scope eligible, so an already-granted
        // session sees no extra prompt.
        runCatching {
            val toolsByName = toolsProvider().associateBy { it.name }
            parseComposeSteps(input).getOrNull().orEmpty().any { step ->
                val tool = toolsByName[step.toolName]
                tool != null && (tool.needsApproval(step.args) ||
                    (step.toolName in COMPOSE_PATH_GATED_TOOLS &&
                        argsContainRef(step.args) &&
                        !isDryRunPreview(step.toolName, step.args)))
            }
        }.getOrDefault(true)
    },
    execute = { input ->
        listOf(UIMessagePart.Text(runComposeSteps(toolsProvider(), input)))
    },
)

private fun parseComposeSteps(input: JsonElement): Result<List<ComposeStep>> {
    val obj = input.jsonObjectOrNull
        ?: return Result.failure(IllegalArgumentException("compose_steps input must be an object"))
    val steps = obj["steps"] as? JsonArray
        ?: return Result.failure(IllegalArgumentException("steps array is required"))
    if (steps.isEmpty() || steps.size > COMPOSE_MAX_STEPS) {
        return Result.failure(
            IllegalArgumentException("steps must contain 1..$COMPOSE_MAX_STEPS entries (got ${steps.size})"),
        )
    }
    val parsed = mutableListOf<ComposeStep>()
    for ((index, element) in steps.withIndex()) {
        val stepObj = element as? JsonObject
            ?: return Result.failure(IllegalArgumentException("step $index is not an object"))
        val toolName = (stepObj["tool"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return Result.failure(IllegalArgumentException("step $index missing tool name"))
        val args = stepObj["args"]?.let {
            it as? JsonObject
                ?: return Result.failure(IllegalArgumentException("step $index args must be an object"))
        } ?: JsonObject(emptyMap())
        parsed += ComposeStep(index, toolName, args, stepObj["when"])
    }
    return Result.success(parsed)
}

private fun composeError(error: String, message: String): String =
    ToolErrors.textFor(error, message)

internal suspend fun runComposeSteps(tools: List<Tool>, input: JsonElement): String {
    val steps = parseComposeSteps(input).getOrElse { e ->
        return composeError("invalid_argument", e.message ?: "invalid steps")
    }
    val toolsByName = tools.associateBy { it.name }
    // Pre-validate every step before executing any: a refused step must not
    // leave earlier side effects behind.
    for (step in steps) {
        toolsByName[step.toolName]
            ?: return composeError("unknown_tool", "step ${step.index}: tool '${step.toolName}' is not enabled")
        if (step.toolName == COMPOSE_STEPS_TOOL_NAME || step.toolName == "ask_user") {
            return composeError(
                "invalid_argument",
                "step ${step.index}: ${step.toolName} cannot run inside compose_steps; call it directly",
            )
        }
        if (!ToolApprovalDefaults.isAutoApprovable(step.toolName) &&
            !isDryRunPreview(step.toolName, step.args)
        ) {
            return composeError(
                "invalid_argument",
                "step ${step.index}: ${step.toolName} requires its own per-call confirmation; " +
                    "call it directly instead of composing it",
            )
        }
        HardlineCommandGuard.checkTool(step.toolName, step.args.toString())?.let { reason ->
            return composeError("hardline_blocked", "step ${step.index}: $reason")
        }
    }
    val timeoutMs = ((input.jsonObjectOrNull?.get("timeout_ms") as? JsonPrimitive)?.longOrNull
        ?: COMPOSE_DEFAULT_TIMEOUT_MS).coerceIn(1_000L, COMPOSE_MAX_TIMEOUT_MS)
    val outcomes = mutableListOf<StepOutcome>()
    val completed = withTimeoutOrNull(timeoutMs) {
        executeComposeSteps(toolsByName, steps, outcomes)
        true
    }
    val applied = outcomes.filter { it.status == "success" }.map { "${it.index}:${it.toolName}" }
    val failed = outcomes.filter { it.status == "failure" }
    return buildJsonObject {
        put("success", completed == true && failed.isEmpty())
        if (failed.isNotEmpty() && applied.isNotEmpty()) put("partial", true)
        put("applied", buildJsonArray { applied.forEach { add(it) } })
        put("steps", buildJsonArray {
            outcomes.forEach { outcome ->
                add(buildJsonObject {
                    put("index", outcome.index)
                    put("tool", outcome.toolName)
                    put("status", outcome.status)
                    outcome.output?.let { put("output", it) }
                    outcome.errorText?.let { put("error", it) }
                })
            }
        })
        if (completed == null) {
            put(
                "error",
                Json.parseToJsonElement(
                    composeError("timeout", "compose_steps exceeded total timeout of ${timeoutMs}ms"),
                ),
            )
        }
    }.toString()
}

private suspend fun executeComposeSteps(
    toolsByName: Map<String, Tool>,
    steps: List<ComposeStep>,
    outcomes: MutableList<StepOutcome>,
) {
    val outputs = mutableMapOf<Int, JsonElement?>()
    var halted = false
    for (step in steps) {
        val condition = step.condition
        val shouldRun = when {
            condition != null -> evaluateWhen(condition, step.index, outcomes, outputs)
            halted -> false
            else -> true
        }
        if (!shouldRun) {
            outcomes += StepOutcome(step.index, step.toolName, "skipped", null, null)
            outputs[step.index] = null
            continue
        }
        val outcome = runComposeStep(toolsByName, step, outputs)
        outcomes += outcome
        outputs[step.index] = outcome.output
        halted = outcome.status == "failure"
    }
}

private suspend fun runComposeStep(
    toolsByName: Map<String, Tool>,
    step: ComposeStep,
    outputs: Map<Int, JsonElement?>,
): StepOutcome {
    val tool = toolsByName[step.toolName]
        ?: return StepOutcome(
            step.index, step.toolName, "failure", null,
            composeError("unknown_tool", "tool '${step.toolName}' is not enabled"),
        )
    val resolvedArgs = resolveRefs(step.args, outputs).getOrElse { e ->
        return StepOutcome(
            step.index, step.toolName, "failure", null,
            composeError("invalid_argument", "step ${step.index}: ${e.message}"),
        )
    }
    HardlineCommandGuard.checkTool(step.toolName, resolvedArgs.toString())?.let { reason ->
        return StepOutcome(
            step.index, step.toolName, "failure", null,
            composeError("hardline_blocked", "step ${step.index}: $reason"),
        )
    }
    val parts = runCatching { tool.execute(resolvedArgs) }.getOrElse { e ->
        if (e is CancellationException) throw e
        return StepOutcome(
            step.index, step.toolName, "failure", null,
            composeError("tool_failed", "step ${step.index} ${step.toolName}: ${e.message ?: e::class.simpleName}"),
        )
    }
    val text = parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        .take(COMPOSE_OUTPUT_CAP_CHARS)
    val errorSummary = ToolErrors.errorSummaryIn(parts)
    val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
    val displayOutput = parsed ?: JsonPrimitive(text.take(COMPOSE_DISPLAY_CAP_CHARS))
    return if (errorSummary != null) {
        StepOutcome(step.index, step.toolName, "failure", displayOutput, text.take(COMPOSE_DISPLAY_CAP_CHARS))
    } else {
        StepOutcome(step.index, step.toolName, "success", displayOutput, null)
    }
}

private val EMBEDDED_REF = Regex("\\\$ref:(\\d+(?:\\.[A-Za-z0-9_-]+)*)")

private fun renderRefForEmbedding(value: JsonElement): String = when (value) {
    is JsonPrimitive -> if (value.isString) value.content else value.toString()
    else -> value.toString()
}

/** Substitute embedded `$ref:<step>[.<path>]` occurrences inside a larger string. */
private fun resolveEmbeddedRefs(raw: String, outputs: Map<Int, JsonElement?>): String =
    EMBEDDED_REF.replace(raw) { match ->
        renderRefForEmbedding(lookupRef(match.groupValues[1], outputs))
    }

/**
 * Resolve `$ref:<step>[.<path>]` references. A whole-string reference keeps
 * the typed value; a reference embedded in a larger string (or in an object
 * key) renders scalars as text and objects/arrays as compact JSON.
 * `{"$ref": "..."}` objects resolve typed as before.
 */
internal fun resolveRefs(element: JsonElement, outputs: Map<Int, JsonElement?>): Result<JsonElement> =
    runCatching {
        when (element) {
            is JsonPrimitive -> {
                val raw = element.takeIf { it.isString }?.contentOrNull
                when {
                    raw == null -> element
                    raw.startsWith("\$ref:") &&
                        EMBEDDED_REF.matchEntire(raw) != null ->
                        lookupRef(raw.removePrefix("\$ref:"), outputs)
                    raw.contains("\$ref:") -> JsonPrimitive(resolveEmbeddedRefs(raw, outputs))
                    else -> element
                }
            }
            is JsonArray -> JsonArray(element.map { resolveRefs(it, outputs).getOrThrow() })
            is JsonObject -> {
                val ref = (element["\$ref"] as? JsonPrimitive)?.contentOrNull
                if (ref != null && element.size == 1) {
                    lookupRef(ref, outputs)
                } else {
                    JsonObject(
                        element.entries.associate { (key, value) ->
                            val resolvedKey =
                                if (key.contains("\$ref:")) resolveEmbeddedRefs(key, outputs) else key
                            resolvedKey to resolveRefs(value, outputs).getOrThrow()
                        },
                    )
                }
            }
        }
    }

/**
 * Whether this compose call may be covered by a chat-session grant. Any
 * parseable batch qualifies — read-only and write steps alike: the chat
 * grant is the session-level approval for compose_steps, a single call can
 * still be confirmed on its own, and compose_steps is never part of yolo /
 * always-allow (see NO_ALWAYS_ALLOW). Parse failures are refused so a
 * malformed call cannot ride a stored grant; nested compose_steps / ask_user
 * are rejected at run time.
 */
internal fun isComposeStepsChatScopeEligible(input: JsonElement): Boolean =
    parseComposeSteps(input).isSuccess

internal fun isComposeStepsChatScopeEligible(inputJson: String): Boolean =
    runCatching { Json.parseToJsonElement(inputJson) }.getOrNull()
        ?.let { isComposeStepsChatScopeEligible(it) } ?: false

private fun lookupRef(ref: String, outputs: Map<Int, JsonElement?>): JsonElement {
    val segments = ref.split(".").filter { it.isNotEmpty() }
    val stepIndex = segments.firstOrNull()?.toIntOrNull()
        ?: throw IllegalArgumentException("bad \$ref '$ref': expected \$ref:<stepIndex>[.<field>]")
    var current: JsonElement = outputs[stepIndex]
        ?: throw IllegalArgumentException("bad \$ref '$ref': step $stepIndex has no output")
    for (segment in segments.drop(1)) {
        current = when (val node = current) {
            is JsonObject -> node[segment]
                ?: throw IllegalArgumentException("bad \$ref '$ref': field '$segment' not found")
            is JsonArray -> segment.toIntOrNull()?.let { node.getOrNull(it) }
                ?: throw IllegalArgumentException("bad \$ref '$ref': index '$segment' not found")
            else -> throw IllegalArgumentException("bad \$ref '$ref': cannot read '$segment' from a scalar")
        }
    }
    return current
}

private fun evaluateWhen(
    condition: JsonElement,
    stepIndex: Int,
    outcomes: List<StepOutcome>,
    outputs: Map<Int, JsonElement?>,
): Boolean {
    fun statusOf(index: Int): String? = outcomes.firstOrNull { it.index == index }?.status
    val shorthand = (condition as? JsonPrimitive)?.contentOrNull
    if (shorthand != null) {
        return statusOf(stepIndex - 1) == shorthand
    }
    val obj = condition as? JsonObject ?: return false
    val target = (obj["step"] as? JsonPrimitive)?.intOrNull ?: (stepIndex - 1)
    val status = (obj["status"] as? JsonPrimitive)?.contentOrNull
    if (status != null) return statusOf(target) == status
    val field = (obj["field"] as? JsonPrimitive)?.contentOrNull ?: return false
    val expected = obj["equals"] ?: return false
    val actual = runCatching { lookupRef("$target.$field", outputs) }.getOrNull() ?: return false
    return actual == expected
}
