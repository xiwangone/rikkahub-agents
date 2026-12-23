// l10n-allow: tool definitions only; descriptions are model-facing prompt text, not UI copy
package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.QuickCommandHistoryStore
import me.rerere.rikkahub.data.files.QuickScriptStore
import me.rerere.rikkahub.data.model.TerminalQuickCommand
import me.rerere.rikkahub.ui.pages.extensions.workspace.QUICK_SCRIPT_PREFIX
import me.rerere.rikkahub.ui.pages.extensions.workspace.TERMINAL_QUICK_COMMANDS_POSIX

private fun err(code: String, detail: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(ToolErrors.envelopeFor(error = code, message = detail).toString()))

private fun ok(payload: kotlinx.serialization.json.JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private fun store(context: Context) =
    QuickScriptStore(File(context.filesDir, "quick-scripts"))

private fun prop(desc: String) = buildJsonObject {
    put("type", "string")
    put("description", desc)
}

/**
 * 助手维护终端快捷命令与导入脚本的工具面。
 *
 * 脚本内容存 App 私有目录，快捷命令以 `@script:<id>` 引用；保存/删除逐次审批，
 * 编辑与删除前自动备份旧版（每脚本留最近 5 份）。快捷命令工具操作全局默认套，
 * 与管理页「全局默认」同一份数据。
 */
fun quickScriptListTool(context: Context): Tool = Tool(
    name = "quick_script_list",
    description = "List imported terminal scripts (id, name, source, version, size, sha256) " +
        "stored in the app private directory. Use quick_script_get to read one.",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    needsApproval = { false },
    execute = {
        val items = store(context).list().map { m ->
            buildJsonObject {
                put("id", m.id); put("name", m.name); put("source", m.source)
                put("version", m.version); put("size_bytes", m.sizeBytes)
                put("sha256", m.sha256); put("updated_at", m.updatedAt)
            }
        }
        ok(buildJsonObject { put("ok", true); put("scripts", JsonArray(items)) })
    },
)

fun quickScriptGetTool(context: Context): Tool = Tool(
    name = "quick_script_get",
    description = "Read one imported terminal script by id, including its full content.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", prop("Script id from quick_script_list.")) },
            required = listOf("id"),
        )
    },
    needsApproval = { false },
    execute = { json ->
        val id = json.jsonObjectOrNull?.optString("id")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_id", "id is required")
        val s = store(context)
        val meta = s.get(id) ?: return@Tool err("not_found", "Script '$id' not found.")
        ok(
            buildJsonObject {
                put("ok", true); put("id", meta.id); put("name", meta.name)
                put("source", meta.source); put("version", meta.version)
                put("content", s.readContent(id) ?: "")
            },
        )
    },
)

fun quickScriptSaveTool(context: Context, settingsStore: SettingsStore): Tool = Tool(
    name = "quick_script_save",
    description = "Create or update an imported terminal script. Omit id to create; pass id to " +
        "update (old version is backed up automatically). The script appears as a quick-command " +
        "chip in SSH/workspace terminals; set add_quick_command=false to only store it. " +
        "Every call requires user approval. Scripts run on the target host when the user taps " +
        "the chip — never save a script the user did not ask for.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", prop("Existing script id to update; omit to create."))
                put("name", prop("Display name, 1..40 chars."))
                put("content", prop("Full bash script content, up to 256KB."))
                put("group", prop("Optional quick-command group name."))
                put("add_quick_command", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Add a chip to the global quick commands (default true).")
                })
            },
            required = listOf("name", "content"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val obj = json.jsonObjectOrNull
        val name = obj?.optString("name")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_name", "name is required")
        val content = obj.optString("content")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_content", "content is required")
        val meta = runCatching {
            store(context).save(obj.optString("id")?.takeIf { it.isNotBlank() }, name, content, "assistant")
        }.getOrElse { return@Tool err("save_failed", it.message ?: "save failed") }
        val addChip = obj["add_quick_command"]?.toString() != "false"
        if (addChip) {
            val group = obj.optString("group")?.trim().orEmpty()
            settingsStore.update { current ->
                val base = current.terminalQuickCommandsDefault ?: TERMINAL_QUICK_COMMANDS_POSIX
                val ref = QUICK_SCRIPT_PREFIX + meta.id
                val next = if (base.any { it.command == ref }) {
                    base.map { if (it.command == ref) it.copy(label = meta.name, group = group) else it }
                } else {
                    base + TerminalQuickCommand(meta.name, ref, group)
                }
                current.copy(terminalQuickCommandsDefault = next)
            }
        }
        ok(
            buildJsonObject {
                put("ok", true); put("id", meta.id); put("name", meta.name)
                put("version", meta.version); put("sha256", meta.sha256)
            },
        )
    },
)

