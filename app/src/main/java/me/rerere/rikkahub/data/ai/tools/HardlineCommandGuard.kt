package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.jsonArrayOrNull

/**
 * The "hardline" tier — unconditional command blocklist.
 *
 * Patterns here are blocked BEFORE any approval prompt and BEFORE any allow-list check.
 * Even if the user has granted "Always Allow" for the parent tool (e.g. termux_run_command),
 * a hardline-matching command never runs. There is no way to override hardline through the
 * UI — that's the whole point. If the user genuinely needs to run something on this list,
 * they should run it themselves in a terminal, not through the agent.
 *
 * The list is deliberately tiny: only commands with no recovery path.
 *   - filesystem destruction rooted at /, $HOME, /etc, /usr, /var, etc. (incl. descendants)
 *   - raw block device overwrites (dd of=/dev/sd*, > /dev/sd*)
 *   - kernel shutdown / reboot / halt
 *   - fork bomb
 *   - kill -1 / pkill the world
 *   - encoded-payload-piped-to-shell (base64 -d | sh, printf '\xNN' | sh, eval $(…))
 *
 * Threat model: this is the lazy-mistake floor, NOT an adversarial-payload floor.
 * Variable indirection (`c=rm; \$c -rf /`), heredocs, parameter expansion tricks, and
 * obfuscation chains aren't catchable with regex and are out of scope. If the model is
 * actively trying to circumvent the user, the protection is per-tool approval and the
 * user noticing the prompt — not a regex floor.
 *
 * Recoverable-but-costly things (git reset --hard, rm -rf /tmp/x, chmod -R 777)
 * stay in the regular approval-required flow — the user can choose to allow them.
 *
 * Inspired by the same shape Hermes Agent uses for its hardline floor.
 */
object HardlineCommandGuard {

    /**
     * Match a regex anchored to "command position" — start of string, after `;` `&` `|`
     * newline or backtick, after `$(`, optionally after `sudo` / `env VAR=val` / wrappers
     * like `exec`, `nohup`, `setsid`, `time`. Without this, "echo reboot" would match the
     * shutdown rule.
     *
     * Includes the SHELL_EVAL alternation so commands smuggled inside `bash -c "…"` /
     * `sh -c '…'` are also caught. Without this, the model could trivially escape the
     * shutdown / reboot / mkfs rules by wrapping them in a shell-eval invocation.
     */
    private const val CMD_POS_BARE = "(?:^|[;&|\\n`]|\\\$\\()"
    // `busybox sh -c "…"` is a common Android invocation form, hence the optional
    // busybox prefix. `ash` is BusyBox's default shell.
    private const val SHELL_EVAL_OPEN =
        "\\b(?:busybox\\s+)?(?:bash|sh|zsh|dash|ksh|csh|tcsh|ash)\\s+(?:-[a-zA-Z]+\\s+)*-c\\s+[\"']"

    private const val CMD_POS =
        "(?:(?:" + CMD_POS_BARE + ")|(?:" + SHELL_EVAL_OPEN + "))" +
        "\\s*" +
        "(?:sudo\\s+(?:-[^\\s]+\\s+)*)?" +
        "(?:env\\s+(?:\\w+=\\S*\\s+)*)?" +
        "(?:(?:exec|nohup|setsid|time)\\s+)*" +
        "\\s*" +
        // Optional absolute-path prefix so /usr/sbin/shutdown matches the same way bare
        // 'shutdown' does. The greedy `[\w./_-]*/` consumes everything up to the last
        // slash so the trailing command name is what's matched by the (cmd1|cmd2) group.
        "(?:[\\w./_-]*/)?"

    /**
     * End-of-path anchor: whitespace, a shell-eval closing quote, or end of input.
     *
     * ⚠ The trailing `\$` is a **Kotlin** escape for a literal `$` character, not a regex
     * escape. The evaluated pattern therefore ends in the regex anchor `$`, which is what
     * makes the rm rules catch a path that terminates the command string. Reading the source
     * text as if it were already a regex (where `\$` would mean "a literal dollar sign")
     * misparses it one layer too early — judge guards by the evaluated pattern.
     *
     * Do NOT swap the anchor for `\z`: `$` also matches immediately before a trailing line
     * terminator, so a command ending in a newline is still caught, while `\z` (absolute end
     * of input only) would let it through.
     */
    private const val PATH_END = "(?:\\s|[\"']|\$)"

    private val IGNORE_CASE = setOf(RegexOption.IGNORE_CASE)

