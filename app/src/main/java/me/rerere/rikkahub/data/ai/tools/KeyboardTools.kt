package me.rerere.rikkahub.data.ai.tools

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.keyboard.KeyboardApiClient
import me.rerere.rikkahub.data.keyboard.KeyboardCompanion
import me.rerere.rikkahub.data.keyboard.KeyboardGuideAction
import me.rerere.rikkahub.data.keyboard.resolveKeyboardGuideAction
import kotlinx.serialization.json.JsonArray

/**
 * LLM tools that drive the active text field through the co-signed agent-keyboard IME.
 *
 * Every tool funnels through [KeyboardApiClient], whose calls are bind- and
 * transaction-time-bounded, so no tool here can hang. Failures come back as a
 * [KeyboardApiClient.Failure] which [failureEnvelope] turns into a `{error, detail,
 * recovery}` object — the recovery text spells out the install / set-as-IME requirement
 * verbatim when that is the cause.
 *
 * Read tools (`keyboard_read_field`, `keyboard_editor_info`) ARE approval-gated: the
 * focused field and editor metadata routinely contain tokens, passwords, or card
 * numbers, and reading them pulls that content into model context. They are listed
 * in the privacy-reads section of [ToolApprovalDefaults.ALWAYS_ASK], alongside
 * clipboard reads. The side-effecting tools are listed in the same set. None need a
 * HARDLINE arm: typing a string into a focused field is not shell execution and the
 * keyboard itself refuses password / sensitive fields.
 */

// Shared precondition spelled out in every keyboard tool description so the model
// checks state first instead of guessing: companion keyboard installed, signature
// compatible, enabled, and set as the active IME. keyboard_status reports all four.
private const val KEYBOARD_PRECONDITION =
    " Precondition: the companion keyboard from the same release as this app must be " +
        "installed, signature-compatible, enabled, and set as the active keyboard. " +
        "Call keyboard_status first if unsure; it reports the state and the next " +
        "recovery action. Password and sensitive fields are always refused. " +
        "There is no multi-operation batch: sequence calls and read back to verify."

// Settle delay between committing typed text and firing Enter in keyboard_type(submit=true).
// Gives the target app a beat to commit the text and re-focus before the key event, which
// is what prevents the type/press_key race that garbles terminal input.
private const val SUBMIT_SETTLE_DELAY_MS = 120L

// keycode aliases the LLM is likely to use, mapped to android.view.KeyEvent constants.
private val KEY_NAME_ALIASES: Map<String, Int> = mapOf(
    "enter" to KeyEvent.KEYCODE_ENTER,
    "return" to KeyEvent.KEYCODE_ENTER,
    "tab" to KeyEvent.KEYCODE_TAB,
    "backspace" to KeyEvent.KEYCODE_DEL,
    "delete" to KeyEvent.KEYCODE_FORWARD_DEL,
    "space" to KeyEvent.KEYCODE_SPACE,
    "escape" to KeyEvent.KEYCODE_ESCAPE,
    "esc" to KeyEvent.KEYCODE_ESCAPE,
    "up" to KeyEvent.KEYCODE_DPAD_UP,
    "down" to KeyEvent.KEYCODE_DPAD_DOWN,
    "left" to KeyEvent.KEYCODE_DPAD_LEFT,
    "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
    "home" to KeyEvent.KEYCODE_MOVE_HOME,
    "end" to KeyEvent.KEYCODE_MOVE_END,
    "page_up" to KeyEvent.KEYCODE_PAGE_UP,
    "page_down" to KeyEvent.KEYCODE_PAGE_DOWN,
)

/** Resolve a "key" arg that may be a known name OR a raw int keycode. Null if unresolvable. */
internal fun resolveKeyCode(raw: String?): Int? {
    if (raw.isNullOrBlank()) return null
    raw.trim().toIntOrNull()?.let { return it }
    return KEY_NAME_ALIASES[raw.trim().lowercase()]
}

private fun ok(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject { put("ok", true); build() }.toString()))