fun quickScriptDeleteTool(context: Context, settingsStore: SettingsStore): Tool = Tool(
    name = "quick_script_delete",
    description = "Delete an imported terminal script by id. The current version is backed up " +
        "first (recoverable), and quick commands referencing it are removed. " +
        "Every call requires user approval.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("id", prop("Script id from quick_script_list.")) },
            required = listOf("id"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val id = json.jsonObjectOrNull?.optString("id")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_id", "id is required")
        if (!store(context).delete(id)) return@Tool err("not_found", "Script '$id' not found.")
        settingsStore.update { current ->
            current.copy(
                terminalQuickCommandsDefault = current.terminalQuickCommandsDefault?.let {
                    me.rerere.rikkahub.ui.pages.extensions.workspace.withoutScriptReferences(it, id)
                },
                terminalQuickCommandsByWorkspace =
                    current.terminalQuickCommandsByWorkspace.mapValues { (_, v) ->
                        me.rerere.rikkahub.ui.pages.extensions.workspace.withoutScriptReferences(v, id)
                    },
            )
        }
        ok(buildJsonObject { put("ok", true); put("id", id); put("backed_up", true) })
    },
)

fun quickCommandListTool(settingsStore: SettingsStore): Tool = Tool(
    name = "quick_command_list",
    description = "List the global-default terminal quick commands (label, command, group). " +
        "Commands starting with @script: reference an imported script.",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    needsApproval = { false },
    execute = {
        val list = settingsStore.settingsFlow.first().terminalQuickCommandsDefault
            ?: TERMINAL_QUICK_COMMANDS_POSIX
        val items = list.map { c ->
            buildJsonObject {
                put("label", c.label); put("command", c.command); put("group", c.group)
            }
        }
        ok(buildJsonObject { put("ok", true); put("commands", JsonArray(items)) })
    },
)

fun quickCommandSaveTool(settingsStore: SettingsStore): Tool = Tool(
    name = "quick_command_save",
    description = "Add or update (matched by label) a global-default terminal quick command. " +
        "Every call requires user approval.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("label", prop("Chip label, 1..40 chars."))
                put("command", prop("Command text written into the terminal, or @script:<id>."))
                put("group", prop("Optional group name."))
            },
            required = listOf("label", "command"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val obj = json.jsonObjectOrNull
        val label = obj?.optString("label")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 40 }
            ?: return@Tool err("invalid_label", "label must be 1..40 chars")
        val command = obj.optString("command")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_command", "command is required")
        val group = obj.optString("group")?.trim().orEmpty()
        settingsStore.update { current ->
            val base = current.terminalQuickCommandsDefault ?: TERMINAL_QUICK_COMMANDS_POSIX
            val next = if (base.any { it.label == label }) {
                base.map { if (it.label == label) TerminalQuickCommand(label, command, group) else it }
            } else {
                base + TerminalQuickCommand(label, command, group)
            }
            current.copy(terminalQuickCommandsDefault = next)
        }
        ok(buildJsonObject { put("ok", true); put("label", label) })
    },
)