    /** Stable data.error extra key used only to identify Hardline refusals in chat UI. */
    const val HARDLINE_REASON_CODE_FIELD = "hardline_reason_code"

    private const val UI_REASON_PREFIX = "hardline-ui:v1:"

    /** Stable machine categories for the existing shell Hardline refusal reasons. */
    private val UI_REASON_CODES = linkedMapOf(
        "delete the workspace/skills root" to "workspace_root_delete",
        "recursive delete of root filesystem" to "root_filesystem_delete",
        "recursive delete of home root" to "home_root_delete",
        "recursive delete of system directory" to "system_directory_delete",
        "recursive delete of home directory" to "home_directory_delete",
        "format filesystem (mkfs)" to "filesystem_format",
        "dd to raw block device" to "raw_block_device_dd",
        "redirect to raw block device" to "raw_block_device_redirect",
        "fork bomb" to "fork_bomb",
        "kill all processes" to "kill_all_processes",
        "system shutdown/reboot" to "system_shutdown_reboot",
        "init 0/6 (shutdown/reboot)" to "init_zero_six",
        "systemctl poweroff/reboot" to "systemctl_shutdown_reboot",
        "telinit 0/6 (shutdown/reboot)" to "telinit_zero_six",
        "encoded payload piped to shell" to "encoded_payload_to_shell",
        "hex-encoded payload piped to shell" to "hex_payload_to_shell",
        "eval of subshell command substitution" to "eval_command_substitution",
    )

    /** Return the stable category for a known shell Hardline reason; unknown/dynamic text is untouched. */
    fun reasonCodeForMessage(message: String): String? = UI_REASON_CODES[message]

    /** Store a reversible UI marker while retaining the exact original model-facing message. */
    fun encodeUiReason(ruleMessage: String, modelMessage: String): String {
        val code = reasonCodeForMessage(ruleMessage) ?: return modelMessage
        return "$UI_REASON_PREFIX$code|$modelMessage"
    }

    /** Read only recognized markers; arbitrary user, tool, and third-party text stays raw. */
    fun uiReasonCodeFromEncoded(reason: String): String? {
        if (!reason.startsWith(UI_REASON_PREFIX)) return null
        val code = reason.removePrefix(UI_REASON_PREFIX).substringBefore('|')
        return code.takeIf { it in UI_REASON_CODES.values }
    }

    /** Strip the private UI marker before constructing the unchanged model-facing denial message. */
    fun modelFacingReason(reason: String): String =
        if (uiReasonCodeFromEncoded(reason) != null) {
            reason.removePrefix(UI_REASON_PREFIX).substringAfter('|', reason)
        } else {
            reason
        }

