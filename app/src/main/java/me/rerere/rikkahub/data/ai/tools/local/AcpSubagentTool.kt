package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.database.sqlite.SQLiteException
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import java.io.BufferedReader
import java.io.IOException
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.subagent.SubAgentDefaults
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.subagent.encodeRun
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository

private const val TAG_ACP = "AcpSubagentTool"
private const val ACP_MAX_BUFFERED_SESSION_EVENTS = 256

/** Tool name; also the LocalToolOption serial name. */
internal const val ACP_SUBAGENT_TOOL_NAME = "acp_subagent"

private const val ACP_DEFAULT_TIMEOUT_SECONDS = 600
private const val ACP_MAX_TIMEOUT_SECONDS = 1800
private const val ACP_CONNECT_TIMEOUT_MS = 30_000
private const val ACP_CANCEL_GRACE_MS = 2_000L

/** Cap on queued protocol lines; the reader blocks past this (backpressure). */
internal const val ACP_MAX_QUEUED_LINES = 512

/** Cap on the remote login-directory probe output (one path line is enough). */
private const val ACP_HOME_PROBE_MAX_BYTES = 8 * 1024

/** Cap on the remote login-directory probe wait, within the call deadline. */
private const val ACP_HOME_PROBE_TIMEOUT_MS = 30_000L

/**
 * Delegate one task to an ACP agent process running on a saved SSH host.
 *
 * The agent process is started over the existing SSH infrastructure: the saved
 * host entry supplies address, credentials (including vault references) and
 * jump-host routing, the session comes from [sharedSshSessionCache], and the
 * ACP conversation runs over one exec channel's stdin/stdout on that session.
 * No separate connection management exists for this tool.
 *
 * The tool is only assembled when the feature is enabled and configured in
 * settings (see LocalTools); the checks in execute are a second line so a
 * stale tool list cannot run it after the feature is switched off.
 */
fun acpSubagentTool(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    // Background dispatch shares the sub-agent registry (status/result/cancel
    // semantics and the global concurrency cap) and runs on the app scope so
    // it survives the dispatching turn. Null registry/scope = foreground only;
    // a background request then fails visibly instead of silently blocking.
    registry: SubAgentRegistry? = null,
    appScope: CoroutineScope? = null,
    callerContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = ACP_SUBAGENT_TOOL_NAME,
    description =
        "Delegate one task to an ACP sub-agent running on a saved SSH host and return its " +
            "final text. The sub-agent works in the given remote working directory with its " +
            "own tools. By default this call blocks until it finishes or times out; with " +
            "run_in_background=true it returns immediately with a run id to poll with " +
            "acp_subagent_get (list with acp_subagent_list, stop with acp_subagent_cancel), " +
            "mirroring subagent_dispatch. Use it for self-contained coding or investigation " +
            "tasks on that host. Approval is required for every call (background included, " +
            "no Always Allow) and shows the destination endpoint, remote command and task. " +
            "Examples: foreground {task: 'Fix the failing parser tests and report the diff'}; " +
            "background {task: 'Audit the repo for TODOs and summarise', " +
            "run_in_background: true, label: 'todo-audit'} then acp_subagent_get(id).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task", buildJsonObject { put("type", "string"); put("description", "Task for the sub-agent, stated self-contained with the expected result") })
                put("host", buildJsonObject { put("type", "string"); put("description", "Saved SSH host name; omit to use the configured default host") })
                put("cwd", buildJsonObject { put("type", "string"); put("description", "Absolute remote working directory for the sub-agent session; omit to use the configured default or the remote login directory") })
                put("model", buildJsonObject { put("type", "string"); put("description", "Model id offered by the sub-agent; omit to use the configured default or the agent default") })
                put("mode", buildJsonObject { put("type", "string"); put("description", "Mode id offered by the sub-agent (for example default/accept_edits/plan); omit to keep the agent default") })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout in seconds (default 600, max 1800)") })
                put("run_in_background", buildJsonObject { put("type", "boolean"); put("description", "Default false: block until the sub-agent finishes. True: dispatch in the background and return the run id immediately; poll acp_subagent_get for status/result, acp_subagent_cancel to stop it.") })
                put("label", buildJsonObject { put("type", "string"); put("description", "Optional short label for a background run, shown in acp_subagent_list (max 60 chars). Omit to derive one from the task.") })
                put("host_id", buildJsonObject { put("type", "string"); put("description", "Stable saved-host id, filled by approval preparation; when present it must match the entry host resolves to") })
                put("host_endpoint", buildJsonObject { put("type", "string"); put("description", "Approved destination as user@host:port, filled by approval preparation") })
                put("command", buildJsonObject { put("type", "string"); put("description", "Configured remote agent command, filled by approval preparation; execution refuses when the configured command changed since approval") })
                put("target_fingerprint", buildJsonObject { put("type", "string"); put("description", "Fingerprint of the approved destination entry, filled by approval preparation") })
                put("cwd_frozen", buildJsonObject { put("type", "string"); put("description", "Resolved cwd frozen by approval preparation (empty string means remote default)") })
                put("model_frozen", buildJsonObject { put("type", "string"); put("description", "Resolved model frozen by approval preparation (empty string means agent default)") })
                put("approval_prepared", buildJsonObject { put("type", "boolean"); put("description", "Marker set by approval preparation when it froze the destination snapshot; inputs carrying snapshot fields without it are re-frozen") })
            },
            required = listOf("task"),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input ->
        prepareAcpApproval(input, repo, settingsStore)
    },
    execute = { input ->
        val params = input.jsonObjectOrNull ?: JsonObject(emptyMap())
        val result = if (params.optBoolean("run_in_background") == true) {
            dispatchAcpBackground(context, repo, vaultRepository, settingsStore, registry, appScope, callerContext, params)
        } else {
            runAcpSubagent(context, repo, vaultRepository, settingsStore, params)
        }
        listOf(UIMessagePart.Text(result.toString()))
    },
)

/** One validated acp_subagent call. */
private data class AcpCall(
    val task: String,
    val hostName: String,
    val command: String,
    /** Absolute remote path; null means resolve the remote login directory. */
    val cwd: String?,
    val model: String?,
    val mode: String?,
    val timeoutSeconds: Int,
    val snapshot: AcpTargetSnapshot,
)

/**
 * Destination frozen at approval time. The approval card shows the
 * effective host, endpoint and remote command (defaults resolved), and
 * execution re-verifies all of them: a saved-host entry edited, deleted
 * and recreated, or a configured command changed between approval and
 * execution is a different destination than the one approved, so the
 * call is refused and must be approved again instead of silently
 * following the new configuration.
 */
internal data class AcpTargetSnapshot(
    val hostId: String,
    val endpoint: String,
    val command: String,
    val fingerprint: String,
    /** Frozen resolved cwd at approval time ("" = approved remote default; null = pre-freeze legacy snapshot). */
    val cwdFrozen: String? = null,
    /** Frozen resolved model at approval time ("" = approved agent default; null = pre-freeze legacy snapshot). */
    val modelFrozen: String? = null,
    /** Frozen resolved mode at approval time ("" = approved agent default; null = pre-legacy snapshot). */
    val modeFrozen: String? = null,
)

/** Marker approval preparation stamps next to the frozen snapshot fields. */
internal const val ACP_APPROVAL_PREPARED_FIELD = "approval_prepared"

/** Snapshot fields only approval preparation may author. */
internal val ACP_SNAPSHOT_FIELDS = listOf(
    "host_id", "host_endpoint", "command", "target_fingerprint",
    "cwd_frozen", "model_frozen", "mode_frozen", ACP_APPROVAL_PREPARED_FIELD,
)