private fun errEnvelope(error: String, detail: String, recovery: String): List<UIMessagePart> =
    ToolErrors.partsFor(error, detail, hint = recovery)

/** Maps a client failure to the standard error envelope, keeping its detail. */
private fun failureEnvelope(err: KeyboardApiClient.Result.Err): List<UIMessagePart> =
    when (err.failure) {
    KeyboardApiClient.Failure.NOT_INSTALLED -> errEnvelope(
        error = "keyboard_not_installed",
        detail = "No known keyboard companion app is installed on this device.",
        recovery = "Install the companion keyboard from the same release as this app, " +
            "then set it as the active keyboard " +
            "(Settings > System > Languages & input > On-screen keyboard).",
    )
    KeyboardApiClient.Failure.SIGNATURE_INCOMPATIBLE -> errEnvelope(
        error = "keyboard_signature_incompatible",
        detail = "A keyboard app was detected but it is not signed with the same key " +
            "as this app, so the signature-protected keyboard API cannot be bound. " +
            (err.detail ?: ""),
        recovery = "Install the companion keyboard from the same release as this app " +
            "(same signing key) and set it as the active keyboard. A detected " +
            "differently-signed keyboard cannot be used until then.",
    )
    KeyboardApiClient.Failure.CERT_MISMATCH -> errEnvelope(
        error = "keyboard_cert_mismatch",
        detail = "An app with the companion keyboard package name is installed, " +
            "but its signing certificate does not match this app. It is not " +
            "the genuine companion keyboard from the same release (it may be " +
            "a same-package-name impostor or a build from another channel), " +
            "so binding is refused. " + (err.detail ?: ""),
        recovery = "Do not use this keyboard package. Ask the user to uninstall " +
            "it, then install the companion keyboard from the same release as " +
            "this app (assistant settings keyboard row has the download " +
            "button), enable and switch to it, then call keyboard_status.",
    )
    KeyboardApiClient.Failure.BIND_REFUSED -> errEnvelope(
        error = "keyboard_bind_refused",
        detail = "Could not bind to the keyboard service or the handshake was rejected. " +
            (err.detail ?: ""),
        recovery = "Confirm the companion keyboard is installed and set as the " +
            "active keyboard, then retry.",
    )
    KeyboardApiClient.Failure.KEYBOARD_API_TOO_OLD -> errEnvelope(
        error = "keyboard_api_too_old",
        detail = "The keyboard implements an older API version than this app expects. " +
            (err.detail ?: ""),
        recovery = "Upgrade the companion keyboard to the build from the same " +
            "release as this app.",
    )
    KeyboardApiClient.Failure.APP_API_TOO_OLD -> errEnvelope(
        error = "app_api_too_old",
        detail = "The keyboard implements a newer API version than this app expects. " +
            (err.detail ?: ""),
        recovery = "Upgrade this app to the release that matches the installed " +
            "companion keyboard.",
    )
    KeyboardApiClient.Failure.KEYBOARD_NOT_ENABLED -> errEnvelope(
        error = "keyboard_not_enabled",
        detail = "The companion keyboard is installed and usable but not enabled " +
            "in the system input method list.",
        recovery = "Ask the user to enable it in Settings > System > Languages & " +
            "input > On-screen keyboard (the keyboard row in assistant settings " +
            "has a button that jumps there), then call keyboard_status to confirm. " +
            "For text entry only, keyboard_type falls back to accessibility ACTION_SET_TEXT " +
            "automatically when the accessibility service is enabled.",
    )
    KeyboardApiClient.Failure.KEYBOARD_NOT_ACTIVE -> errEnvelope(
        error = "keyboard_not_active",
        detail = "The companion keyboard is enabled but is not the active keyboard.",
        recovery = "Ask the user to switch to the companion keyboard (the keyboard " +
            "row in assistant settings has a switch button), then call " +
            "keyboard_status to confirm before retrying. For text entry only, " +
            "keyboard_type falls back to accessibility ACTION_SET_TEXT automatically " +
            "when the accessibility service is enabled.",
    )
    KeyboardApiClient.Failure.OPERATION_OUTCOME_UNKNOWN -> errEnvelope(
        error = "keyboard_operation_outcome_unknown",
        detail = "The keyboard call timed out or lost its response; the operation may " +
            "already have completed. It was not automatically replayed.",
        recovery = "Check the current non-sensitive field or state before deciding what " +
            "to do next. If the requested change is already present, do not repeat it; " +
            "if it is absent and the existing task authorization still applies, retry.",
    )
    KeyboardApiClient.Failure.OPERATION_FAILED -> errEnvelope(
        error = "keyboard_operation_failed",
        detail = "The keyboard could not perform the action: there may be no focused text " +
            "field, the field may be a password / sensitive field, the request was " +
            "rate-limited, or agent-keyboard is not the active keyboard. The call was " +
            "not automatically replayed; a key sequence may have been partially applied.",
        recovery = "Check keyboard_status and focus first. For text-changing operations, " +
            "verify the target state before retrying; do not repeat a possibly applied " +
            "action. Password and sensitive fields are refused. If rate-limited, wait " +
            "before the next authorized attempt.",
    )
}

