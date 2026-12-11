package me.rerere.rikkahub.data.ai.tools.local

import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.AgentTurnTracker
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.ActionLogEntry

internal val ALLOWED_BY = setOf("text", "content_description", "view_id_resource_name")

internal fun findMatches(
    root: AccessibilityNodeInfo,
    by: String,
    value: String,
): List<AccessibilityNodeInfo> {
    return when (by) {
        "view_id_resource_name" -> root.findAccessibilityNodeInfosByViewId(value).orEmpty()
        "text" -> root.findAccessibilityNodeInfosByText(value).orEmpty().filter {
            it.text?.toString() == value
        }
        "content_description" -> {
            val out = mutableListOf<AccessibilityNodeInfo>()
            fun walk(n: AccessibilityNodeInfo) {
                if (n.contentDescription?.toString() == value) out.add(n)
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { walk(it) }
                }
            }
            walk(root)
            out
        }
        else -> emptyList()
    }
}

internal fun parseSelector(input: kotlinx.serialization.json.JsonElement): Triple<String?, String?, String?> {
    val obj = input as? JsonObject ?: return Triple(null, null, null)
    val by = obj.optString("by")
    val value = obj.optString("value")
    val pkg = obj.optString("package_name")
    return Triple(by, value, pkg)
}

fun findNodeTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "find_node",
    description = """
        Find accessibility nodes in the active window matching a selector. by: text |
        content_description | view_id_resource_name. Returns {matches: [...]} with at most 50
        node summaries. Use read_window_tree first to see what's available, then this for
        targeted lookups. Prefer phone_use for everyday phone operation.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("by", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("text"); add("content_description"); add("view_id_resource_name") })
                    put("description", "Selector axis")
                })
                put("value", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact value to match")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional foreground package guard")
                })
            },
            required = listOf("by", "value")
        )
    },
    execute = { input ->
        blockedForegroundEnvelope()?.let { return@Tool listOf(UIMessagePart.Text(it.toString())) }
        me.rerere.rikkahub.service.RikkaAccessibilityService.instance?.let { wakeScreenIfNeeded(it) }
        val (by, value, pkgFilter) = parseSelector(input)
        if (by == null || by !in ALLOWED_BY || value == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "missing_param", message = "by must be one of [text, content_description, view_id_resource_name] and value is required").toString()
                )
            )
        }
        val payload = AccessibilityServiceHandle.withService { svc ->
            val root = svc.rootInActiveWindow
            if (root == null) {
                return@withService ToolErrors.envelopeFor(error = "no_active_window", message = "no_active_window", extra = ToolErrors.extraOf("matches" to buildJsonArray {}))
            }
            val pkg = root.packageName?.toString().orEmpty()
            if (pkgFilter != null && pkgFilter != pkg) {
                return@withService ToolErrors.envelopeFor(error = "wrong_foreground_app", message = "wrong_foreground_app", extra = ToolErrors.extraOf("current" to pkg, "matches" to buildJsonArray {}))
            }
            val matches = findMatches(root, by, value).take(50)
            svc.appendLog(
                ActionLogEntry(
                    type = "find_node",
                    paramsSummary = "$by=\"${value.take(40)}\" -> ${matches.size}",
                    success = true,
                    timestampMs = System.currentTimeMillis(),
                )
            )
            buildJsonObject {
                put("matches", buildJsonArray {
                    matches.forEachIndexed { i, n -> add(nodeToJson(n, root.windowId, i)) }
                })
            }
        }
        streamer.streamIfHeadless(invocationContext, "FindNode $by=\"${value.take(30)}\"")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun clickNodeTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "click_node",
    description = """
        Find an accessibility node by selector and tap it via ACTION_CLICK. If the matched node
        is not clickable but a clickable ancestor exists, the ancestor is clicked instead.
        nth (default 0) disambiguates when multiple nodes match. Returns {success, clicked, ...}
        or a structured error.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("node_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Node handle from read_window_tree/find_node (\"windowId:index\"). Preferred over by/value; on a stale id you get stale_node_id and should re-read the tree.")
                })
                put("by", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("text"); add("content_description"); add("view_id_resource_name") })
                    put("description", "Selector axis: visible text, contentDescription, or Android view id")
                })
                put("value", buildJsonObject {
                    put("type", "string")
                    put("description", "Exact value to match on the chosen axis")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional: fail unless the foreground package equals this")
                })
                put("nth", buildJsonObject {
                    put("type", "integer")
                    put("description", "Zero-based index when multiple nodes match (default 0)")
                })
            },
            required = listOf("by", "value")
        )
    },
    execute = { input ->
        blockedForegroundEnvelope()?.let { return@Tool listOf(UIMessagePart.Text(it.toString())) }
        AgentTurnTracker.recordAutomationAction()
        me.rerere.rikkahub.service.RikkaAccessibilityService.instance?.let { wakeScreenIfNeeded(it) }
        val (by, value, pkgFilter) = parseSelector(input)
        val nth = (input as? kotlinx.serialization.json.JsonObject)?.optInt("nth") ?: 0
        if (by == null || by !in ALLOWED_BY || value == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "missing_param", message = "by must be one of [text, content_description, view_id_resource_name] and value is required").toString()
                )
            )
        }
        if (nth < 0) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = "nth must be >= 0", hint = "Check the parameter values and retry with corrected arguments.").toString()
                )
            )
        }
        val payload = AccessibilityServiceHandle.withService { svc ->
            val root = svc.rootInActiveWindow
            if (root == null) {
                return@withService ToolErrors.envelopeFor(error = "no_active_window", message = "no_active_window")
            }
            val pkg = root.packageName?.toString().orEmpty()
            if (pkgFilter != null && pkgFilter != pkg) {
                return@withService ToolErrors.envelopeFor(error = "wrong_foreground_app", message = "wrong_foreground_app", extra = ToolErrors.extraOf("current" to pkg))
            }
            val matches = findMatches(root, by, value)
            if (matches.isEmpty()) {
                return@withService ToolErrors.envelopeFor(error = "no_match", message = "no_match")
            }
            if (nth >= matches.size) {
                return@withService ToolErrors.envelopeFor(error = "nth_out_of_range", message = "nth_out_of_range", extra = ToolErrors.extraOf("available" to matches.size))
            }
            val target = matches[nth]
            val clickable = svc.resolveClickable(target)
                ?: return@withService ToolErrors.envelopeFor(error = "no_clickable_ancestor", message = "no_clickable_ancestor")
            val ok = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            svc.appendLog(
                ActionLogEntry(
                    type = "click_node",
                    paramsSummary = "$by=\"${value.take(40)}\" nth=$nth -> ${if (ok) "ok" else "fail"}",
                    success = ok,
                    timestampMs = System.currentTimeMillis(),
                )
            )
            buildJsonObject {
                put("success", ok)
                put("clicked", buildJsonObject {
                    val rect = android.graphics.Rect()
                    clickable.getBoundsInScreen(rect)
                    put("bounds", buildJsonArray {
                        add(rect.left); add(rect.top); add(rect.right); add(rect.bottom)
                    })
                    put("text", clickable.text?.toString() ?: "")
                    put("resolved_via_ancestor", clickable !== target)
                })
            }
        }
        streamer.streamIfHeadless(invocationContext, "ClickNode $by=\"${value.take(30)}\"")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/**
 * Type text into an editable accessibility node by selector. Works on standard input fields
 * (URL bars, search boxes, form fields, IME-driven text views). Does NOT work on terminals
 * like Termux because they render to a Surface and do not expose editable nodes; for Termux
 * use termux_run_command instead.
 */