    /** (regex, human-readable reason) pairs. Reason is surfaced in the block envelope. */
    private val PATTERNS: List<Pair<Regex, String>> = listOf(
        // 沙箱挂载点（workspace_shell 的执行环境）：只拦「根本身 / 根级通配子树」，
        // 不拦其子目录 —— `rm -rf /workspace/tmp/x` 是日常清理，误伤代价大于收益。
        Regex(
            "\\brm\\s+(-[^\\s]*\\s+)*(/workspace|/workspace/\\*|/workspace/\\s*\\*|/workspace/|" +
                "/skills|/skills/\\*|/skills/\\s*\\*|/skills/)" + PATH_END,
            IGNORE_CASE,
        ) to "delete the workspace/skills root",
        // rm -rf the root filesystem, system dirs (incl. descendants), or HOME
        Regex("\\brm\\s+(-[^\\s]*\\s+)*(//|/|/\\*|/\\s*\\*)" + PATH_END, IGNORE_CASE) to
            "recursive delete of root filesystem",
        // /home and /root: only the dir itself, not descendants — users have legitimate
        // reasons to nuke a folder under /home/user, but never to nuke /home as a whole.
        Regex("\\brm\\s+(-[^\\s]*\\s+)*(/home|/root)(/\\*?)?" + PATH_END, IGNORE_CASE) to
            "recursive delete of home root",
        // /etc, /usr, /var, /bin, /sbin, /boot, /lib: descendants too. `rm -rf /etc/passwd`
        // is just as fatal as `rm -rf /etc` and there's no legitimate reason to drive
        // either through an LLM agent — if you actually need to do this, use a terminal.
        Regex("\\brm\\s+(-[^\\s]*\\s+)*(/etc|/usr|/var|/bin|/sbin|/boot|/lib)(/\\S*)?" + PATH_END, IGNORE_CASE) to
            "recursive delete of system directory",
        // ~ OR \$HOME OR \${HOME} — IGNORE_CASE handles \$home etc.
        Regex("\\brm\\s+(-[^\\s]*\\s+)*(~|\\\$HOME|\\\$\\{HOME\\})(/?|/\\*)?" + PATH_END, IGNORE_CASE) to
            "recursive delete of home directory",
        // Format filesystem — anchored at command position so "grep mkfs /var/log" doesn't trip.
        Regex(CMD_POS + "mkfs(\\.[a-z0-9]+)?\\b", IGNORE_CASE) to "format filesystem (mkfs)",
        // Raw block device writes
        Regex("\\bdd\\b[^\\n]*\\bof=/dev/(sd|nvme|hd|mmcblk|vd|xvd)[a-z0-9]*", IGNORE_CASE) to
            "dd to raw block device",
        Regex(">\\s*/dev/(sd|nvme|hd|mmcblk|vd|xvd)[a-z0-9]*\\b", IGNORE_CASE) to
            "redirect to raw block device",
        // Fork bomb
        Regex(":\\(\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:") to "fork bomb",
        // Kill every process
        Regex("\\bkill\\s+(-[^\\s]+\\s+)*-1\\b", IGNORE_CASE) to "kill all processes",
        // pkill 的同类形式（`kill -1` 拦不住 `pkill -9 -1`）
        Regex("\\bpkill\\s+(-[^\\s]+\\s+)*-1\\b", IGNORE_CASE) to "kill all processes",
        // System shutdown / reboot — at command position OR inside a shell-eval `-c "…"`
        Regex(CMD_POS + "(shutdown|reboot|halt|poweroff)\\b", IGNORE_CASE) to "system shutdown/reboot",
        Regex(CMD_POS + "init\\s+[06]\\b", IGNORE_CASE) to "init 0/6 (shutdown/reboot)",
        Regex(CMD_POS + "systemctl\\s+(poweroff|reboot|halt|kexec)\\b", IGNORE_CASE) to "systemctl poweroff/reboot",
        Regex(CMD_POS + "telinit\\s+[06]\\b", IGNORE_CASE) to "telinit 0/6 (shutdown/reboot)",
        // Encoded-payload pipe-to-shell — `base64 -d` / `xxd -r` / hex `printf` whose output
        // is piped straight into a shell. This is how regex-floor circumvention is actually
        // attempted in practice ("echo cm0gLXJmIC8= | base64 -d | sh"). We can't decode the
        // payload, but we can refuse to evaluate the result of a decoder.
        // Long-form --decode/--revert also decode (the old short-flag-only pattern was
        // bypassed by `base64 --decode | sh`); busybox/toybox wrappers and ash are shells too.
        Regex("\\b(base64|xxd)\\s+(?:-[^\\s]*\\s+)*(?:-[dr]\\b|--decode\\b|--decod[e]?\\b|--revert\\b|--recover\\b)[^|]*\\|\\s*(?:eval\\b|(?:busybox|toybox)\\s+(?:-[^\\s]*\\s+)*(?:bash|sh|zsh|dash|ksh|csh|ash)\\b|(?:bash|sh|zsh|dash|ksh|csh|ash)\\b)", IGNORE_CASE) to
            "encoded payload piped to shell",
        Regex("\\bprintf\\s+[\"'][^\"']*\\\\x[^\"']*[\"'][^|]*\\|\\s*(?:eval\\b|(?:busybox|toybox)\\s+(?:-[^\\s]*\\s+)*(?:bash|sh|zsh|dash|ksh|csh|ash)\\b|(?:bash|sh|zsh|dash|ksh|csh|ash)\\b)", IGNORE_CASE) to
            "hex-encoded payload piped to shell",
        // `eval \$(…)` — running the output of an arbitrary subshell as code. The subshell
        // body itself can be anything, by definition opaque to a regex floor.
        Regex("\\beval\\s+\\\$\\(", IGNORE_CASE) to
            "eval of subshell command substitution",
    )

    /**
     * Check whether a raw command string matches any hardline pattern.
     * Returns the human-readable reason if blocked, or null if safe.
     * Case-insensitive; the input is lowercased before matching.
     */
    fun checkCommand(command: String?): String? {
        if (command.isNullOrEmpty()) return null
        val normalised = command.lowercase()
        for ((pattern, reason) in PATTERNS) {
            if (pattern.containsMatchIn(normalised)) return reason
        }
        return null
    }