/**
 * 键盘 API 走不通（键盘未激活 / 未启用 / 未安装）时的无障碍兜底：对当前窗口的
 * 聚焦可编辑节点直接 ACTION_SET_TEXT —— 不需要配套键盘是当前输入法。
 * 密码字段拒绝；无无障碍服务 / 无焦点可编辑节点 / 动作被拒 → 返回 null，
 * 调用方照常报键盘错误。
 */
private suspend fun accessibilityTypeFallback(
    text: String,
    submit: Boolean,
): List<UIMessagePart>? {
    val service = me.rerere.rikkahub.service.RikkaAccessibilityService.instance ?: return null
    val root = service.rootInActiveWindow ?: return null
    val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        ?.takeIf { it.isEditable }
        ?: return null
    if (node.isPassword) return null
    val args = android.os.Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    }
    if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return null
    var submitted = false
    if (submit && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        submitted = runCatching {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }.getOrDefault(false)
    }
    return ok {
        put("typed", text.length)
        put("via", "accessibility")
        if (submit) put("submitted", submitted)
    }
}

private inline fun <T> handle(
    result: KeyboardApiClient.Result<T>,
    onOk: (T) -> List<UIMessagePart>,
): List<UIMessagePart> = when (result) {
    is KeyboardApiClient.Result.Ok -> onOk(result.value)
    is KeyboardApiClient.Result.Err -> failureEnvelope(result)
}

// -- tools ------------------------------------------------------------------------------