/**
 * True only when [params] carries a snapshot stamped by approval
 * preparation. Snapshot fields supplied without the marker are treated
 * as caller-authored and re-frozen from the current configuration, so
 * a caller cannot pre-fill a destination the approval card never saw.
 */
internal fun acpSnapshotIsPrepared(params: JsonObject): Boolean =
    acpSnapshotFromParams(params) != null &&
        (params[ACP_APPROVAL_PREPARED_FIELD] as? JsonPrimitive)?.content == "true"

/** [params] with every preparation-authored snapshot field removed. */
internal fun acpStripSnapshotFields(params: JsonObject): JsonObject =
    JsonObject(params.filterKeys { it !in ACP_SNAPSHOT_FIELDS })

internal fun acpSnapshotFromParams(params: JsonObject): AcpTargetSnapshot? {
    val hostId = params.optString("host_id")?.takeIf { it.isNotBlank() } ?: return null
    val endpoint = params.optString("host_endpoint")?.takeIf { it.isNotBlank() } ?: return null
    val command = params.optString("command")?.takeIf { it.isNotBlank() } ?: return null
    val fingerprint = params.optString("target_fingerprint")
        ?.takeIf { it.isNotBlank() } ?: return null
    val cwdFrozen = params.optString("cwd_frozen")
    val modelFrozen = params.optString("model_frozen")
    val modeFrozen = params.optString("mode_frozen")
    return AcpTargetSnapshot(hostId, endpoint, command, fingerprint, cwdFrozen, modelFrozen, modeFrozen)
}

/**
 * Fingerprint of the destination-relevant entry fields, including the
 * jump entry when one is configured. Credential values are never hashed
 * into the prepared input (it is persisted on the tool message, where a
 * value hash would be an offline guessing oracle); only credential
 * presence and vault reference names are bound, so rotating a value
 * behind the same reference does not void an approval, while switching
 * the reference or the credential kind does.
 */