fun quickCommandDeleteTool(settingsStore: SettingsStore): Tool = Tool(
    name = "quick_command_delete",
    description = "Delete a global-default terminal quick command by label. " +
        "Every call requires user approval.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject { put("label", prop("Label of the quick command to delete.")) },
            required = listOf("label"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val label = json.jsonObjectOrNull?.optString("label")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_label", "label is required")
        var removed = false
        settingsStore.update { current ->
            val base = current.terminalQuickCommandsDefault ?: TERMINAL_QUICK_COMMANDS_POSIX
            removed = base.any { it.label == label }
            current.copy(terminalQuickCommandsDefault = base.filterNot { it.label == label })
        }
        if (!removed) return@Tool err("not_found", "Quick command '$label' not found.")
        ok(buildJsonObject { put("ok", true); put("label", label) })
    },
)

fun quickCommandHistoryTool(context: Context): Tool = Tool(
    name = "quick_command_history",
    description = "Recent quick-command executions (host, label, script id, time, dispatch " +
        "result). Terminals are interactive, so result records dispatch, not exit status.",
    parameters = { InputSchema.Obj(properties = buildJsonObject { }) },
    needsApproval = { false },
    execute = {
        val items = QuickCommandHistoryStore(File(context.filesDir, "quick-scripts"))
            .list().takeLast(50).reversed().map { e ->
                buildJsonObject {
                    put("host", e.host); put("label", e.label)
                    e.scriptId?.let { put("script_id", it) }
                    put("time", e.time); put("result", e.result)
                }
            }
        ok(buildJsonObject { put("ok", true); put("history", JsonArray(items)) })
    },
)

/** SHA-256 hex of the exact bytes about to be sent. */
internal fun quickScriptDigest(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/**
 * Frozen-digest check: no frozen digest means the caller pinned nothing;
 * a present digest must equal the digest of the bytes actually read.
 */
internal fun quickScriptDigestMatches(expected: String?, bytes: ByteArray): Boolean =
    expected.isNullOrBlank() || expected.equals(quickScriptDigest(bytes), ignoreCase = true)

/**
 * 在已保存 SSH 主机上非交互执行一个导入脚本（或内置体检 script_id="builtin-nodecheck"）。
 *
 * 定时执行走现有 cron direct 机制：schedule_job_direct 的 actions 里放
 * {tool:"quick_script_run", args:{host:"<主机名>", script_id:"<id>"}}。
 * 本工具逐次审批但不在 NO_ALWAYS_ALLOW，cron 无人值守需 YOLO/持久授权/任务级授权，
 * 与 ssh_exec_saved 同口径。异常（退出码非 0 或输出含高风险标记）返回错误信封，
 * cron 侧据此发失败通知；每次运行记入执行历史。
 */
fun quickScriptRunTool(
    context: Context,
    repo: me.rerere.rikkahub.data.repository.SshHostRepository,
    vaultRepository: me.rerere.rikkahub.data.vault.CredentialVaultRepository,
    settingsStore: SettingsStore,
): Tool = Tool(
    name = "quick_script_run",
    description = "Run an imported terminal script (or builtin-nodecheck) non-interactively on a " +
        "saved SSH host. For scheduled checks, call via schedule_job_direct actions " +
        "[{tool:\"quick_script_run\",args:{host,script_id}}]; pin script_sha256 in the " +
        "scheduled args to refuse runs after the script content changes. Abnormal results " +
        "(non-zero exit or high-risk markers in output) return an error so the scheduled " +
        "job notifies.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", prop("Saved SSH host name."))
                put("script_id", prop("Script id from quick_script_list, or builtin-nodecheck."))
                put("timeout_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Total timeout, default 120, max 300.")
                })
                put("script_sha256", prop("Frozen SHA-256 of the script content, normally filled by approval preparation; when present the run is refused if the stored script changed."))
                put("script_version", buildJsonObject {
                    put("type", "integer")
                    put("description", "Frozen script version shown at approval time.")
                })
                put("host_id", prop("Stable saved-host id, normally filled by approval preparation from host."))
                put("bound_host_id", prop("Task-scope bound saved-host id; normally set by the runner, not the caller."))
            },
            required = listOf("host", "script_id"),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input -> prepareQuickScriptApproval(context, repo, input) },
    execute = { json -> executeQuickScriptRun(context, repo, vaultRepository, settingsStore, json) },
)