    /**
     * Tool-aware entrypoint: pull whichever arg of [toolName] carries shell content and
     * run it through [checkCommand]. Returns the block reason or null. Tools that don't
     * carry shell content return null trivially (caller's hardline check just no-ops).
     *
     * MCP tools (any name starting with `mcp__`) are checked by walking every string
     * value in the input JSON — we don't know which MCP server's tool we're dealing
     * with or what its arg shape is, but if any string arg matches a hardline pattern
     * the call is refused. This is the floor; a clueful MCP server should also gate
     * its own destructive tools with its own approval.
     */
    private val SHELL_COMMAND_TOOLS = setOf(
        "ssh_exec",
        "ssh_exec_saved",
        "shizuku_exec",
        "workspace_shell",
        "workspace_run_background",
        "vault_ssh_exec",
        "termux_session_start",
    )

    // Auxiliary argument names that can carry code into a shell session or alter
    // how the shell interprets the main command (stdin fed to an interpreter,
    // environment values expanded by the shell, an inline script body).
    private val AUXILIARY_COMMAND_FIELDS = listOf("stdin", "env", "environment", "script")

    private fun checkSingleOrBatchCommands(input: JsonObject): String? {
        val single = input.optString("command")
        single?.let { checkCommand(it) }?.let { return it }
        input["commands"]?.jsonArrayOrNull
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.firstNotNullOfOrNull { checkCommand(it) }
            ?.let { return it }
        // String scan of auxiliary fields: catches a literal blocked command
        // passed via stdin/env/script. This is not a shell parser; indirect
        // references and obfuscation remain outside its reach.
        for (field in AUXILIARY_COMMAND_FIELDS) {
            input[field]?.let(::walkAndCheck)?.let { return it }
        }
        return null
    }

