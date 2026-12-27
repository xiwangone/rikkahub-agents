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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository

private const val TAG_ACP = "AcpSubagentTool"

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
): Tool = Tool(
    name = ACP_SUBAGENT_TOOL_NAME,
    description =
        "Delegate one task to an ACP sub-agent running on a saved SSH host and return its " +
            "final text. The sub-agent works in the given remote working directory with its " +
            "own tools; this call blocks until it finishes or times out. Use it for " +
            "self-contained coding or investigation tasks on that host. Approval is required " +
            "for every call and shows the destination endpoint, remote command and task.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task", buildJsonObject { put("type", "string"); put("description", "Task for the sub-agent, stated self-contained with the expected result") })
                put("host", buildJsonObject { put("type", "string"); put("description", "Saved SSH host name; omit to use the configured default host") })
                put("cwd", buildJsonObject { put("type", "string"); put("description", "Absolute remote working directory for the sub-agent session; omit to use the configured default or the remote login directory") })
                put("model", buildJsonObject { put("type", "string"); put("description", "Model id offered by the sub-agent; omit to use the configured default or the agent default") })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout in seconds (default 600, max 1800)") })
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
        listOf(UIMessagePart.Text(runAcpSubagent(context, repo, vaultRepository, settingsStore, params).toString()))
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
)

/** Marker approval preparation stamps next to the frozen snapshot fields. */
internal const val ACP_APPROVAL_PREPARED_FIELD = "approval_prepared"

/** Snapshot fields only approval preparation may author. */
internal val ACP_SNAPSHOT_FIELDS = listOf(
    "host_id", "host_endpoint", "command", "target_fingerprint",
    "cwd_frozen", "model_frozen", ACP_APPROVAL_PREPARED_FIELD,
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
    return AcpTargetSnapshot(hostId, endpoint, command, fingerprint, cwdFrozen, modelFrozen)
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
    frozen["cwd_frozen"] = JsonPrimitive(cwd.orEmpty())
    frozen["model_frozen"] = JsonPrimitive(model.orEmpty())
    frozen[ACP_APPROVAL_PREPARED_FIELD] = JsonPrimitive(true)
    return ToolApprovalPreparation.Prepared(JsonObject(frozen))
}