internal fun acpTargetFingerprint(host: SshHostEntity, jump: SshHostEntity?): String {
    val fields = acpHostFingerprintFields(host) +
        listOf("jump=" + (jump?.let { acpHostFingerprintFields(it).joinToString(",") } ?: ""))
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(fields.joinToString("\n").toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

private fun acpHostFingerprintFields(host: SshHostEntity): List<String> = listOf(
    "id=" + host.id,
    "name=" + host.name,
    "host=" + host.host,
    "port=" + host.port,
    "user=" + host.user,
    "jumpHost=" + host.jumpHost.orEmpty(),
    "fallbackAddresses=" + host.fallbackAddressesJson.orEmpty(),
    "sshOptions=" + host.sshOptions.orEmpty(),
    "platform=" + host.platform,
    "allowHostKeyRotation=" + host.allowHostKeyRotation,
    "proxyCommand=" + host.proxyCommand.orEmpty(),
    "vaultCredentialRef=" + host.vaultCredentialRef.orEmpty(),
    "vaultCertificateRef=" + host.vaultCertificateRef.orEmpty(),
    "hasPassword=" + !host.password.isNullOrEmpty(),
    "hasPrivateKey=" + !host.privateKey.isNullOrEmpty(),
    "hasPassphrase=" + !host.passphrase.isNullOrEmpty(),
    "hasCertificate=" + !host.certificate.isNullOrEmpty(),
)

/**
 * Why the current destination no longer matches the approved snapshot,
 * or null when it still does. [currentCommand] is the configured remote
 * command at execution time.
 */
internal fun acpSnapshotMismatch(
    snapshot: AcpTargetSnapshot,
    host: SshHostEntity,
    jump: SshHostEntity?,
    currentCommand: String,
): String? = when {
    snapshot.hostId != host.id ->
        "saved host '${host.name}' no longer resolves to the approved host id"
    snapshot.endpoint != "${host.user}@${host.host}:${host.port}" ->
        "saved host '${host.name}' endpoint changed since approval"
    snapshot.command != currentCommand ->
        "configured ACP command changed since approval"
    snapshot.fingerprint != acpTargetFingerprint(host, jump) ->
        "saved host '${host.name}' destination settings changed since approval"
    else -> null
}

private fun acpApprovalFailed(error: String, message: String, hint: String) =
    ToolApprovalPreparation.Failed(
        listOf(
            UIMessagePart.Text(
                ToolErrors.envelopeFor(error = error, message = message, hint = hint).toString(),
            ),
        ),
    )

/**
 * Freeze the effective destination into the prepared input so the
 * approval card and execution observe the same values. An input that
 * already carries a snapshot is kept as approved; execution re-verifies
 * it against the current entry instead of re-freezing to a changed one.
 */
private suspend fun prepareAcpApproval(
    input: kotlinx.serialization.json.JsonElement,
    repo: SshHostRepository,
    settingsStore: SettingsStore,
): ToolApprovalPreparation {
    val params = input.jsonObjectOrNull
        ?: return ToolApprovalPreparation.Prepared(input)
    if (acpSnapshotIsPrepared(params)) {
        return ToolApprovalPreparation.Prepared(input)
    }
    val settings = settingsStore.settingsFlow.value
    val hostName = params.optString("host")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentHostName.trim()
    val command = settings.acpSubagentCommand.trim()
    if (!settings.acpSubagentEnabled || !acpConfigComplete(hostName, command)) {
        return acpApprovalFailed(
            error = "acp_not_configured",
            message = "ACP sub-agent is not enabled or not configured (saved host and command are required)",
            hint = "Enable it in Settings after choosing a saved SSH host and command, then retry.",
        )
    }
    val host = runCatching { repo.getByName(hostName) }.getOrNull()
        ?: return acpApprovalFailed(
            error = "invalid_argument",
            message = "no saved host: $hostName",
            hint = "Pick an existing saved SSH host in Settings or pass host with a saved host name.",
        )
    val jump = host.jumpHost?.takeIf { it.isNotBlank() }
        ?.let { runCatching { repo.getByName(it) }.getOrNull() }
    val cwd = params.optString("cwd")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentCwd.trim().takeIf { it.isNotEmpty() }
    val model = params.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentModel.trim().takeIf { it.isNotEmpty() }
    val mode = params.optString("mode")?.trim()?.takeIf { it.isNotEmpty() }
    // Caller-authored snapshot fields (no preparation marker) never
    // survive: the frozen values below are the only ones execution
    // will bind to, including cwd_frozen/model_frozen.
    val frozen = acpStripSnapshotFields(params).toMutableMap()
    frozen["host"] = JsonPrimitive(hostName)
    frozen["host_id"] = JsonPrimitive(host.id)
    frozen["host_endpoint"] = JsonPrimitive("${host.user}@${host.host}:${host.port}")
    frozen["command"] = JsonPrimitive(command)
    frozen["target_fingerprint"] = JsonPrimitive(acpTargetFingerprint(host, jump))
    if (cwd != null) frozen["cwd"] = JsonPrimitive(cwd)
    if (model != null) frozen["model"] = JsonPrimitive(model)
    if (mode != null) frozen["mode"] = JsonPrimitive(mode)
    frozen["cwd_frozen"] = JsonPrimitive(cwd.orEmpty())
    frozen["model_frozen"] = JsonPrimitive(model.orEmpty())
    frozen["mode_frozen"] = JsonPrimitive(mode.orEmpty())
    frozen[ACP_APPROVAL_PREPARED_FIELD] = JsonPrimitive(true)
    return ToolApprovalPreparation.Prepared(JsonObject(frozen))
}

private sealed interface AcpValidation {
    data class Ready(val call: AcpCall) : AcpValidation
    data class Refused(val envelope: JsonObject) : AcpValidation
}

/**
 * Synchronous pre-flight shared by foreground and background dispatch:
 * feature switch, task, configuration, cwd shape, and the approval-frozen
 * destination snapshot. A background dispatch runs this before returning
 * a run id, so an instantly-refusable call fails in the dispatching turn
 * instead of surfacing later as a FAILED run nobody polls.
 */
private fun validateAcpCall(
    settingsStore: SettingsStore,
    params: JsonObject,
): AcpValidation {
    val settings = settingsStore.settingsFlow.value
    if (!settings.acpSubagentEnabled) {
        return AcpValidation.Refused(ToolErrors.envelopeFor(
            error = "acp_not_enabled",
            message = "ACP sub-agent is not enabled",
            hint = "Enable it in Settings after choosing a saved SSH host and command.",
        ))
    }
    val task = params.optString("task")?.trim().orEmpty()
    if (task.isEmpty()) {
        return AcpValidation.Refused(ToolErrors.envelopeFor(
            error = "invalid_argument",
            message = "task is required",
            hint = "Pass a self-contained task description.",
        ))
    }
    val hostName = params.optString("host")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentHostName.trim()
    val command = settings.acpSubagentCommand.trim()
    if (!acpConfigComplete(hostName, command)) {
        return AcpValidation.Refused(ToolErrors.envelopeFor(
            error = "acp_not_configured",
            message = "ACP sub-agent is not configured (saved host and command are required)",
            hint = "Choose a saved SSH host and set the agent command in Settings, then retry.",
        ))
    }
    val cwd = params.optString("cwd")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentCwd.trim().takeIf { it.isNotEmpty() }
    // The session working directory must be absolute: a relative value is
    // rejected here, an omitted one resolves to the remote login directory.
    if (cwd != null && !acpCwdIsAbsolute(cwd)) {
        return AcpValidation.Refused(ToolErrors.envelopeFor(
            error = "invalid_argument",
            message = "cwd must be an absolute remote path: $cwd",
            hint = "Pass an absolute path (for example /home/user/project), " +
                "or omit cwd to use the remote login directory.",
        ))
    }
    val model = params.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentModel.trim().takeIf { it.isNotEmpty() }
    val mode = params.optString("mode")?.trim()?.takeIf { it.isNotEmpty() }
    val timeoutSeconds = (params.optInt("timeout_seconds") ?: ACP_DEFAULT_TIMEOUT_SECONDS)
        .coerceIn(10, ACP_MAX_TIMEOUT_SECONDS)
    // Execution only runs against the destination frozen at approval
    // time. A call that never went through approval preparation has no
    // approved destination to bind to and is refused, not resolved
    // against whatever the configuration points at now.
    val snapshot = acpSnapshotFromParams(params)
        ?: return AcpValidation.Refused(ToolErrors.envelopeFor(
            error = "acp_approval_snapshot_missing",
            message = "ACP sub-agent call has no approved destination snapshot; nothing was executed",
            hint = "Approve the call in the app so the destination host and command are shown and frozen first.",
        ))
    acpFrozenMismatchEnvelope(snapshot, command, cwd, model, mode)?.let { return AcpValidation.Refused(it) }
    return AcpValidation.Ready(AcpCall(task, hostName, command, cwd, model, mode, timeoutSeconds, snapshot))
}

private suspend fun runAcpSubagent(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    params: JsonObject,
): JsonObject = when (val validation = validateAcpCall(settingsStore, params)) {
    is AcpValidation.Refused -> validation.envelope
    is AcpValidation.Ready ->
        executeAcpCall(context, repo, vaultRepository, settingsStore, validation.call)
}

/** Run one validated call to completion (foreground body, also the background job body). */
private suspend fun executeAcpCall(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    call: AcpCall,
): JsonObject {
    val hostName = call.hostName
    val timeoutSeconds = call.timeoutSeconds
    val sessionRef = AtomicReference<Session?>(null)
    val channelRef = AtomicReference<ChannelExec?>(null)
    return try {
        // Backstop deadline beyond the protocol deadline: the protocol runner
        // enforces the task timeout itself (with session/cancel and partial
        // text); this only fires if something below wedges.
        withTimeoutOrNull(timeoutSeconds * 1000L + 60_000L) {
            withAcpHostSession(context, repo, vaultRepository, settingsStore, call, sessionRef, channelRef)
        } ?: acpFailureEnvelope(
            stage = "timeout",
            message = "ACP sub-agent did not finish within ${timeoutSeconds}s",
            hostName = hostName,
        )
    } finally {
        // Timeout or cancellation: closing the channel ends the remote agent
        // process; invalidating the cached session unblocks any reader thread
        // still parked on the socket. On the normal path both refs are
        // already cleared by the session helper.
        channelRef.getAndSet(null)?.let { runCatching { it.disconnect() } }
        sessionRef.getAndSet(null)?.let { sharedSshSessionCache.invalidateSession(it) }
    }
}

/**
 * Continuing-authorisation check for inner permission grants: the outer
 * approval covers this task on this destination while the feature stays
 * enabled and the destination stays as approved. Disabling the feature or
 * editing the entry mid-run revokes the basis for further auto-grants; the
 * conversation then cancels the pending permission request and stops
 * visibly instead of granting against a configuration the user already
 * withdrew. Returns null while the basis still holds, else the reason.
 */
private fun acpAuthorizationCheck(
    repo: SshHostRepository,
    settingsStore: SettingsStore,
    call: AcpCall,
): suspend () -> String? = { checkAcpAuthorization(repo, settingsStore, call) }

private suspend fun checkAcpAuthorization(
    repo: SshHostRepository,
    settingsStore: SettingsStore,
    call: AcpCall,
): String? {
    val current = settingsStore.settingsFlow.value
    return when {
        !current.acpSubagentEnabled ->
            "ACP sub-agent was disabled while the sub-agent was running"
        current.acpSubagentCommand.trim() != call.snapshot.command ->
            "configured ACP command changed while the sub-agent was running"
        else -> {
            val freshHost = loadHostForReverify(repo, call.hostName).getOrElse { e ->
                AppLog.w(TAG_ACP, "failed to re-verify saved host '${call.hostName}' during ACP run", e)
                return "could not verify saved host '${call.hostName}' while the sub-agent was running (${e.javaClass.simpleName})"
            }
            val jumpName = freshHost?.jumpHost?.takeIf { it.isNotBlank() }
            val freshJump = if (jumpName != null) {
                loadHostForReverify(repo, jumpName).getOrElse { e ->
                    AppLog.w(TAG_ACP, "failed to re-verify jump host '$jumpName' during ACP run", e)
                    return "could not verify jump host '$jumpName' while the sub-agent was running (${e.javaClass.simpleName})"
                }
            } else {
                null
            }
            when {
                freshHost == null ->
                    "saved host '${call.hostName}' was deleted while the sub-agent was running"
                else -> acpSnapshotMismatch(
                    call.snapshot,
                    freshHost,
                    freshJump,
                    current.acpSubagentCommand.trim(),
                )?.let { "$it (changed while the sub-agent was running)" }
            }
        }
    }
}


/**
 * Refusal envelope when the resolved command/cwd/model drifted from the
 * values frozen at approval time; null when execution may proceed. A null
 * frozen cwd/model means a pre-freeze legacy snapshot: log and continue
 * with current defaults.
 */
private fun acpFrozenMismatchEnvelope(
    snapshot: AcpTargetSnapshot,
    command: String,
    cwd: String?,
    model: String?,
    mode: String? = null,
): JsonObject? {
    if (snapshot.command != command) {
        return ToolErrors.envelopeFor(
            error = "acp_target_changed",
            message = "configured ACP command changed since approval; nothing was executed",
            hint = "Re-approve the call against the current configuration.",
        )
    }
    if (snapshot.cwdFrozen != null && snapshot.cwdFrozen != cwd.orEmpty()) {
        return ToolErrors.envelopeFor(
            error = "acp_target_changed",
            message = "resolved ACP cwd changed since approval; nothing was executed",
            hint = "Re-approve the call against the current cwd configuration.",
        )
    }
    if (snapshot.modelFrozen != null && snapshot.modelFrozen != model.orEmpty()) {
        return ToolErrors.envelopeFor(
            error = "acp_target_changed",
            message = "resolved ACP model changed since approval; nothing was executed",
            hint = "Re-approve the call against the current model configuration.",
        )
    }
    if (snapshot.modeFrozen != null && snapshot.modeFrozen != mode.orEmpty()) {
        return ToolErrors.envelopeFor(
            error = "acp_target_changed",
            message = "resolved ACP mode changed since approval; nothing was executed",
            hint = "Re-approve the call against the current mode configuration.",
        )
    }
    if (snapshot.cwdFrozen == null || snapshot.modelFrozen == null) {
        AppLog.w(TAG_ACP, "ACP snapshot lacks cwd_frozen/model_frozen (legacy approval); continuing with current defaults")
    }
    return null
}

/**
 * Load a saved host for mid-run re-verification. A null success means the
 * host was deleted; a failure means the lookup itself could not be done
 * (database or secret-decryption error) and must not be reported as a
 * deletion. Cancellation always propagates.
 */
private suspend fun loadHostForReverify(
    repo: SshHostRepository,
    name: String,
): Result<SshHostEntity?> = try {
    Result.success(repo.getByName(name))
} catch (e: CancellationException) {
    throw e
} catch (e: SQLiteException) {
    Result.failure(e)
} catch (e: IllegalStateException) {
    Result.failure(e)
} catch (e: GeneralSecurityException) {
    Result.failure(e)
} catch (e: IOException) {
    Result.failure(e)
}

/**
 * Resolve the saved host and run [runAcpOnSession] on a cached SSH session.
 *
 * Mirrors the saved-host SFTP path: credentials and jump host resolve through
 * the same helpers, reachability probing picks the network, dial targets are
 * tried in order for connection-class failures, and the session is leased
 * from [sharedSshSessionCache] so consecutive calls reuse the handshake.
 * The ACP exec channel is opened on that leased session; the session itself
 * is returned to the cache afterwards when still healthy.
 */
private suspend fun withAcpHostSession(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    call: AcpCall,
    sessionRef: AtomicReference<Session?>,
    channelRef: AtomicReference<ChannelExec?>,
): JsonObject {
    val host = repo.getByName(call.hostName)
        ?: return ToolErrors.envelopeFor(
            error = "invalid_argument",
            message = "no saved host: ${call.hostName}",
            hint = "Pick an existing saved SSH host in Settings or pass host with a saved host name.",
        )
    val jumpEntity = host.jumpHost?.takeIf { it.isNotBlank() }
        ?.let { runCatching { repo.getByName(it) }.getOrNull() }
    acpSnapshotMismatch(
        call.snapshot,
        host,
        jumpEntity,
        settingsStore.settingsFlow.value.acpSubagentCommand.trim(),
    )?.let { mismatch ->
        return ToolErrors.envelopeFor(
            error = "acp_target_changed",
            message = "$mismatch; nothing was executed",
            hint = "Re-approve the call against the current saved host entry and configuration.",
        )
    }
    val authorizationCheck = acpAuthorizationCheck(repo, settingsStore, call)
    val auth = when (val r = resolveHostAuthDetailed(host, vaultRepository, context)) {
        is HostAuthResolution.Ready -> r.auth
        is HostAuthResolution.Unusable -> return ToolErrors.envelopeFor(
            error = ToolErrors.classifyMessage(r.reason),
            message = r.reason,
        )
    }
    val jumpSpec = when (val jr = resolveJump(host, repo, vaultRepository, context)) {
        is JumpResolution.Ready -> jr.spec
        JumpResolution.NotConfigured -> null
        is JumpResolution.Unusable -> return ToolErrors.envelopeFor(
            error = ToolErrors.classifyMessage(jr.reason),
            message = jr.reason,
        )
    }
    val jumpOutcome = if (jumpSpec != null) {
        val outcome = probeReachability(context, jumpSpec.host, jumpSpec.port)
        if (outcome.winningNetwork == null && outcome.failures.isNotEmpty()) {
            return unreachableEnvelope(jumpSpec.host, jumpSpec.port, outcome)
        }
        outcome
    } else {
        null
    }
    var lastError: Throwable? = null
    var lastErrorHost = host.host
    var lastUnreachable: Triple<String, Int, ProbeOutcome>? = null
    var lastChannelFailure: JsonObject? = null
    val dial = AcpDialContext(context, repo, host, auth, jumpSpec, jumpOutcome, call, sessionRef, channelRef, authorizationCheck)
    for ((dialHost, dialPort) in host.dialTargets()) {
        when (val attempted = tryAcpAddress(dial, dialHost, dialPort)) {
            is AcpAddressOutcome.Done -> return attempted.result
            is AcpAddressOutcome.Abort -> return attempted.envelope
            is AcpAddressOutcome.Next -> {
                attempted.lastError?.let {
                    lastError = it
                    lastErrorHost = dialHost
                }
                attempted.lastUnreachable?.let { lastUnreachable = it }
                attempted.lastEnvelope?.let { lastChannelFailure = it }
            }
        }
    }
    return acpDialFailureEnvelope(
        host = host,
        lastChannelFailure = lastChannelFailure,
        lastError = lastError,
        lastErrorHost = lastErrorHost,
        lastUnreachable = lastUnreachable,
    )
}

/**
 * Failure envelope after every dial target was tried. A channel-open failure
 * (the session looked connected but no exec channel opened) is the most
 * specific signal, so it wins over handshake and reachability failures.
 */
private fun acpDialFailureEnvelope(
    host: SshHostEntity,
    lastChannelFailure: JsonObject?,
    lastError: Throwable?,
    lastErrorHost: String,
    lastUnreachable: Triple<String, Int, ProbeOutcome>?,
): JsonObject {
    lastChannelFailure?.let { return it }
    lastError?.let { e ->
        AppLog.w(TAG_ACP, "ssh handshake failed", e)
        return wrapConnectError(lastErrorHost, e)
    }
    lastUnreachable?.let { (uh, up, outcome) -> return unreachableEnvelope(uh, up, outcome) }
    return ToolErrors.envelopeFor(
        error = "acp_connect_failed",
        message = "SSH connection to ${host.host}:${host.port} failed: no address tried",
        hint = acpErrorHint("acp_connect_failed"),
    )
}

/** One dial target attempt outcome: done, try next address, or abort. */
private sealed interface AcpAddressOutcome {
    data class Done(val result: JsonObject) : AcpAddressOutcome
    data class Next(
        val lastError: Throwable?,
        val lastUnreachable: Triple<String, Int, ProbeOutcome>?,
        /** Channel-open failure envelope; the cached session was invalidated. */
        val lastEnvelope: JsonObject? = null,
    ) : AcpAddressOutcome
    data class Abort(val envelope: JsonObject) : AcpAddressOutcome
}

/** Shared context for dial attempts against one saved host. */
private data class AcpDialContext(
    val context: Context,
    val repo: SshHostRepository,
    val host: SshHostEntity,
    val auth: SshAuth,
    val jumpSpec: JumpSpec?,
    val jumpOutcome: ProbeOutcome?,
    val call: AcpCall,
    val sessionRef: AtomicReference<Session?>,
    val channelRef: AtomicReference<ChannelExec?>,
    val authorizationCheck: suspend () -> String?,
)

/** Try one dial target: probe, lease a cached session, run the conversation. */
private suspend fun tryAcpAddress(
    dial: AcpDialContext,
    dialHost: String,
    dialPort: Int,
): AcpAddressOutcome {
    val outcome = if (dial.jumpOutcome != null) {
        dial.jumpOutcome
    } else {
        val probed = probeReachability(dial.context, dialHost, dialPort)
        if (probed.winningNetwork == null && probed.failures.isNotEmpty()) {
            return AcpAddressOutcome.Next(null, Triple(dialHost, dialPort, probed))
        }
        probed
    }
    val cacheKey = SshSessionKey(
        dialHost,
        dialPort,
        dial.host.user,
        dial.auth.cacheFingerprint(),
        dial.jumpSpec?.cacheKeyPart(),
        sshConfigFingerprint(dial.host.sshOptions, dial.host.host, dial.host.port),
    )
    val leasedOutcome = runCatching {
        sharedSshSessionCache.acquire(cacheKey, outcome.winningLabel) {
            connectSshWithRetry(
                dial.context,
                SshConnectTarget(
                    dialHost, dialPort, dial.host.user, dial.auth,
                    dial.host.sshOptions, dial.host.host, dial.host.port,
                ),
                ACP_CONNECT_TIMEOUT_MS,
                outcome.winningNetwork,
                dial.jumpSpec,
            )
        }
    }
    val leased = leasedOutcome.getOrElse { e ->
        if (e is CancellationException) throw e
        if (!isFallbackEligible(e.message.orEmpty())) {
            AppLog.w(TAG_ACP, "ssh handshake failed", e)
            return AcpAddressOutcome.Abort(wrapConnectError(dialHost, e))
        }
        AppLog.w(TAG_ACP, "ssh handshake failed for $dialHost:$dialPort, trying next address", e)
        return AcpAddressOutcome.Next(e, null)
    }
    val session = leased.session
    dial.sessionRef.set(session)
    // The conversation's blocking channel IO stays on Dispatchers.IO; the
    // suspend authorization check inside it no longer needs runBlocking.
    val blockOutcome = runCatching {
        withContext(Dispatchers.IO) {
            runAcpOnSession(session, dial.host, dial.call, dial.channelRef, dial.authorizationCheck)
        }
    }
    dial.sessionRef.set(null)
    val channelOpenFailed = blockOutcome.getOrNull()?.channelOpenFailed == true
    if (blockOutcome.isFailure || channelOpenFailed || !session.isConnected) {
        sharedSshSessionCache.invalidate(cacheKey, session)
    } else {
        sharedSshSessionCache.release(cacheKey, session)
    }
    val run = blockOutcome.getOrThrow()
    if (run.channelOpenFailed) {
        // The cached session looked connected but the exec channel would not
        // open; nothing ran on the remote yet, so the next address may work.
        AppLog.w(TAG_ACP, "acp exec channel failed on $dialHost:$dialPort, trying next address")
        return AcpAddressOutcome.Next(null, null, run.envelope)
    }
    val result = run.envelope
    runCatching {
        dial.repo.recordConnectionResult(
            dial.host.name,
            ok = true,
            address = me.rerere.workspace.ssh.SshFallbackAddress(dialHost, dialPort)
                .displayAddress(dial.host.port),
        )
    }
    return AcpAddressOutcome.Done(result)
}

/** Failure raised by the protocol runner with the stage that produced it. */
internal class AcpStageException(val stage: String, message: String) : Exception(message)

/**
 * One ACP conversation over an exec channel on an already-leased SSH session:
 * initialize, session/new, optional session/set_model / session/set_mode,
 * session/prompt, then aggregate streamed text until the prompt reply arrives.
 * The protocol plumbing (reader, request/response correlation, session
 * updates, permission requests) is [AgyClientSession], shared with the
 * interactive client page, so both paths speak the same protocol.
 * Closing the session (in [run]'s finally) ends the remote agent process.
 */
private class AcpConversation(
    private val session: Session,
    private val host: SshHostEntity,
    private val call: AcpCall,
    private val channelRef: AtomicReference<ChannelExec?>,
    private val authorizationCheck: suspend () -> String? = { null },
) {
    private var channel: ChannelExec? = null
    private var channelConnected = false
    private var cwd: String? = call.cwd
    private val stderr = BoundedOutputStream(MAX_RETURNED_STDERR)
    private val aggregator = AcpTurnAggregator()
    private var client: AgyClientSession? = null
    private var permissionGrants = 0
    private val permissionGrantSummaries = mutableListOf<String>()
    private val permissionAbort = AtomicReference<AcpStageException?>(null)
    private var deadlineNanos = 0L

    suspend fun run(): AcpRunResult {
        // The deadline covers the working-directory probe as well, and uses a
        // monotonic clock so wall-clock changes cannot extend or cut it.
        deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(call.timeoutSeconds.toLong())
        return try {
            runInterruptible(Dispatchers.IO) { openChannel() }
            AcpRunResult(converse())
        } catch (e: com.jcraft.jsch.JSchException) {
            // Includes opening the exec channel itself: a cached session that
            // only looks connected fails here, before anything ran remotely.
            AcpRunResult(
                failure("connect", e.message ?: "ACP channel failed"),
                channelOpenFailed = !channelConnected,
            )
        } catch (e: AcpStageException) {
            AcpRunResult(failure(e.stage, e.message ?: "ACP protocol error"))
        } catch (e: AgyRemoteException) {
            AcpRunResult(failure("protocol", e.message ?: "ACP protocol error"))
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("acp sub-agent call cancelled")
        } catch (e: java.io.IOException) {
            AcpRunResult(failure("connect", e.message ?: "ACP channel failed"))
        } finally {
            runCatching { client?.close() }
            channelRef.set(null)
            channel?.let { runCatching { it.disconnect() } }
        }
    }

    private fun openChannel() {
        if (cwd == null) cwd = resolveRemoteHome()
        val ch = session.openChannel("exec") as ChannelExec
        this.channel = ch
        channelRef.set(ch)
        ch.setCommand(acpEffectiveCommand(call.command, hostWindowsFlag()))
        ch.setErrStream(stderr)
        val writer = BufferedWriter(OutputStreamWriter(ch.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(ch.inputStream, Charsets.UTF_8))
        ch.connect(ACP_CONNECT_TIMEOUT_MS)
        channelConnected = true
        client = AgyClientSession(
            AgyProcessHandle(
                reader = reader,
                writer = writer,
                exitCodeProvider = { ch.exitStatus.takeIf { it >= 0 } },
                closeAction = { _ -> runCatching { ch.disconnect() } },
                stderr = stderr,
            ),
        )
    }

    /**
     * Resolve the remote login directory on the same session with a short
     * exec probe. The read runs on its own thread with a bounded wait
     * (the smaller of the remaining call deadline and the probe cap);
     * disconnecting the probe channel unblocks a wedged remote shell.
     * No usable path raises a `cwd` stage failure.
     */
    private fun resolveRemoteHome(): String {
        val probe = session.openChannel("exec") as ChannelExec
        channelRef.set(probe)
        try {
            probe.setCommand(acpRemoteHomeCommand(hostWindowsFlag()))
            probe.setErrStream(BoundedOutputStream(MAX_RETURNED_STDERR))
            val input = probe.inputStream
            probe.connect(ACP_CONNECT_TIMEOUT_MS)
            val output = BoundedOutputStream(ACP_HOME_PROBE_MAX_BYTES)
            val readError = AtomicReference<Throwable?>(null)
            val reader = Thread {
                try {
                    val buf = ByteArray(1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                    }
                } catch (e: java.io.IOException) {
                    readError.set(e)
                }
            }
            reader.isDaemon = true
            reader.name = "acp-home-probe"
            reader.start()
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            val waitMs = minOf(ACP_HOME_PROBE_TIMEOUT_MS, remainingMs).coerceAtLeast(1L)
            reader.join(waitMs)
            if (reader.isAlive) {
                runCatching { probe.disconnect() }
                reader.join(1_000L)
                throw AcpStageException(
                    "cwd",
                    "timed out determining the remote home directory for cwd",
                )
            }
            readError.get()?.let { throw it }
            return acpParseRemoteHome(output.snapshot())
                ?: throw AcpStageException(
                    "cwd",
                    "could not determine the remote home directory for cwd",
                )
        } finally {
            channelRef.set(null)
            runCatching { probe.disconnect() }
        }
    }

    /**
     * Whether the remote host is Windows: the saved host platform wins,
     * AUTO falls back to the SSH server banner, unknown stays null so the
     * command runs exactly as configured.
     */
    private fun hostWindowsFlag(): Boolean? =
        when (RemotePlatform.platformFromStored(host.platform)) {
            SshPlatform.WINDOWS -> true
            SshPlatform.LINUX -> false
            SshPlatform.AUTO -> RemotePlatform.isWindowsServer(session.serverVersion)
        }

    /** Run one request bounded by the call deadline. */
    private suspend fun requestBounded(
        agy: AgyClientSession,
        stage: String,
        method: String,
        params: JsonObject,
    ): JsonObject {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        if (remainingMs <= 0L) throw AcpStageException("timeout", "timed out during $stage")
        return agy.requestOrNull(method, params, remainingMs)
            ?: throw AcpStageException("timeout", "timed out during $stage")
    }

    private suspend fun converse(): JsonObject {
        val agy = client ?: throw AcpStageException("connect", "ACP channel is not open")
        // Collect before initialize, but hold events until session/new gives us
        // the authoritative id. A bounded inbox prevents a malformed peer from
        // blocking the JSON-RPC reader or growing memory without limit.
        val eventSessionId = CompletableDeferred<String>()
        val eventInbox = Channel<AgyClientEvent>(capacity = ACP_MAX_BUFFERED_SESSION_EVENTS)
        val droppedEvents = AtomicInteger(0)
        suspend fun processEvent(event: AgyClientEvent, expectedSessionId: String) {
            val params = when (event) {
                is AgyClientEvent.SessionUpdate -> event.params
                is AgyClientEvent.PermissionRequest -> event.params
                is AgyClientEvent.AgentExited -> return
            }
            if (!acpParamsBelongToSession(params, expectedSessionId)) return
            when (event) {
                is AgyClientEvent.SessionUpdate -> aggregator.onSessionUpdate(event.params)
                is AgyClientEvent.PermissionRequest -> handlePermission(agy, event)
                is AgyClientEvent.AgentExited -> Unit
            }
        }
        fun checkEventBacklog() {
            val dropped = droppedEvents.get()
            if (dropped > 0) {
                throw AcpStageException(
                    "protocol",
                    "ACP event backlog exceeded the safe limit; dropped $dropped event(s)",
                )
            }
        }
        val eventScope = CoroutineScope(currentCoroutineContext())
        val eventSourceJob = eventScope.launch(Dispatchers.IO) {
            agy.events.collect { event ->
                if (eventInbox.trySend(event).isFailure) droppedEvents.incrementAndGet()
            }
        }
        val eventProcessorJob = eventScope.launch(Dispatchers.IO) {
            for (event in eventInbox) processEvent(event, eventSessionId.await())
        }
        try {
            withTimeoutOrNull(1_000L) { agy.events.subscriptionCount.first { it > 0 } }
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
            withTimeoutOrNull(remainingMs.coerceAtLeast(1L)) { agy.initializeAndAuthenticate() }
                ?: throw AcpStageException("timeout", "timed out during initialize")

            val sessionCwd = cwd
                ?: throw AcpStageException("cwd", "could not determine the remote home directory for cwd")
            val sessionResult =
                requestBounded(agy, "session/new", "session/new", acpSessionNewParams(sessionCwd))
            val sessionId = sessionResult.optString("sessionId")?.takeIf { it.isNotBlank() }
                ?: throw AcpStageException("session/new", "agent did not return a sessionId")
            agy.activeSessionId = sessionId
            eventSessionId.complete(sessionId)
            checkEventBacklog()
            val effectiveModel = selectModel(agy, sessionId, sessionResult)
            val effectiveMode = selectMode(agy, sessionId, sessionResult)

            val promptResult = awaitPrompt(agy, sessionId)
            checkEventBacklog()
            if (promptResult == null) return failure(
                stage = "timeout",
                message = "ACP sub-agent did not finish within ${call.timeoutSeconds}s",
            )
            permissionAbort.get()?.let { throw it }
            return successResult(effectiveModel, effectiveMode, promptResult)
        } finally {
            eventInbox.close()
            withContext(NonCancellable) {
                eventSourceJob.cancelAndJoin()
                eventProcessorJob.cancelAndJoin()
            }
        }
    }

    /** Auto-grant one permission request under the outer approval, with the cap and revocation checks. */
    private suspend fun handlePermission(agy: AgyClientSession, event: AgyClientEvent.PermissionRequest) {
        authorizationCheck()?.let { revoked ->
            runCatching { agy.replyPermission(event.requestId, null) }
            AppLog.w(TAG_ACP, "acp permission refused: $revoked")
            permissionAbort.compareAndSet(null, AcpStageException("authorization", revoked))
            return
        }
        if (permissionGrants >= ACP_MAX_PERMISSION_GRANTS) {
            runCatching { agy.replyPermission(event.requestId, null) }
            AppLog.w(
                TAG_ACP,
                "acp permission cap ($ACP_MAX_PERMISSION_GRANTS) reached; aborting",
            )
            permissionAbort.compareAndSet(
                null,
                AcpStageException(
                    "permission",
                    "ACP sub-agent exceeded max auto-approved permission " +
                        "requests ($ACP_MAX_PERMISSION_GRANTS)",
                ),
            )
            return
        }
        val optionId = acpAllowOnceOptionId(event.params)
        agy.replyPermission(event.requestId, optionId)
        if (optionId != null) {
            permissionGrants++
            permissionGrantSummaries.add(acpPermissionSummary(event.params, optionId))
            // Log only the count and request kind; the title is remote
            // text and stays in the result envelope summary.
            AppLog.i(
                TAG_ACP,
                "acp permission granted (#$permissionGrants) " +
                    "kind=${acpPermissionKind(event.params) ?: "unknown"}",
            )
        }
    }

    /** Apply the requested model when it differs; returns the effective model id. */
    private suspend fun selectModel(
        agy: AgyClientSession,
        sessionId: String,
        sessionResult: JsonObject,
    ): String? {
        val current = acpCurrentModelId(sessionResult)
        val wanted = call.model ?: return current
        if (wanted == current) return current
        val available = acpAvailableModelIds(sessionResult)
        if (available.isNotEmpty() && wanted !in available) {
            throw AcpStageException(
                "session/set_model",
                "model not offered by the agent: $wanted (available: ${available.joinToString(", ")})",
            )
        }
        requestBounded(agy, "session/set_model", "session/set_model", acpSetModelParams(sessionId, wanted))
        return wanted
    }

    /** Apply the requested ACP mode when it differs; returns the effective mode id. */
    private suspend fun selectMode(
        agy: AgyClientSession,
        sessionId: String,
        sessionResult: JsonObject,
    ): String? {
        val current = acpCurrentModeId(sessionResult)
        val wanted = call.mode ?: return current
        if (wanted == current) return current
        val available = acpAvailableModeIds(sessionResult)
        if (available.isNotEmpty() && wanted !in available) {
            throw AcpStageException(
                "session/set_mode",
                "mode not offered by the agent: $wanted (available: ${available.joinToString(", ")})",
            )
        }
        requestBounded(agy, "session/set_mode", "session/set_mode", acpSetModeParams(sessionId, wanted))
        return wanted
    }

    /** Prompt reply, or null after a timeout that was cancelled and drained. */
    private suspend fun awaitPrompt(agy: AgyClientSession, sessionId: String): JsonObject? {
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
        val result = if (remainingMs <= 0L) {
            null
        } else {
            agy.requestOrNull("session/prompt", acpSessionPromptParams(sessionId, call.task), remainingMs)
        }
        if (result == null) {
            // Ask the agent to stop the turn and give it a short grace
            // period to answer before reporting the timeout with partials.
            runCatching { agy.notify("session/cancel", acpCancelParams(sessionId)) }
            delay(ACP_CANCEL_GRACE_MS)
            return null
        }
        return result
    }

    private fun successResult(
        effectiveModel: String?,
        effectiveMode: String?,
        promptResult: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("success", true)
            put("host", host.name)
            cwd?.let { put("cwd", it) }
            effectiveModel?.let { put("model", it) }
            effectiveMode?.let { put("mode", it) }
            put("stop_reason", promptResult.optString("stopReason") ?: "unknown")
            put("permission_grants", permissionGrants)
            if (permissionGrantSummaries.isNotEmpty()) {
                put(
                    "permission_grant_summaries",
                    JsonArray(permissionGrantSummaries.map { JsonPrimitive(it) }),
                )
            }
            put("text", aggregator.resultText())
            if (aggregator.truncated) put("text_truncated", true)
            val usage = promptResult["usage"]?.jsonObjectOrNull ?: aggregator.usage
            usage?.let { put("usage", it) }
            acpPromptUsageLine(promptResult)?.let { put("usage_line", it) }
            val err = redactAgyRemoteDiagnostic(stderr.snapshot()).trim()
            if (err.isNotEmpty()) put("stderr", err)
        }

    private fun failure(stage: String, message: String): JsonObject = acpFailureEnvelope(
        stage = stage,
        message = message,
        hostName = host.name,
        partialText = aggregator.resultText(),
        permissionGrants = permissionGrants,
        permissionGrantSummaries = permissionGrantSummaries,
    )
}

/** Run one ACP conversation on [session]; see [AcpConversation]. */
private suspend fun runAcpOnSession(
    session: Session,
    host: SshHostEntity,
    call: AcpCall,
    channelRef: AtomicReference<ChannelExec?>,
    authorizationCheck: suspend () -> String? = { null },
): AcpRunResult = AcpConversation(session, host, call, channelRef, authorizationCheck).run()

/**
 * One conversation outcome. [channelOpenFailed] means the exec channel never
 * connected, so nothing ran on the remote and another address may be tried.
 */
private class AcpRunResult(
    val envelope: JsonObject,
    val channelOpenFailed: Boolean = false,
)

/** Error envelope for an ACP failure, with partial text when there is any. */
private fun acpFailureEnvelope(
    stage: String,
    message: String,
    hostName: String,
    partialText: String = "",
    permissionGrants: Int = 0,
    permissionGrantSummaries: List<String> = emptyList(),
): JsonObject {
    val code = acpErrorCode(stage, message)
    return ToolErrors.envelopeFor(
        error = code,
        message = message,
        hint = acpErrorHint(code),
        extra = ToolErrors.extraOf(
            "host" to hostName,
            "stage" to stage,
            "permission_grants" to permissionGrants,
            "permission_grant_summaries" to permissionGrantSummaries
                .takeIf { it.isNotEmpty() }
                ?.let { JsonArray(it.map { summary -> JsonPrimitive(summary) }) },
            "partial_text" to partialText.takeIf { it.isNotEmpty() },
        ),
    )
}


/**
 * Read one line with a hard length cap. Returns null at end of stream.
 * An over-long line is a protocol error, not a reason to buffer unboundedly.
 */
internal fun readLineCapped(
    reader: BufferedReader,
    maxChars: Int = ACP_MAX_LINE_CHARS,
): String? {
    val sb = StringBuilder()
    while (true) {
        val ch = reader.read()
        if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
        if (ch == '\n'.code) return sb.toString().trimEnd('\r')
        sb.append(ch.toChar())
        if (sb.length > maxChars) {
            throw AcpStageException("protocol", "agent sent a line longer than $maxChars chars")
        }
    }
}

/** Terminal mapping for a background ACP run, mirroring subagent status semantics. */
internal data class AcpBackgroundOutcome(
    val status: SubAgentStatus,
    /** The full foreground envelope as JSON text, so no field (text, usage, grants) is lost. */
    val result: String,
    val error: String?,
)

/**
 * Map a finished ACP envelope to the registry terminal state: success is
 * SUCCEEDED, a timeout envelope is TIMED_OUT, anything else FAILED with
 * the envelope message as the run error.
 */
internal fun acpBackgroundOutcome(envelope: JsonObject): AcpBackgroundOutcome {
    val success = (envelope["success"] as? JsonPrimitive)?.content == "true"
    if (success) {
        return AcpBackgroundOutcome(SubAgentStatus.SUCCEEDED, envelope.toString(), null)
    }
    val data = envelope["data"] as? JsonObject
    val code = data?.optString("error")
    val message = envelope.optString("message") ?: code ?: "ACP sub-agent failed"
    val status = if (code == "acp_timeout") SubAgentStatus.TIMED_OUT else SubAgentStatus.FAILED
    return AcpBackgroundOutcome(status, envelope.toString(), message)
}

/**
 * Background dispatch: same pre-flight and approval-frozen destination as
 * the foreground call, then the run is registered in the shared sub-agent
 * registry (kind="acp") and executed on the app scope. Returns the run
 * record immediately; the caller polls acp_subagent_get.
 */
private fun dispatchAcpBackground(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    registry: SubAgentRegistry?,
    appScope: CoroutineScope?,
    callerContext: ToolInvocationContext,
    params: JsonObject,
): JsonObject {
    if (registry == null || appScope == null) {
        return ToolErrors.envelopeFor(
            error = "acp_background_unavailable",
            message = "background ACP dispatch is not available in this context; nothing was executed",
            hint = "Re-call without run_in_background to run in the foreground.",
        )
    }
    val call = when (val validation = validateAcpCall(settingsStore, params)) {
        is AcpValidation.Refused -> return validation.envelope
        is AcpValidation.Ready -> validation.call
    }
    if (registry.globalActiveCount() >= SubAgentDefaults.GLOBAL_CONCURRENCY_CAP) {
        return ToolErrors.envelopeFor(
            error = "global_cap_reached",
            message = "max ${SubAgentDefaults.GLOBAL_CONCURRENCY_CAP} concurrent sub-agents " +
                "(in-app and ACP combined) across all assistants; nothing was dispatched",
            hint = "Wait for a running sub-agent to finish, or cancel one, then retry.",
        )
    }
    val label = params.optString("label")?.trim()?.takeIf { it.isNotEmpty() }
        ?.take(SubAgentDefaults.MAX_LABEL_LENGTH)
        ?: call.task.take(SubAgentDefaults.MAX_LABEL_LENGTH)
    val run = SubAgentRun(
        id = kotlin.uuid.Uuid.random().toString(),
        parentChatId = callerContext.callerConversationId,
        parentAssistantId = callerContext.callerAssistantId.orEmpty(),
        label = label,
        task = call.task,
        modelId = call.model,
        tools = null,
        runInBackground = true,
        timeoutSeconds = call.timeoutSeconds,
        // One prompt turn; trip_count mirrors the sub-agent record shape.
        maxTrips = 1,
        status = SubAgentStatus.PENDING,
        startedAtMs = System.currentTimeMillis(),
        kind = "acp",
        hostName = call.hostName,
    )
    registry.addPending(run)
    val job = appScope.launch(Dispatchers.IO) {
        runAcpBackgroundJob(context, repo, vaultRepository, settingsStore, registry, run.id, call)
    }
    registry.setJob(run.id, job)
    val current = registry.get(run.id) ?: run
    return JsonObject(encodeRun(current) + ("poll_with" to JsonPrimitive("acp_subagent_get")))
}

/** Background job body: RUNNING, then exactly one terminal transition. */
private suspend fun runAcpBackgroundJob(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    registry: SubAgentRegistry,
    runId: String,
    call: AcpCall,
) {
    registry.update(runId) { existing ->
        if (existing.status == SubAgentStatus.PENDING) {
            existing.copy(status = SubAgentStatus.RUNNING, tripCount = 1)
        } else {
            existing
        }
    }
    try {
        // runCatching keeps every failure on the terminal-state path below
        // (a background run must never stay RUNNING because its job threw);
        // cancellation is rethrown after marking, never swallowed.
        val result = runCatching {
            executeAcpCall(context, repo, vaultRepository, settingsStore, call)
        }
        val failure = result.exceptionOrNull()
        if (failure is CancellationException) {
            registry.update(runId) { existing ->
                if (existing.status == SubAgentStatus.RUNNING || existing.status == SubAgentStatus.PENDING) {
                    existing.copy(
                        status = SubAgentStatus.CANCELLED,
                        finishedAtMs = System.currentTimeMillis(),
                    )
                } else {
                    existing
                }
            }
            throw failure
        }
        if (failure != null) {
            AppLog.w(TAG_ACP, "background ACP run $runId failed", failure)
            registry.update(runId) { existing ->
                if (existing.status == SubAgentStatus.CANCELLED) {
                    existing
                } else {
                    existing.copy(
                        status = SubAgentStatus.FAILED,
                        error = failure.message ?: failure::class.simpleName ?: "ACP sub-agent failed",
                        finishedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            return
        }
        val outcome = acpBackgroundOutcome(result.getOrThrow())
        registry.update(runId) { existing ->
            // A cancel that landed first owns the terminal state.
            if (existing.status == SubAgentStatus.CANCELLED) {
                existing
            } else {
                existing.copy(
                    status = outcome.status,
                    result = outcome.result,
                    error = outcome.error,
                    finishedAtMs = System.currentTimeMillis(),
                )
            }
        }
    } finally {
        registry.clearJob(runId)
    }
}

private fun acpRunOrNull(registry: SubAgentRegistry, id: String): SubAgentRun? =
    registry.get(id)?.takeIf { it.kind == "acp" }

fun acpSubagentListTool(registry: SubAgentRegistry): Tool = Tool(
    name = "acp_subagent_list",
    description = "List background ACP sub-agent runs (dispatched with acp_subagent " +
        "run_in_background=true). Set active_only=true to omit terminal runs. " +
        "Read-only. Example: acp_subagent_list(active_only=true).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("active_only", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Default false (all ACP runs). True: only pending/running runs, omit terminal ones.")
                })
            },
            required = emptyList(),
        )
    },
    execute = { args ->
        val activeOnly = args.jsonObjectOrNull?.optBoolean("active_only") ?: false
        val list = registry.list(activeOnly).filter { it.kind == "acp" }
        val arr = buildJsonArray {
            list.forEach { run ->
                addJsonObject {
                    put("id", run.id)
                    put("kind", run.kind)
                    run.hostName?.let { put("host", it) }
                    put("label", run.label)
                    put("status", run.status.name)
                    run.modelId?.let { put("model_id", it) }
                    put("started_at_ms", run.startedAtMs)
                    put("trip_count", run.tripCount)
                }
            }
        }
        listOf(UIMessagePart.Text(buildJsonObject { put("runs", arr) }.toString()))
    },
)