private suspend fun prepareQuickScriptApproval(
    context: Context,
    repo: me.rerere.rikkahub.data.repository.SshHostRepository,
    input: kotlinx.serialization.json.JsonElement,
): me.rerere.ai.core.ToolApprovalPreparation {
    val obj = input.jsonObjectOrNull
    val host = obj?.optString("host")?.takeIf { it.isNotBlank() }
    val scriptId = obj?.optString("script_id")?.takeIf { it.isNotBlank() }
    return if (obj == null || host == null || scriptId == null) {
        me.rerere.ai.core.ToolApprovalPreparation.Prepared(input)
    } else {
        // Freeze only what is missing: a digest already on the call is
        // the version the approval card shows, even if the stored
        // script has since been updated; execute re-verifies it.
        val frozen = obj.toMutableMap()
        var failure: String? = null
        if (obj.optString("host_id").isNullOrBlank()) {
            val entity = runCatching { repo.getByName(host) }.getOrNull()
            if (entity == null) {
                failure = "no saved host: $host"
            } else {
                frozen["host_id"] = JsonPrimitive(entity.id)
                frozen["host_endpoint"] =
                    JsonPrimitive("${entity.user}@${entity.host}:${entity.port}")
            }
        }
        if (failure == null && scriptId != "builtin-nodecheck" &&
            obj.optString("script_sha256").isNullOrBlank()
        ) {
            val s = store(context)
            val meta = s.get(scriptId)
            val content = meta?.let { s.readContent(scriptId) }
            if (meta == null || content == null) {
                failure = "Script '$scriptId' not found."
            } else {
                // Digest the bytes read here, not only the stored meta,
                // so a meta/content skew cannot freeze a wrong digest.
                frozen["script_sha256"] =
                    JsonPrimitive(quickScriptDigest(content.toByteArray()))
                frozen["script_version"] = JsonPrimitive(meta.version)
                frozen["script_name"] = JsonPrimitive(meta.name)
            }
        }
        if (failure != null) {
            me.rerere.ai.core.ToolApprovalPreparation.Failed(
                listOf(UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "invalid_argument",
                        message = failure.orEmpty(),
                        hint = "Check the parameter values and retry with corrected arguments.",
                    ).toString(),
                )),
            )
        } else {
            me.rerere.ai.core.ToolApprovalPreparation.Prepared(JsonObject(frozen))
        }
    }
}

internal fun quickScriptAnomaly(exitCode: Int?, text: String): Boolean =
    (exitCode != null && exitCode != 0) ||
        // Unicode escapes keep CJK markers out of literals; they match nodecheck output.
        text.contains("\u9ad8\u98ce\u9669") || text.contains("\u98ce\u9669\u9ad8") || text.contains("FAIL")

/**
 * History label for one run: an explicit error result from the SSH
 * delegate (unknown host, auth failure, ...) means the script was not
 * sent, so it records "failed" rather than "sent".
 */
internal fun quickScriptHistoryResult(delegateError: String?, anomaly: Boolean): String = when {
    delegateError != null -> "failed"
    anomaly -> "anomaly"
    else -> "sent"
}