fun keyboardTypeTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_type",
    description = "Type text into the currently focused text field on the device via the " +
        "agent-keyboard IME. Inserts at the cursor. Set submit=true to press Enter right " +
        "after typing, as one atomic action - prefer this over a separate keyboard_press_key " +
        "call, which can race the app and garble input (especially in terminals). Fails if " +
        "no field is focused or the field is a password field. In terminal-like apps " +
        "keyboard_read_field returns empty, so take a screenshot first to confirm the prompt " +
        "is ready before typing. Example: keyboard_type(text=\"whoami\", submit=true). Not idempotent: retrying after an uncertain result duplicates text - read back first, or pass verify=true to get a readback match in the same call. " +
        "If the companion keyboard is not the active keyboard, falls back to the accessibility " +
        "ACTION_SET_TEXT path (needs the accessibility service enabled and a focused editable field). " +
        KEYBOARD_PRECONDITION,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "The text to insert at the cursor.")
                })
                put("submit", buildJsonObject {
                    put("type", "boolean")
                    put("description", "If true, press Enter after typing as one atomic " +
                        "action (default false). Use for terminals, search boxes, and chat " +
                        "inputs to avoid a type/press_key race.")
                })
                put("verify", buildJsonObject {
                    put("type", "boolean")
                    put("description", "If true, read the field back after typing and " +
                        "report readback_match (default false). Use before any retry: " +
                        "typing is not idempotent. Terminal-like fields may not expose " +
                        "text, then readback_match is false even on success.")
                })
            },
            required = listOf("text"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val text = args.jsonObjectOrNull?.optString("text")
            ?: return@Tool errEnvelope(
                "missing_text", "text is required",
                "Provide the text to type.",
            )
        val submit = args.jsonObjectOrNull?.optBoolean("submit") ?: false
        val verify = args.jsonObjectOrNull?.optBoolean("verify") ?: false
        when (val typed = client.typeText(text)) {
            is KeyboardApiClient.Result.Err -> {
                // 键盘 API 走不通（未激活 / 未启用 / 未安装）时退到无障碍填字：
                // ACTION_SET_TEXT 不需要键盘是当前输入法。
                if (typed.failure == KeyboardApiClient.Failure.KEYBOARD_NOT_ACTIVE ||
                    typed.failure == KeyboardApiClient.Failure.KEYBOARD_NOT_ENABLED ||
                    typed.failure == KeyboardApiClient.Failure.NOT_INSTALLED
                ) {
                    accessibilityTypeFallback(text, submit)?.let { return@Tool it }
                }
                failureEnvelope(typed)
            }
            is KeyboardApiClient.Result.Ok -> {
                // Read back before Enter fires, while the typed text is still in
                // the field; after submit the field is often cleared.
                val readbackMatch = if (verify) {
                    (client.getCurrentText() as? KeyboardApiClient.Result.Ok)
                        ?.value?.contains(text) ?: false
                } else {
                    null
                }
                if (!submit) {
                    ok {
                        put("typed", text.length)
                        if (readbackMatch != null) put("readback_match", readbackMatch)
                    }
                } else {
                    // Let the app commit the text and re-focus before Enter fires.
                    delay(SUBMIT_SETTLE_DELAY_MS)
                    when (val entered = client.pressKey(KeyEvent.KEYCODE_ENTER)) {
                        is KeyboardApiClient.Result.Err -> failureEnvelope(entered)
                        is KeyboardApiClient.Result.Ok ->
                            ok {
                                put("typed", text.length)
                                put("submitted", true)
                                if (readbackMatch != null) {
                                    put("readback_match", readbackMatch)
                                }
                            }
                    }
                }
            }
        }
    },
)

fun keyboardReadFieldTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_read_field",
    description = "Read the full text content of the currently focused text field via the " +
        "agent-keyboard IME. Returns the field text and the selected substring (if any). " +
        "Read-only. Note: terminal emulators (e.g. Termux) and some custom views do not " +
        "expose their buffer to the IME, so this can return empty even when text is " +
        "visible on screen - take a screenshot to read those. Example: keyboard_read_field(). Read-only and idempotent." + KEYBOARD_PRECONDITION,
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    // Approval-gated: the focused field routinely contains tokens / passwords,
    // and reading it pulls that content into model context.
    needsApproval = { true },
    execute = {
        when (val text = client.getCurrentText()) {
            is KeyboardApiClient.Result.Ok -> {
                val selected = (client.getSelectedText() as? KeyboardApiClient.Result.Ok)?.value
                ok {
                    put("text", text.value ?: "")
                    put("selected_text", selected ?: "")
                }
            }
            is KeyboardApiClient.Result.Err -> failureEnvelope(text)
        }
    },
)

fun keyboardPressKeyTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_press_key",
    description = "Send a single key press to the focused field via the agent-keyboard IME. " +
        "The 'key' argument accepts a common name (enter, tab, backspace, delete, space, " +
        "escape, up, down, left, right, home, end, page_up, page_down) or a raw Android " +
        "keycode integer. Example: keyboard_press_key(key=\"enter\"). Not idempotent." + KEYBOARD_PRECONDITION,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("key", buildJsonObject {
                    put("type", "string")
                    put("description", "Key name (enter/tab/backspace/...) or raw keycode integer.")
                })
            },
            required = listOf("key"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val raw = args.jsonObjectOrNull?.optString("key")
        val keyCode = resolveKeyCode(raw)
            ?: return@Tool errEnvelope(
                "invalid_key", "could not resolve key '$raw' to a keycode",
                "Use a known key name (enter, tab, backspace, ...) or a raw Android keycode integer.",
            )
        handle(client.pressKey(keyCode)) { ok { put("key_code", keyCode) } }
    },
)