fun acpSubagentGetTool(registry: SubAgentRegistry): Tool = Tool(
    name = "acp_subagent_get",
    description = "Fetch one background ACP sub-agent run by id: status " +
        "(PENDING/RUNNING/SUCCEEDED/FAILED/TIMED_OUT/CANCELLED), host, label, " +
        "and on completion result (the same JSON envelope a foreground " +
        "acp_subagent call returns, as text) plus error when it failed. " +
        "Read-only. Example: acp_subagent_get(id=<run id from dispatch>).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Run id returned by a background acp_subagent dispatch or listed by acp_subagent_list.")
                })
            },
            required = listOf("id"),
        )
    },
    execute = { args ->
        val id = args.jsonObjectOrNull?.optString("id")
            ?: return@Tool ToolErrors.partsFor("invalid_id", "id is required")
        val run = acpRunOrNull(registry, id)
            ?: return@Tool ToolErrors.partsFor("unknown_id", "no ACP sub-agent run with id $id")
        listOf(UIMessagePart.Text(encodeRun(run).toString()))
    },
)

fun acpSubagentCancelTool(registry: SubAgentRegistry): Tool = Tool(
    name = "acp_subagent_cancel",
    description = "Cancel a running background ACP sub-agent by id. The run is " +
        "marked CANCELLED and its SSH channel is closed, ending the remote " +
        "agent process. Safe to call on already-terminal runs (returns " +
        "ok=false, nothing changes). No approval required, mirroring " +
        "subagent_cancel. Example: acp_subagent_cancel(id=<run id>).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("id", buildJsonObject {
                    put("type", "string")
                    put("description", "Run id returned by a background acp_subagent dispatch or listed by acp_subagent_list.")
                })
            },
            required = listOf("id"),
        )
    },
    execute = { args ->
        val id = args.jsonObjectOrNull?.optString("id")
            ?: return@Tool ToolErrors.partsFor("invalid_id", "id is required")
        val cancelled = acpRunOrNull(registry, id) != null && registry.requestCancel(id)
        if (cancelled) {
            registry.update(id) {
                it.copy(status = SubAgentStatus.CANCELLED, finishedAtMs = System.currentTimeMillis())
            }
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("ok", cancelled)
            put("id", id)
        }.toString()))
    },
)