private suspend fun executeQuickScriptRun(
    context: Context,
    repo: me.rerere.rikkahub.data.repository.SshHostRepository,
    vaultRepository: me.rerere.rikkahub.data.vault.CredentialVaultRepository,
    settingsStore: SettingsStore,
    json: kotlinx.serialization.json.JsonElement,
): List<UIMessagePart> {
    val obj = json.jsonObjectOrNull
    val host = obj?.optString("host")?.takeIf { it.isNotBlank() }
        ?: return err("missing_host", "host is required")
    val scriptId = obj.optString("script_id")?.takeIf { it.isNotBlank() }
        ?: return err("missing_script_id", "script_id is required")
    val isWindows = scriptId == "builtin-nodecheck" &&
        builtinNodeCheckIsWindows(context, repo, host)
    val bytes = if (scriptId == "builtin-nodecheck") {
        runCatching {
            context.assets.open(
                me.rerere.rikkahub.ui.pages.extensions.workspace.nodeCheckAssetForPlatform(isWindows),
            ).use { it.readBytes() }
        }.getOrNull()
    } else {
        store(context).readContent(scriptId)?.toByteArray()
    } ?: return err("not_found", "Script '$scriptId' not found.")
    // The bytes read above are the bytes sent below; a frozen digest
    // from approval time must match them, otherwise the script changed
    // after approval and the call needs a fresh approval.
    if (!quickScriptDigestMatches(obj.optString("script_sha256"), bytes)) {
        return err(
            "script_changed_since_approval",
            "Script '$scriptId' changed since approval " +
                "(approved sha256 ${obj.optString("script_sha256")}, " +
                "current ${quickScriptDigest(bytes)}); nothing was executed. " +
                "Re-approve the current version.",
        )
    }
    val command = if (scriptId == "builtin-nodecheck" && isWindows) {
        me.rerere.rikkahub.ui.pages.extensions.workspace.nodeCheckPowerShellCommand(
            bytes,
            "-All -NoInstall -Share none",
        )
    } else {
        me.rerere.rikkahub.ui.pages.extensions.workspace.remoteScriptShellCommand(
            bytes,
            "rikkahub-$scriptId.sh",
            if (scriptId == "builtin-nodecheck") "--all --no-color --share=none --no-install" else "",
        )
    }
    val timeout = obj["timeout_seconds"]?.toString()?.toIntOrNull()?.coerceIn(10, 300) ?: 120
    val delegate = sshExecSavedTool(context, repo, vaultRepository, settingsStore)
    val result = delegate.execute(
        buildJsonObject {
            put("name", host)
            put("command", command)
            put("timeout_seconds", timeout)
            // Carry the frozen/bound host identity into the delegate so
            // it re-verifies the entry and, for task-scope calls, stays
            // off fallback entries.
            obj.optString("host_id")?.takeIf { it.isNotBlank() }
                ?.let { put("host_id", it) }
            obj.optString("bound_host_id")?.takeIf { it.isNotBlank() }
                ?.let { put("bound_host_id", it) }
        },
    )
    val text = result.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    val exitCode = Regex("\"exit_code\"\\s*:\\s*(-?\\d+)").find(text)
        ?.groupValues?.get(1)?.toIntOrNull()
    // An error envelope from the delegate (host deleted, auth failed,
    // connect failed) carries no exit code and no anomaly marker, but
    // the script never ran; it must not record or report as sent.
    val delegateError = ToolErrors.errorSummaryIn(result)
    val anomaly = delegateError == null && quickScriptAnomaly(exitCode, text)
    me.rerere.rikkahub.data.files.QuickCommandHistoryStore(
        File(context.filesDir, "quick-scripts"),
    ).append(
        me.rerere.rikkahub.data.files.QuickCommandHistoryEntry(
            host = host,
            label = scriptId,
            scriptId = scriptId,
            time = System.currentTimeMillis(),
            result = quickScriptHistoryResult(delegateError, anomaly),
        ),
    )
    return if (delegateError != null) {
        // Preserve the delegate's original error envelope and reason.
        result
    } else if (anomaly) {
        err(
            "script_anomaly",
            "Script '$scriptId' on '$host' reported an anomaly (exit_code=$exitCode). " +
                text.take(2000),
        )
    } else {
        result
    }
}

/**
 * 内置体检按主机平台选脚本：主机平台字段（手动或自动探测回写）优先，
 * AUTO 时读探针/banner 缓存；仍判不出按 Linux 跑 sh。
 */
private suspend fun builtinNodeCheckIsWindows(
    context: Context,
    repo: me.rerere.rikkahub.data.repository.SshHostRepository,
    host: String,
): Boolean {
    val hostEntity = runCatching { repo.getByName(host) }.getOrNull() ?: return false
    return when (RemotePlatform.platformFromStored(hostEntity.platform)) {
        me.rerere.rikkahub.data.datastore.SshPlatform.WINDOWS -> true
        me.rerere.rikkahub.data.datastore.SshPlatform.LINUX -> false
        else -> runCatching {
            probePreferredWindows(context, hostEntity.host, hostEntity.port, hostEntity.user)
        }.getOrNull() ?: false
    }
}