fun setTextTool(
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "set_text",
    description = """
        Type/replace text in an on-screen editable field (URL bars, search, forms), located
        by selector. NOT for native-rendered terminals (Termux) — run those via
        termux_run_command.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("node_id", buildJsonObject {
                    put("type", "string")
                    put("description", "Node handle from read_window_tree/find_node (\"windowId:index\"). Preferred over by/value; on a stale id you get stale_node_id and should re-read the tree.")
                })
                put("by", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("text"); add("content_description"); add("view_id_resource_name") })
                    put("description", "Selector axis to find the editable node")
                })
                put("value", buildJsonObject {
                    put("type", "string")
                    put("description", "Selector value to match against")
                })
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The text to set on the matched node")
                })
                put("package_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional foreground package guard")
                })
                put("nth", buildJsonObject {
                    put("type", "integer")
                    put("description", "Zero-based index when multiple nodes match (default 0)")
                })
            },
            required = listOf("by", "value", "text")
        )
    },
    execute = { input ->
        blockedForegroundEnvelope()?.let { return@Tool listOf(UIMessagePart.Text(it.toString())) }
        AgentTurnTracker.recordAutomationAction()
        me.rerere.rikkahub.service.RikkaAccessibilityService.instance?.let { wakeScreenIfNeeded(it) }
        val (by, value, pkgFilter) = parseSelector(input)
        val nth = (input as? kotlinx.serialization.json.JsonObject)?.optInt("nth") ?: 0
        val newText = (input as? kotlinx.serialization.json.JsonObject)?.optString("text")
        if (by == null || by !in ALLOWED_BY || value == null || newText == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "missing_param", message = "by, value, and text are required; by must be one of [text, content_description, view_id_resource_name]").toString()
                )
            )
        }
        if (nth < 0) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(error = "invalid_argument", message = "nth must be >= 0", hint = "Check the parameter values and retry with corrected arguments.").toString()
                )
            )
        }
        val payload = AccessibilityServiceHandle.withService { svc ->
            val root = svc.rootInActiveWindow
                ?: return@withService ToolErrors.envelopeFor(error = "no_active_window", message = "no_active_window")
            val pkg = root.packageName?.toString().orEmpty()
            if (pkgFilter != null && pkgFilter != pkg) {
                return@withService ToolErrors.envelopeFor(error = "wrong_foreground_app", message = "wrong_foreground_app", extra = ToolErrors.extraOf("current" to pkg))
            }
            val matches = findMatches(root, by, value)
            if (matches.isEmpty()) {
                return@withService ToolErrors.envelopeFor(error = "no_match", message = "no_match")
            }
            if (nth >= matches.size) {
                return@withService ToolErrors.envelopeFor(error = "nth_out_of_range", message = "nth_out_of_range", extra = ToolErrors.extraOf("available" to matches.size))
            }
            val target = matches[nth]
            // ACTION_SET_TEXT requires the node to be editable. Walk up the parent chain
            // looking for one - some apps wrap their EditText in a non-editable container.
            var editable: AccessibilityNodeInfo? = target
            while (editable != null && !editable.isEditable) {
                editable = editable.parent
            }
            if (editable == null) {
                return@withService ToolErrors.envelopeFor(error = "node_not_editable", message = "node_not_editable", hint = "The matched node is not an editable input. Terminals (Termux) render natively and do not expose editable nodes; use termux_run_command instead.")
            }
            val args = android.os.Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    newText
                )
            }
            val ok = editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            svc.appendLog(
                ActionLogEntry(
                    type = "set_text",
                    paramsSummary = "$by=\"${value.take(30)}\" -> \"${newText.take(30)}\"",
                    success = ok,
                    timestampMs = System.currentTimeMillis(),
                )
            )
            buildJsonObject {
                put("success", ok)
                if (!ok) put("reason", "action_rejected")
                put("set_to", newText)
            }
        }
        streamer.streamIfHeadless(invocationContext, "SetText $by=\"${value.take(20)}\" -> \"${newText.take(20)}\"")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