fun keyboardDeleteTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_delete",
    description = "Delete a number of characters before the cursor in the focused field via " +
        "the agent-keyboard IME. Example: keyboard_delete(count=3). Not idempotent: each call deletes again." + KEYBOARD_PRECONDITION,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("count", buildJsonObject {
                    put("type", "integer")
                    put("description", "How many characters before the cursor to delete (>= 1).")
                })
            },
            required = listOf("count"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val count = args.jsonObjectOrNull?.optInt("count")
            ?: return@Tool errEnvelope(
                "missing_count", "count is required and must be an integer",
                "Provide a positive integer count.",
            )
        if (count < 1) return@Tool errEnvelope(
            "invalid_count", "count must be >= 1",
            "Provide a positive integer count.",
        )
        handle(client.deleteChars(count)) { ok { put("deleted", count) } }
    },
)

fun keyboardClearTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_clear",
    description = "Clear all text from the currently focused text field via the " +
        "agent-keyboard IME. Example: keyboard_clear(). Idempotent." + KEYBOARD_PRECONDITION,
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    needsApproval = { true },
    execute = {
        handle(client.clearField()) { ok { put("cleared", true) } }
    },
)

fun keyboardEditorInfoTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_editor_info",
    description = "Get metadata about the currently focused editor via the agent-keyboard " +
        "IME: owning package, field hint, input type, whether it is a password / multi-line " +
        "field, and the current selection range. Read-only. Use this to decide whether " +
        "typing is safe before calling keyboard_type. Example: keyboard_editor_info(). Read-only and idempotent." + KEYBOARD_PRECONDITION,
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    // Approval-gated: editor metadata (owning package, field hint, selection)
    // can identify what the user is typing into, and pairs with a read.
    needsApproval = { true },
    execute = {
        handle(client.getEditorInfo()) { info ->
            if (info == null) {
                failureEnvelope(KeyboardApiClient.Result.Err(KeyboardApiClient.Failure.OPERATION_FAILED))
            } else {
                ok {
                    put("package_name", info.packageName ?: "")
                    put("field_hint", info.fieldHint ?: "")
                    put("input_type", info.inputType)
                    put("ime_options", info.imeOptions)
                    put("is_password", info.isPassword)
                    put("is_multi_line", info.isMultiLine)
                    put("selection_start", info.selectionStart)
                    put("selection_end", info.selectionEnd)
                }
            }
        }
    },
)

fun keyboardSetCursorTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_set_cursor",
    description = "Move the cursor in the focused text field to a character position via the " +
        "agent-keyboard IME. Example: keyboard_set_cursor(pos=0) moves to the start. Idempotent." + KEYBOARD_PRECONDITION,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("pos", buildJsonObject {
                    put("type", "integer")
                    put("description", "Character offset to place the cursor at (>= 0).")
                })
            },
            required = listOf("pos"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val pos = args.jsonObjectOrNull?.optInt("pos")
            ?: return@Tool errEnvelope(
                "missing_pos", "pos is required and must be an integer",
                "Provide a non-negative integer position.",
            )
        if (pos < 0) return@Tool errEnvelope(
            "invalid_pos", "pos must be >= 0",
            "Provide a non-negative integer position.",
        )
        handle(client.setCursorPosition(pos)) { ok { put("cursor", pos) } }
    },
)

