package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.vault.VAULT_EXPORT_TARGET_NAME_ARG
import me.rerere.rikkahub.data.vault.VAULT_EXPORT_TARGET_PATH_ARG
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.AlarmClock
import me.rerere.hugeicons.stroke.Api
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.Bug01
import me.rerere.hugeicons.stroke.Calendar02
import me.rerere.hugeicons.stroke.ChartHistogram
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.CoinsDollar
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Delete03
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.FileAdd
import me.rerere.hugeicons.stroke.FileEdit
import me.rerere.hugeicons.stroke.FileView
import me.rerere.hugeicons.stroke.Edit02
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.ListSetting
import me.rerere.hugeicons.stroke.ServerStack01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.ShieldKey
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Timer01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.richtext.HighlightCodeBlock

/**
 * 「只改标题、摘要复用通用特征渲染」的族渲染器。
 *
 * 这批工具的输出形态各异、彼此不复用，但相比默认渲染器，它们真正缺的只是**标题说清在干什么**：
 * 摘要沿用默认那套「按输出特征渲染」（终端输出 / 列表 / 键值对 / 长文本），不再为每个工具
 * 重复实现一遍摘要逻辑。净效果：比默认渲染器少做一次全量特征分析，标题也可读。
 *
 * 加新工具：`internal val XxxToolUI = TitledToolUI("<工具名>", R.string.<标题>, HugeIcons.<图标>)`
 * 并在 [ToolUIRegistry] 注册；标题文案 7 语言一次补齐。
 */
