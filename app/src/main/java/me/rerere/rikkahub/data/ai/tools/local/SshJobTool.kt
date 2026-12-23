package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository

/**
 * 后台任务轮询。配合 ssh_exec / ssh_exec_saved 的 background=true 使用：
 * - POSIX 主机：nohup 已 detach，轮询看进程是否还活 + 尾巴输出不可得（重定向 /dev/null）
 * - Windows 主机：Start-Process 输出落 C:\Users\Public\rikkahub_bg_*.log，
 *   轮询读日志尾部即可非阻塞拿进度（不占 SSH 长连接）
 *
 * 非阻塞设计：每次 poll 是一次独立短 SSH exec，立即返回，不持有长会话——
 * AI 发 background 任务 → 干别的 → 隔几轮 poll 拿增量，对话不卡。
 */
fun sshJobPollTool(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
): Tool = Tool(
    name = "ssh_job_poll",
    description = "Poll a background job launched via ssh_exec/ssh_exec_saved with background=true. " +
        "On Windows hosts the job's output is written to a log file returned as [bg_log_path]; pass " +
        "that path here to tail it. Also reports whether the job process is still alive. Returns " +
        "immediately (single short SSH exec) — designed for non-blocking polling.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject { put("type", "string"); put("description", "Saved host name") })
                put("log_path", buildJsonObject { put("type", "string"); put("description", "Log file path from the background call's [bg_log_path] (Windows jobs). Optional for POSIX.") })
                put("lines", buildJsonObject { put("type", "integer"); put("description", "Tail lines to read, default 20") })
                put("process_hint", buildJsonObject { put("type", "string"); put("description", "Optional process name/pattern to check liveness, e.g. 'gradle' or 'java'. Omit to only tail log.") })
            },
            required = listOf("name"),
        )
    },
    execute = { input ->
        val p = (input.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val name = p.optString("name") ?: error("name is required")
        val logPath = p.optString("log_path")
        val lines = p.optInt("lines") ?: 20
        val procHint = p.optString("process_hint")
        val h = repo.getByName(name)
            ?: return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "no saved host: $name", hint = "Check the parameter values and retry with corrected arguments.").toString()
            ))
        val auth = when (val r = resolveHostAuthDetailed(h, vaultRepository, context)) {
            is HostAuthResolution.Ready -> r.auth
            is HostAuthResolution.Unusable -> return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = ToolErrors.classifyMessage(r.reason),
                    message = r.reason,
                ).toString()
            ))
        }
        // 实体存了显式平台时优先；未存时保留原有 logPath C: / 名字关键字逻辑
        val entityPlatform = RemotePlatform.platformFromStored(h.platform)
        val isWindows = when (entityPlatform) {
            SshPlatform.WINDOWS -> true
            SshPlatform.LINUX -> false
            else -> (logPath?.startsWith("C:") == true) ||
                SshPresets.matchesWindowsHint(h.name)
        }

        val pollCmd = buildPollCommand(isWindows, logPath, lines, procHint)

        // Poll through the same route the job was launched on: jump host,
        // alternate dial addresses, per-host options and logical host identity.
        val jumpSpec = when (val jr = resolveJump(h, repo, vaultRepository, context)) {
            is JumpResolution.Ready -> jr.spec
            JumpResolution.NotConfigured -> null
            is JumpResolution.Unusable -> return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(
                    error = ToolErrors.classifyMessage(jr.reason),
                    message = jr.reason,
                ).toString()
            ))
        }
        var lastPayload: JsonObject? = null
        for ((dialHost, dialPort) in h.dialTargets()) {
            val attempt = runCancellableSshOp(20_000L) { sessionRef ->
                execOneShot(
                    context, dialHost, dialPort, h.user, auth, pollCmd, 20_000, sessionRef, null,
                    jump = jumpSpec,
                    extraOptions = h.sshOptions,
                    allowHostKeyRotation = h.allowHostKeyRotation,
                    hostKeyAlias = h.host,
                    logicalPort = h.port,
                )
            }
            lastPayload = attempt
            val err = attempt.optString("error")
            if (err == null || !isAddressFallbackEligible(err)) break
        }
        val payload = lastPayload ?: ToolErrors.envelopeFor(
            error = "connect_failed",
            message = "SSH connection to ${h.host}:${h.port} failed: no address tried",
        )
        // 日志尾部可能含此前 ssh_exec 注入的凭证值（命令 echo/写日志）：poll 是独立调用
        // 拿不到当次注入记录，按 host 维度的登记表 + 永久掩码集兜底。
        val masked = me.rerere.rikkahub.data.ai.tools.inject.maskInjectedValues(
            payload.toString(),
            me.rerere.rikkahub.data.ai.tools.inject.SshInjectedSecrets.get(h.host),
            me.rerere.rikkahub.data.ai.tools.inject.SshInjectedSecrets.retainedRules(),
        )
        listOf(UIMessagePart.Text(masked))
    },
)

/** 轮询命令构造：Windows 走 PowerShell 读日志尾部 + 进程存活，POSIX 走 tail + pgrep。 */
private fun buildPollCommand(
    isWindows: Boolean,
    logPath: String?,
    lines: Int,
    procHint: String?,
): String = if (isWindows) {
    val parts = mutableListOf<String>()
    // 日志尾部（若给了路径且存在）
    logPath?.let { lp ->
        val w = lp.replace("'", "''")
        parts += "if(Test-Path '$w'){Get-Content '$w' -Tail $lines}else{'[log-not-found] $w'}"
    }
    // 进程存活检查（可选）
    procHint?.let { ph ->
        val w = ph.replace("'", "''")
        parts += "if(Get-Process '$w' -ErrorAction SilentlyContinue){'[alive]'}else{'[exited]'}"
    }
    if (parts.isEmpty()) parts += "'[no log path given]'"
    "powershell -NoProfile -Command \"" + parts.joinToString("; ") + "\""
} else {
    val parts = mutableListOf<String>()
    logPath?.let { lp -> parts += "tail -n $lines ${shellSingleQuote(lp)} 2>/dev/null || echo '[no-log]'" }
    procHint?.let { ph -> parts += "pgrep -f ${shellSingleQuote(ph)} >/dev/null && echo '[alive]' || echo '[exited]'" }
    if (parts.isEmpty()) parts += "echo '[no log path given]'"
    parts.joinToString("; ")
}