fun keyboardSelectRangeTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_select_range",
    description = "Select a character range in the focused text field via the agent-keyboard " +
        "IME. Example: keyboard_select_range(start=0, end=5) selects the first 5 characters. Idempotent." + KEYBOARD_PRECONDITION,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("start", buildJsonObject {
                    put("type", "integer")
                    put("description", "Start character offset of the selection (>= 0).")
                })
                put("end", buildJsonObject {
                    put("type", "integer")
                    put("description", "End character offset of the selection (>= start).")
                })
            },
            required = listOf("start", "end"),
        )
    },
    needsApproval = { true },
    execute = { args ->
        val params = (args.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val start = params.optInt("start")
            ?: return@Tool errEnvelope(
                "missing_start", "start is required and must be an integer",
                "Provide non-negative integer start and end offsets.",
            )
        val end = params.optInt("end")
            ?: return@Tool errEnvelope(
                "missing_end", "end is required and must be an integer",
                "Provide non-negative integer start and end offsets.",
            )
        if (start < 0 || end < 0) return@Tool errEnvelope(
            "invalid_range", "start and end must both be >= 0",
            "Provide non-negative integer start and end offsets.",
        )
        if (start > end) return@Tool errEnvelope(
            "invalid_range", "start ($start) must be <= end ($end)",
            "Swap the offsets or pass start <= end; equal offsets place the cursor with no selection.",
        )
        handle(client.selectRange(start, end)) {
            ok { put("selection_start", start); put("selection_end", end) }
        }
    },
)

/**
 * State query so the model checks before acting: which keyboard variant was
 * detected, whether it is usable (signature-compatible), enabled, and active,
 * plus the single next recovery action. Read-only, no field content, so it is
 * not approval-gated.
 */
fun keyboardStatusTool(client: KeyboardApiClient): Tool = Tool(
    name = "keyboard_status",
    description = "Report companion-keyboard state before using keyboard tools: " +
        "detected variant and package, whether it is usable (signature-compatible), " +
        "enabled, and set as the active keyboard, plus next_action " +
        "(download_companion / open_ime_settings / switch_keyboard / none) and a " +
        "recovery sentence to relay to the user. Read-only and idempotent. " +
        "Example: keyboard_status().",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    needsApproval = { false },
    execute = {
        val probes = client.probe()
        val selected = KeyboardCompanion.select(probes)
        val action = resolveKeyboardGuideAction(selected)
        val state = when {
            selected == null -> "not_installed"
            selected.certMismatch -> "cert_mismatch"
            !selected.usable -> "signature_incompatible"
            !selected.enabledAsIme -> "not_enabled"
            !selected.activeIme -> "not_active"
            else -> "ready"
        }
        val recovery = when {
            selected?.certMismatch == true ->
                "The installed companion-keyboard package has a signing " +
                    "certificate that does not match this app - it may not be " +
                    "the genuine companion keyboard. Ask the user to uninstall " +
                    "it, then install the companion keyboard from the same " +
                    "release as this app, enable and switch to it."
            action == KeyboardGuideAction.DOWNLOAD_COMPANION ->
                "Install the companion keyboard from the same release as this app " +
                    "(assistant settings keyboard row has the download button), " +
                    "then enable and switch to it."
            action == KeyboardGuideAction.OPEN_IME_SETTINGS ->
                "Enable the companion keyboard in Settings > System > Languages " +
                    "& input > On-screen keyboard."
            action == KeyboardGuideAction.SHOW_IME_PICKER ->
                "Switch the active keyboard to the companion keyboard."
            else ->
                "Ready: keyboard tools can drive the focused field. Password " +
                    "and sensitive fields are still always refused."
        }
        ok {
            put("state", state)
            put("variant", selected?.target?.variant?.name?.lowercase() ?: "none")
            put("package_name", selected?.target?.packageName ?: "")
            put("usable", selected?.usable ?: false)
            put(
                "cert_verdict",
                selected?.certVerdict?.name?.lowercase() ?: "not_installed",
            )
            put("enabled", selected?.enabledAsIme ?: false)
            put("active", selected?.activeIme ?: false)
            put("next_action", action.name.lowercase())
            put("recovery", recovery)
            put(
                "detected",
                JsonArray(
                    probes.filter { it.installed }.map { probe ->
                        buildJsonObject {
                            put("variant", probe.target.variant.name.lowercase())
                            put("package_name", probe.target.packageName)
                            put("usable", probe.usable)
                            put("cert_verdict", probe.certVerdict.name.lowercase())
                            put("enabled", probe.enabledAsIme)
                            put("active", probe.activeIme)
                        }
                    },
                ),
            )
        }
    },
)