private suspend fun runAcpSubagent(
    context: Context,
    repo: SshHostRepository,
    vaultRepository: CredentialVaultRepository,
    settingsStore: SettingsStore,
    params: JsonObject,
): JsonObject {
    val settings = settingsStore.settingsFlow.value
    if (!settings.acpSubagentEnabled) {
        return ToolErrors.envelopeFor(
            error = "acp_not_enabled",
            message = "ACP sub-agent is not enabled",
            hint = "Enable it in Settings after choosing a saved SSH host and command.",
        )
    }
    val task = params.optString("task")?.trim().orEmpty()
    if (task.isEmpty()) {
        return ToolErrors.envelopeFor(
            error = "invalid_argument",
            message = "task is required",
            hint = "Pass a self-contained task description.",
        )
    }
    val hostName = params.optString("host")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentHostName.trim()
    val command = settings.acpSubagentCommand.trim()
    if (!acpConfigComplete(hostName, command)) {
        return ToolErrors.envelopeFor(
            error = "acp_not_configured",
            message = "ACP sub-agent is not configured (saved host and command are required)",
            hint = "Choose a saved SSH host and set the agent command in Settings, then retry.",
        )
    }
    val cwd = params.optString("cwd")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentCwd.trim().takeIf { it.isNotEmpty() }
    // The session working directory must be absolute: a relative value is
    // rejected here, an omitted one resolves to the remote login directory.
    if (cwd != null && !acpCwdIsAbsolute(cwd)) {
        return ToolErrors.envelopeFor(
            error = "invalid_argument",
            message = "cwd must be an absolute remote path: $cwd",
            hint = "Pass an absolute path (for example /home/user/project), " +
                "or omit cwd to use the remote login directory.",
        )
    }
    val model = params.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentModel.trim().takeIf { it.isNotEmpty() }
    val timeoutSeconds = (params.optInt("timeout_seconds") ?: ACP_DEFAULT_TIMEOUT_SECONDS)
        .coerceIn(10, ACP_MAX_TIMEOUT_SECONDS)
    // Execution only runs against the destination frozen at approval
    // time. A call that never went through approval preparation has no
    // approved destination to bind to and is refused, not resolved
    // against whatever the configuration points at now.
    val snapshot = acpSnapshotFromParams(params)
        ?: return ToolErrors.envelopeFor(
            error = "acp_approval_snapshot_missing",
            message = "ACP sub-agent call has no approved destination snapshot; nothing was executed",
            hint = "Approve the call in the app so the destination host and command are shown and frozen first.",
        )
    acpFrozenMismatchEnvelope(snapshot, command, cwd, model)?.let { return it }
    val call = AcpCall(task, hostName, command, cwd, model, timeoutSeconds, snapshot)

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
 * initialize, session/new, optional session/set_model, session/prompt, then
 * aggregate streamed text until the prompt reply arrives. Blocking channel
 * IO runs on Dispatchers.IO; call from any dispatcher.
 * Closing the channel (in [run]'s finally) ends the remote agent process.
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
    private val lines = LinkedBlockingQueue<String>(ACP_MAX_QUEUED_LINES)
    private val readerError = AtomicReference<AcpStageException?>(null)
    private var readerThread: Thread? = null
    private var permissionGrants = 0
    private val permissionGrantSummaries = mutableListOf<String>()
    private var writer: BufferedWriter? = null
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
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("acp sub-agent call cancelled")
        } catch (e: java.io.IOException) {
            AcpRunResult(failure("connect", e.message ?: "ACP channel failed"))
        } finally {
            readerThread?.interrupt()
            channelRef.set(null)
            channel?.let { runCatching { it.disconnect() } }
        }
    }

    private fun openChannel() {
        if (cwd == null) cwd = resolveRemoteHome()
        val channel = session.openChannel("exec") as ChannelExec
        this.channel = channel
        channelRef.set(channel)
        channel.setCommand(acpEffectiveCommand(call.command, hostWindowsFlag()))
        channel.setErrStream(stderr)
        writer = BufferedWriter(OutputStreamWriter(channel.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(channel.inputStream, Charsets.UTF_8))
        channel.connect(ACP_CONNECT_TIMEOUT_MS)
        channelConnected = true
        // Reader thread: protocol lines into a bounded queue so the wait loop
        // can enforce the deadline and answer agent requests as they arrive.
        val thread = Thread { readLines(reader) }
        thread.isDaemon = true
        thread.name = "acp-reader"
        readerThread = thread
        thread.start()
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

    private fun readLines(reader: BufferedReader) {
        try {
            while (!Thread.currentThread().isInterrupted) {
                val line = readLineCapped(reader) ?: break
                lines.put(line)
            }
        } catch (e: java.io.IOException) {
            AppLog.w(TAG_ACP, "acp reader stopped: ${e.message}")
        } catch (e: AcpStageException) {
            // Keep the real cause (for example an over-long line) so the wait
            // loop reports it instead of a generic early-exit error.
            readerError.compareAndSet(null, e)
            AppLog.w(TAG_ACP, "acp reader stopped: ${e.message}")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            AppLog.w(TAG_ACP, "acp reader interrupted")
        } finally {
            if (!lines.offer(EOF_MARKER) && !Thread.currentThread().isInterrupted) {
                try {
                    lines.put(EOF_MARKER)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    private suspend fun converse(): JsonObject {
        send(acpRequestLine(1, "initialize", acpInitializeParams("rikkahub-agents", "1")))
        awaitResult(1, "initialize")

        val sessionCwd = cwd
            ?: throw AcpStageException("cwd", "could not determine the remote home directory for cwd")
        send(acpRequestLine(2, "session/new", acpSessionNewParams(sessionCwd)))
        val sessionResult = awaitResult(2, "session/new")
        val sessionId = sessionResult.optString("sessionId")?.takeIf { it.isNotBlank() }
            ?: throw AcpStageException("session/new", "agent did not return a sessionId")
        val effectiveModel = selectModel(sessionId, sessionResult)

        send(acpRequestLine(4, "session/prompt", acpSessionPromptParams(sessionId, call.task)))
        val promptResult = awaitPrompt(sessionId) ?: return failure(
            stage = "timeout",
            message = "ACP sub-agent did not finish within ${call.timeoutSeconds}s",
        )
        return successResult(effectiveModel, promptResult)
    }

    /** Apply the requested model when it differs; returns the effective model id. */
    private suspend fun selectModel(sessionId: String, sessionResult: JsonObject): String? {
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
        send(acpRequestLine(3, "session/set_model", acpSetModelParams(sessionId, wanted)))
        awaitResult(3, "session/set_model")
        return wanted
    }

    /** Prompt reply, or null after a timeout that was cancelled and drained. */
    private suspend fun awaitPrompt(sessionId: String): JsonObject? {
        return try {
            awaitResult(4, "session/prompt")
        } catch (e: AcpStageException) {
            if (e.stage != "timeout") throw e
            // Ask the agent to stop the turn and give it a short grace
            // period to answer before reporting the timeout with partials.
            runCatching { send(acpNotificationLine("session/cancel", acpCancelParams(sessionId))) }
            drainAfterCancel()
            null
        }
    }

    private fun successResult(effectiveModel: String?, promptResult: JsonObject): JsonObject =
        buildJsonObject {
            put("success", true)
            put("host", host.name)
            cwd?.let { put("cwd", it) }
            effectiveModel?.let { put("model", it) }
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
            val err = stderr.snapshot().trim()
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

    private suspend fun send(line: String) {
        val out = writer ?: throw AcpStageException("connect", "ACP channel is not open")
        // Interruptible so cancellation can break a write wedged on a remote
        // process that stopped reading, instead of parking the IO thread.
        runInterruptible(Dispatchers.IO) {
            out.write(line)
            out.write("\n")
            out.flush()
        }
    }

    /**
     * Wait for the reply to [expectedId], handling notifications and agent
     * requests in between. Returns the result object.
     */
    private suspend fun awaitResult(expectedId: Int, stage: String): JsonObject {
        while (true) {
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) throw AcpStageException("timeout", "timed out during $stage")
            val line = runInterruptible(Dispatchers.IO) {
                lines.poll(remainingNanos, TimeUnit.NANOSECONDS)
            }
                ?: throw AcpStageException("timeout", "timed out during $stage")
            if (line === EOF_MARKER) {
                readerError.get()?.let { throw it }
                throw exitedEarly(stage)
            }
            val result = handleIncoming(acpDecodeLine(line), expectedId)
            if (result != null) return result
        }
    }

    private fun exitedEarly(stage: String): AcpStageException {
        val err = stderr.snapshot().trim()
        return AcpStageException(
            stage,
            "agent process exited during $stage" + if (err.isNotEmpty()) ": $err" else "",
        )
    }

    /** Handle one incoming message; non-null only for the awaited reply. */
    private suspend fun handleIncoming(incoming: AcpIncoming, expectedId: Int): JsonObject? =
        when (incoming) {
            is AcpIncoming.Response -> handleResponse(incoming, expectedId)
            is AcpIncoming.ClientRequest -> {
                val isPermission = incoming.method == "session/request_permission"
                if (isPermission) {
                    authorizationCheck()?.let { revoked ->
                        val (cancelReply, _) = acpClientRequestReply(
                            incoming,
                            allowPermissionGrant = false,
                        )
                        runCatching { send(cancelReply) }
                        AppLog.w(TAG_ACP, "acp permission refused: $revoked")
                        throw AcpStageException("authorization", revoked)
                    }
                }
                if (isPermission && permissionGrants >= ACP_MAX_PERMISSION_GRANTS) {
                    val (cancelReply, _) = acpClientRequestReply(
                        incoming,
                        allowPermissionGrant = false,
                    )
                    runCatching { send(cancelReply) }
                    AppLog.w(
                        TAG_ACP,
                        "acp permission cap ($ACP_MAX_PERMISSION_GRANTS) reached; aborting",
                    )
                    throw AcpStageException(
                        "permission",
                        "ACP sub-agent exceeded max auto-approved permission " +
                            "requests ($ACP_MAX_PERMISSION_GRANTS)",
                    )
                }
                val (reply, granted) = acpClientRequestReply(incoming)
                if (granted) {
                    permissionGrants++
                    permissionGrantSummaries.add(
                        acpPermissionSummary(
                            incoming.params,
                            acpAllowOnceOptionId(incoming.params),
                        ),
                    )
                    // Log only the count and request kind; the title is remote
                    // text and stays in the result envelope summary.
                    AppLog.i(
                        TAG_ACP,
                        "acp permission granted (#$permissionGrants) " +
                            "kind=${acpPermissionKind(incoming.params) ?: "unknown"}",
                    )
                }
                send(reply)
                null
            }
            is AcpIncoming.Notification -> {
                if (incoming.method == "session/update") {
                    aggregator.onSessionUpdate(incoming.params)
                }
                null
            }
            is AcpIncoming.Garbage -> {
                if (incoming.line.isNotEmpty()) {
                    AppLog.w(TAG_ACP, "non-protocol line from agent: ${incoming.line.take(200)}")
                }
                null
            }
        }

    private fun handleResponse(response: AcpIncoming.Response, expectedId: Int): JsonObject? {
        if (response.id != expectedId) {
            AppLog.w(TAG_ACP, "ignoring reply for unknown id ${response.id}")
            return null
        }
        response.error?.let { throw AcpStageException("protocol", it.describe()) }
        return response.result ?: JsonObject(emptyMap())
    }

    /** After session/cancel, collect any late chunks for a short grace period. */
    private fun drainAfterCancel() {
        val untilNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ACP_CANCEL_GRACE_MS)
        while (true) {
            val remainingNanos = untilNanos - System.nanoTime()
            if (remainingNanos <= 0L) return
            val waitNanos = minOf(TimeUnit.MILLISECONDS.toNanos(200L), remainingNanos)
            val line = lines.poll(waitNanos, TimeUnit.NANOSECONDS) ?: continue
            if (line === EOF_MARKER) return
            val incoming = acpDecodeLine(line)
            if (incoming is AcpIncoming.Notification && incoming.method == "session/update") {
                aggregator.onSessionUpdate(incoming.params)
            }
            if (incoming is AcpIncoming.Response) return
        }
    }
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

private const val EOF_MARKER = "\u0000acp-eof"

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