internal class TitledToolUI(
    override val toolName: String,
    private val titleRes: Int,
    private val iconVector: ImageVector,
) : ToolUIRenderer {
    override fun icon(context: ToolUIContext): ImageVector = iconVector

    override fun iconColorKey(context: ToolUIContext): ToolIconColor =
        when (context.tool.toolName) {
            "vault_credential_permanent_delete",
            "acp_subagent_cancel" -> ToolIconColor.RED
            "vault_http_exec",
            "vault_ssh_exec",
            "get_tool_schema",
            "list_tools",
            "list_ssh_hosts",
            "save_ssh_host",
            "subagent_dispatch" -> ToolIconColor.PURPLE
            "check_token_usage",
            "tool_surface_report",
            "ssh_job_poll",
            "schedule_job_direct",
            "schedule_job_llm" -> ToolIconColor.TEAL
            "workspace_list",
            "file_info" -> ToolIconColor.GREEN
            else -> ToolIconColor.GRAY
        }

    @Composable
    override fun title(context: ToolUIContext): String = stringResource(titleRes)

    override fun hasSummary(context: ToolUIContext): Boolean = defaultSummaryText(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        defaultSummaryText(context)?.let { text ->
            HighlightCodeBlock(
                code = text,
                language = "text",
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ---- 凭证库（值一律不进 UI；摘要只呈现输出特征）----
internal val VaultCredentialNamesToolUI =
    TitledToolUI("vault_credential_names", R.string.tool_ui_vault_names, HugeIcons.Key01)

internal val VaultCredentialMetaToolUI =
    TitledToolUI("vault_credential_meta", R.string.tool_ui_vault_meta, HugeIcons.Settings02)

internal val VaultCredentialPrepareToolUI =
    TitledToolUI("vault_credential_prepare", R.string.tool_ui_vault_prepare, HugeIcons.Add01)

internal val VaultCredentialUpdateToolUI =
    TitledToolUI("vault_credential_update", R.string.tool_ui_vault_update, HugeIcons.Edit02)

internal val VaultCredentialPermanentDeleteToolUI =
    TitledToolUI(
        "vault_credential_permanent_delete",
        R.string.tool_ui_vault_permanent_delete,
        HugeIcons.Delete03,
    )

internal val VaultExportEnvToolUI =
    TitledToolUI("vault_export_env", R.string.tool_ui_vault_export, HugeIcons.Bash)

internal val VaultExportFileToolUI =
    TitledToolUI("vault_export_file", R.string.tool_ui_vault_export, HugeIcons.Bash)

internal val VaultExportLoadCredsToolUI =
    TitledToolUI("vault_export_loadcreds", R.string.tool_ui_vault_export_loadcreds, HugeIcons.Bash)

internal val VaultHttpExecToolUI =
    TitledToolUI("vault_http_exec", R.string.tool_ui_vault_http, HugeIcons.Api)

internal val VaultSshExecToolUI =
    TitledToolUI("vault_ssh_exec", R.string.tool_ui_vault_ssh, HugeIcons.ShieldKey)

// ---- 诊断 / 元工具 ----
internal val DiagnosticsToolUI =
    TitledToolUI("diagnostics", R.string.tool_ui_diagnostics, HugeIcons.Bug01)

internal val GetToolSchemaToolUI =
    TitledToolUI("get_tool_schema", R.string.tool_ui_get_schema, HugeIcons.Code)

internal val CheckTokenUsageToolUI =
    TitledToolUI("check_token_usage", R.string.tool_ui_token_usage, HugeIcons.CoinsDollar)

internal val ListToolsToolUI =
    TitledToolUI("list_tools", R.string.tool_ui_list_tools, HugeIcons.CheckList)

internal val ToolSurfaceReportToolUI =
    TitledToolUI("tool_surface_report", R.string.tool_ui_surface_report, HugeIcons.ChartHistogram)

// ---- SSH 主机 / 作业与工作区、文件、子代理 ----
internal val SshHostsToolUI =
    TitledToolUI("list_ssh_hosts", R.string.tool_ui_ssh_hosts, HugeIcons.Connect)

internal val SaveSshHostToolUI =
    TitledToolUI("save_ssh_host", R.string.tool_ui_ssh_save_host, HugeIcons.ServerStack01)

internal val SshJobPollToolUI =
    TitledToolUI("ssh_job_poll", R.string.tool_ui_ssh_job_poll, HugeIcons.Timer01)

internal val WorkspaceListToolUI =
    TitledToolUI("workspace_list", R.string.tool_ui_workspace_list, HugeIcons.ListSetting)

internal val SaveRemoteWorkspaceToolUI =
    TitledToolUI("save_remote_workspace", R.string.tool_ui_save_remote_workspace, HugeIcons.ServerStack01)

internal val SaveSandboxWorkspaceToolUI =
    TitledToolUI("save_sandbox_workspace", R.string.tool_ui_save_sandbox_workspace, HugeIcons.ServerStack01)

internal val DeleteWorkspaceToolUI =
    TitledToolUI("delete_workspace", R.string.tool_ui_delete_workspace, HugeIcons.Delete03)

internal val FileInfoToolUI =
    TitledToolUI("file_info", R.string.tool_ui_file_info, HugeIcons.InformationCircle)

internal data class ExternalAgentMessageSummary(
    val task: String?,
    val status: String?,
    val result: String?,
)

private fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

/** Extract only task/status/result text that the two agent tools actually return. */
internal fun externalAgentMessageSummary(
    arguments: JsonElement,
    content: JsonElement?,
    isAcp: Boolean,
): ExternalAgentMessageSummary {
    val args = arguments as? JsonObject
    val output = content as? JsonObject
    val data = output?.get("data") as? JsonObject
    val status = if (isAcp) {
        output?.stringValue("success")?.toBooleanStrictOrNull()?.let { if (it) "SUCCEEDED" else "FAILED" }
            ?: output?.stringValue("status")
            ?: if (output?.stringValue("message") != null) "FAILED" else null
    } else {
        output?.stringValue("status")
    }
    val result = if (isAcp) {
        output?.stringValue("text")
            ?: output?.stringValue("partial_text")
            ?: data?.stringValue("partial_text")
            ?: output?.stringValue("message")
            ?: data?.stringValue("message")
    } else {
        output?.stringValue("result")
            ?: output?.stringValue("error")
            ?: output?.stringValue("message")
            ?: data?.stringValue("message")
    }
    return ExternalAgentMessageSummary(
        task = args?.stringValue("task"),
        status = status,
        result = result?.let { if (it.length > 8_000) it.take(8_000) + "…" else it },
    )
}

internal fun externalAgentStatusStringResource(status: String?): Int? =
    when (status?.uppercase()) {
        "PENDING", "RUNNING" -> R.string.chat_server_tool_in_progress
        "SUCCEEDED" -> R.string.chat_server_tool_completed
        "FAILED", "TIMED_OUT", "CANCELLED" -> R.string.chat_server_tool_failed
        else -> null
    }

private class ExternalAgentToolUI(
    override val toolName: String,
    private val titleRes: Int,
    private val iconVector: ImageVector,
    private val isAcp: Boolean,
) : ToolUIRenderer {
    override fun icon(context: ToolUIContext): ImageVector = iconVector

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.PURPLE

    @Composable
    override fun title(context: ToolUIContext): String = stringResource(titleRes)

    override fun hasSummary(context: ToolUIContext): Boolean =
        externalAgentMessageSummary(context.arguments, context.content, isAcp).let {
            !it.task.isNullOrBlank() || !it.status.isNullOrBlank() || !it.result.isNullOrBlank()
        }

    @Composable
    override fun Summary(context: ToolUIContext) {
        val summary = externalAgentMessageSummary(context.arguments, context.content, isAcp)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            summary.status?.let { status ->
                val statusRes = externalAgentStatusStringResource(status)
                val statusLabel = statusRes?.let { stringResource(it) } ?: status
                Text(
                    text = stringResource(R.string.tool_ui_external_agent_status, statusLabel),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (statusRes == R.string.chat_server_tool_failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            summary.task?.let { task ->
                Text(
                    text = stringResource(R.string.tool_ui_external_agent_task),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = task,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            summary.result?.let { result ->
                Text(
                    text = stringResource(R.string.tool_ui_external_agent_result),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = result,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal val SubagentDispatchToolUI: ToolUIRenderer =
    ExternalAgentToolUI(
        toolName = "subagent_dispatch",
        titleRes = R.string.tool_ui_subagent_dispatch,
        iconVector = HugeIcons.AiBrain01,
        isAcp = false,
    )

internal val AcpSubagentToolUI: ToolUIRenderer =
    ExternalAgentToolUI(
        toolName = "acp_subagent",
        titleRes = R.string.mcp_tool_acp_subagent,
        iconVector = HugeIcons.Connect,
        isAcp = true,
    )

internal val AcpSubagentListToolUI =
    TitledToolUI("acp_subagent_list", R.string.tool_ui_acp_subagent_list, HugeIcons.Connect)

internal val AcpSubagentGetToolUI =
    TitledToolUI("acp_subagent_get", R.string.tool_ui_acp_subagent_get, HugeIcons.Connect)

internal val AcpSubagentCancelToolUI =
    TitledToolUI("acp_subagent_cancel", R.string.tool_ui_acp_subagent_cancel, HugeIcons.Connect)

internal val SkillSetEnabledToolUI =
    TitledToolUI("skill_set_enabled", R.string.tool_ui_skill_set_enabled, HugeIcons.Sparkles)

// ACP agent tool-call kinds (read/edit/write/execute/delete) reuse the same
// card family as the app's own tools so both render like chat-page tools.
internal val AcpKindReadToolUI =
    TitledToolUI("read", R.string.tool_ui_read_file_default, HugeIcons.FileView)

internal val AcpKindEditToolUI =
    TitledToolUI("edit", R.string.tool_ui_edit_file_default, HugeIcons.FileEdit)

internal val AcpKindWriteToolUI =
    TitledToolUI("write", R.string.tool_ui_write_file_default, HugeIcons.FileAdd)

internal val AcpKindExecuteToolUI =
    TitledToolUI("execute", R.string.tool_ui_shell_default, HugeIcons.ComputerTerminal01)

internal val AcpKindDeleteToolUI =
    TitledToolUI("delete", R.string.tool_ui_delete_file_default, HugeIcons.Delete03)

internal val ScheduleJobDirectToolUI: ToolUIRenderer =
    object : ToolUIRenderer by TitledToolUI("schedule_job_direct", R.string.tool_ui_schedule_job_direct, HugeIcons.AlarmClock) {
        override val toolName: String = "schedule_job_direct"
    }

internal val ScheduleJobLlmToolUI: ToolUIRenderer =
    object : ToolUIRenderer by TitledToolUI("schedule_job_llm", R.string.tool_ui_schedule_job_llm, HugeIcons.Calendar02) {
        override val toolName: String = "schedule_job_llm"
    }

/**
 * MCP 工具的通用渲染器。
 *
 * 名字是运行时拼的（`mcp__<serverId>__<toolName>`）→ **不进注册表**（注册了会被判“死键”），
 * 由 [ToolUIRegistry.resolve] 的前缀回退命中。标题把 `mcp__<serverId>__` 这段噪音剥掉，
 * 摘要沿用通用特征渲染（终端 / 列表 / 键值对）。
 */
internal object McpToolUI : ToolUIRenderer {
    /** 前缀哨兵：resolve 用它做回退判断。 */
    const val PREFIX = "mcp__"

    override val toolName: String = PREFIX

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.Connect

    override fun iconColorKey(context: ToolUIContext): ToolIconColor = ToolIconColor.PURPLE

    @Composable
    override fun title(context: ToolUIContext): String =
        stringResource(R.string.tool_ui_mcp_call, mcpToolLabel(context.tool.toolName))

    override fun hasSummary(context: ToolUIContext): Boolean = defaultSummaryText(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        defaultSummaryText(context)?.let { text ->
            HighlightCodeBlock(
                code = text,
                language = "text",
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** `mcp__<serverId>__<toolName>` → 只留工具名（serverId 是 uuid，显示它没意义）。 */
private fun mcpToolLabel(raw: String): String {
    val rest = raw.removePrefix(McpToolUI.PREFIX)
    return rest.substringAfter("__", rest)
}


internal data class VaultExportApprovalDetails(
    val targetWorkspaceName: String,
    val targetPath: String,
)

internal fun isVaultPlaintextExportTool(toolName: String): Boolean =
    toolName == "vault_export_env" || toolName == "vault_export_loadcreds" || toolName == "vault_export_file"

/** Reads only target metadata; credential arguments and values never enter the approval summary. */
internal fun vaultExportApprovalDetails(
    toolName: String,
    input: JsonElement,
): VaultExportApprovalDetails? {
    if (!isVaultPlaintextExportTool(toolName)) return null
    val params = input as? JsonObject
    val targetName =
        (params?.get(VAULT_EXPORT_TARGET_NAME_ARG) as? JsonPrimitive)?.contentOrNull
            ?: (params?.get("workspace") as? JsonPrimitive)?.contentOrNull
    val defaultPath =
        if (toolName == "vault_export_env") "tmp/vault-env.sh" else "tmp/load-creds-export.sh"
    val targetPath =
        (params?.get(VAULT_EXPORT_TARGET_PATH_ARG) as? JsonPrimitive)?.contentOrNull
            ?: defaultPath
    return VaultExportApprovalDetails(targetName.orEmpty(), targetPath)
}

internal fun vaultExportSafeArguments(toolName: String, input: JsonElement): JsonObject? {
    val details = vaultExportApprovalDetails(toolName, input) ?: return null
    return buildJsonObject {
        put(VAULT_EXPORT_TARGET_NAME_ARG, JsonPrimitive(details.targetWorkspaceName))
        put(VAULT_EXPORT_TARGET_PATH_ARG, JsonPrimitive(details.targetPath))
    }
}

@Composable
internal fun VaultExportApprovalSummary(toolName: String, input: JsonElement) {
    val details = vaultExportApprovalDetails(toolName, input) ?: return
    val targetName = details.targetWorkspaceName.ifBlank {
        stringResource(R.string.vault_export_approval_default_workspace)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = stringResource(R.string.vault_export_approval_target, targetName, details.targetPath),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.vault_export_approval_warning),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}