    fun checkTool(toolName: String, inputJson: String): String? {
        if (inputJson.isBlank()) return null
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(inputJson).jsonObjectOrNull
        }.getOrNull() ?: return null
        return checkToolParsed(toolName, obj)
    }

    /**
     * Convenience for callers that already have a parsed JsonObject (e.g. tool execution
     * paths). Mirrors [checkTool] but skips the parse step.
     */
    fun checkToolParsed(toolName: String, input: JsonObject): String? {
        return when {
            toolName == "termux_run_command" -> {
                val cmd = input.optString("command")
                checkCommand(cmd)?.let { return it }
                val exe = input.optString("executable")
                val args = input["arguments"]?.jsonArrayOrNull
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.joinToString(" ")
                if (exe != null || args != null) {
                    checkCommand("${exe.orEmpty()} ${args.orEmpty()}")?.let { return it }
                }
                checkSingleOrBatchCommands(input)
            }
            // 设备侧 shell、SSH 与沙箱工作区 shell 同构（单命令或 commands 批量），统一检查 command 与 commands[]。
            toolName in SHELL_COMMAND_TOOLS -> checkSingleOrBatchCommands(input)
            toolName == "termux_session_send" ->
                checkCommand(input.optString("input")) ?: checkSingleOrBatchCommands(input)
            toolName in setOf("app_force_stop", "app_disable", "app_enable", "app_uninstall") -> {
                val pkg = input.optString("package")
                checkCommand("am force-stop $pkg") // 复用 checkCommand 的 shell 注入防护；包名本身由工具内 PACKAGE_REGEX 兜底
            }
            toolName == "appops_set" -> {
                val pkg = input.optString("package")
                val op = input.optString("op")
                val mode = input.optString("mode")
                checkCommand("appops set $pkg $op $mode")
            }
            toolName == "settings_put" -> {
                val ns = input.optString("namespace")
                val key = input.optString("key")
                val value = input.optString("value")
                checkCommand("settings put $ns $key $value")
            }
            // Sub-agent dispatch — the spawned LLM gets the parent's full tool surface
            // headlessly, so a `task` / `prompt` containing a literal hardline-blocked
            // command (e.g. `rm -rf /`) shouldn't be authorised even if the parent
            // workflow_create approval was granted. Walk all string args.
            toolName == "subagent_dispatch" -> walkAndCheck(input)
            // MCP-relayed tools: we don't know which server or what arg shape carries shell
            // content, so we recursively scan every string value in the input. False
            // positives are fine — an MCP tool whose legitimate-purpose arg happens to
            // contain a literal `rm -rf /` is too edge-case to design around.
            toolName.startsWith("mcp__") -> walkAndCheck(input)
            // browser_eval_js: runs arbitrary JS in a real WebView with cookies, localStorage,
            // and fetch — completely unlike eval_javascript (sandboxed QuickJS). This is the
            // single highest-trust tool we ship, hence the dedicated HARDLINE arm + the
            // NO_ALWAYS_ALLOW flag in ToolApprovalDefaults. Two checks:
            //   (a) the model could try to chain an OS shell via fetch('http://localhost') /
            //       sendBeacon — defence in depth, reuse the existing shell deny list.
            //   (b) JS-specific exfiltration / privilege patterns (cookie writes, eval,
            //       Function constructor, string-form setTimeout, data: script injection).
            toolName == "browser_eval_js" -> {
                val code = input.optString("code").orEmpty()
                checkCommand(code)?.let { return it }
                val matched = JS_HARDLINE_PATTERNS.firstOrNull { (rx, _) -> rx.containsMatchIn(code) }
                matched?.second
            }
            // eval_javascript: no shell to match. JS-side hardline patterns are out of
            // scope because QuickJS in this repo has no DOM / Node / fetch — realistic
            // blast radius is bounded to local CPU. Add JS rules here when the surface
            // grows.
            else -> null
        }
    }

    /**
     * JS-specific hardline patterns for [BrowserToolDefaults.EVAL_JS]. Defence-in-depth
     * against the most common exfiltration / RCE shapes. Conservative — false positives
     * are fine; a model that legitimately needs to write document.cookie can use
     * browser_type on a form field instead.
     */
    private val JS_HARDLINE_PATTERNS: List<Pair<Regex, String>> = listOf(
        // Direct cookie writes. Reads (`document.cookie` on the right of an expression) are
        // not blocked because they're useful for pages that pass auth via cookies.
        Regex("""document\s*\.\s*cookie\s*=""", IGNORE_CASE) to "hardline:js_cookie_write",
        // Dynamic-eval surfaces. eval("...") and new Function("...") let the model construct
        // a payload at fire time that the static guard can't see ahead of time.
        Regex("""\beval\s*\(""", IGNORE_CASE) to "hardline:js_eval",
        Regex("""\bnew\s+Function\s*\(""", IGNORE_CASE) to "hardline:js_function_constructor",
        // setTimeout / setInterval with a STRING first argument is a stealth-eval — the
        // browser parses the string as code at trigger time. Function-literal callbacks
        // (`setTimeout(()=>foo(), 1000)`) are fine and not matched here.
        Regex("""\bsetTimeout\s*\(\s*['"`]""", IGNORE_CASE) to "hardline:js_settimeout_string",
        Regex("""\bsetInterval\s*\(\s*['"`]""", IGNORE_CASE) to "hardline:js_setinterval_string",
        // <script src="data:..."> — data-URI script injection, the canonical SOP-bypass
        // payload. Same pattern works inside template strings inserted via innerHTML.
        Regex("""<script\s+src\s*=\s*['"]?data:""", IGNORE_CASE) to "hardline:js_script_data_uri",
    )

    /**
     * Walk a JSON element recursively. Run [checkCommand] on every string primitive we
     * find. Return the first match's reason, or null if everything is clean.
     */
    private fun walkAndCheck(element: JsonElement): String? {
        when (element) {
            is JsonPrimitive -> {
                if (element.isString) {
                    return checkCommand(element.contentOrNull)
                }
            }
            is JsonObject -> {
                for ((_, v) in element) {
                    val r = walkAndCheck(v)
                    if (r != null) return r
                }
            }
            is JsonArray -> {
                for (v in element) {
                    val r = walkAndCheck(v)
                    if (r != null) return r
                }
            }
        }
        return null
    }
}

/**
 * Whether [HardlineCommandGuard.checkToolParsed] knows which arguments of
 * [toolName] carry shell content. Direct-execution surfaces use this to refuse
 * command-shaped tools the guard cannot inspect instead of executing unchecked.
 * The shell-tool names mirror the guard's internal set; keep both in sync.
 */
internal fun hardlineSupportsTool(toolName: String): Boolean =
    toolName in setOf(
        "termux_run_command", "termux_session_send",
        "ssh_exec", "ssh_exec_saved", "shizuku_exec",
        "workspace_shell", "workspace_run_background", "vault_ssh_exec",
        "termux_session_start",
        "app_force_stop", "app_disable", "app_enable", "app_uninstall",
        "appops_set", "settings_put", "subagent_dispatch", "browser_eval_js",
    ) || toolName.startsWith("mcp__")
