package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.Session
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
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
            "for every call and shows the destination host and task.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("task", buildJsonObject { put("type", "string"); put("description", "Task for the sub-agent, stated self-contained with the expected result") })
                put("host", buildJsonObject { put("type", "string"); put("description", "Saved SSH host name; omit to use the configured default host") })
                put("cwd", buildJsonObject { put("type", "string"); put("description", "Remote working directory for the sub-agent session; omit to use the configured default") })
                put("model", buildJsonObject { put("type", "string"); put("description", "Model id offered by the sub-agent; omit to use the configured default or the agent default") })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout in seconds (default 600, max 1800)") })
            },
            required = listOf("task"),
        )
    },
    needsApproval = { true },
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
    val cwd: String,
    val model: String?,
    val timeoutSeconds: Int,
)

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
        ?: "."
    val model = params.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        ?: settings.acpSubagentModel.trim().takeIf { it.isNotEmpty() }
    val timeoutSeconds = (params.optInt("timeout_seconds") ?: ACP_DEFAULT_TIMEOUT_SECONDS)
        .coerceIn(10, ACP_MAX_TIMEOUT_SECONDS)
    val call = AcpCall(task, hostName, command, cwd, model, timeoutSeconds)

    val sessionRef = AtomicReference<Session?>(null)
    val channelRef = AtomicReference<ChannelExec?>(null)
    return try {
        // Backstop deadline beyond the protocol deadline: the protocol runner
        // enforces the task timeout itself (with session/cancel and partial
        // text); this only fires if something below wedges.
        withTimeoutOrNull(timeoutSeconds * 1000L + 60_000L) {
            withAcpHostSession(context, repo, vaultRepository, call, sessionRef, channelRef)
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
    val dial = AcpDialContext(context, repo, host, auth, jumpSpec, jumpOutcome, call, sessionRef, channelRef)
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
            }
        }
    }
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
    )
    val leasedOutcome = runCatching {
        sharedSshSessionCache.acquire(cacheKey, outcome.winningLabel) {
            connectSshWithRetry(
                dial.context,
                dialHost,
                dialPort,
                dial.host.user,
                dial.auth,
                ACP_CONNECT_TIMEOUT_MS,
                outcome.winningNetwork,
                dial.jumpSpec,
                dial.host.sshOptions,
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
    val blockOutcome = runCatching {
        runInterruptible(Dispatchers.IO) {
            runAcpOnSession(session, dial.host, dial.call, dial.channelRef)
        }
    }
    dial.sessionRef.set(null)
    if (blockOutcome.isFailure || !session.isConnected) {
        sharedSshSessionCache.invalidate(cacheKey, session)
    } else {
        sharedSshSessionCache.release(cacheKey)
    }
    val result = blockOutcome.getOrThrow()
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
private class AcpStageException(val stage: String, message: String) : Exception(message)

/**
 * One ACP conversation over an exec channel on an already-leased SSH session:
 * initialize, session/new, optional session/set_model, session/prompt, then
 * aggregate streamed text until the prompt reply arrives. Blocking; call on IO.
 * Closing the channel (in [run]'s finally) ends the remote agent process.
 */
private class AcpConversation(
    private val session: Session,
    private val host: SshHostEntity,
    private val call: AcpCall,
    private val channelRef: AtomicReference<ChannelExec?>,
) {
    private val channel = session.openChannel("exec") as ChannelExec
    private val stderr = BoundedOutputStream(MAX_RETURNED_STDERR)
    private val aggregator = AcpTurnAggregator()
    private val lines = LinkedBlockingQueue<String>()
    private var permissionGrants = 0
    private var writer: BufferedWriter? = null
    private var deadlineMs = 0L

    fun run(): JsonObject {
        channelRef.set(channel)
        return try {
            openChannel()
            converse()
        } catch (e: AcpStageException) {
            failure(e.stage, e.message ?: "ACP protocol error")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("acp sub-agent call cancelled")
        } catch (e: java.io.IOException) {
            failure("connect", e.message ?: "ACP channel failed")
        } catch (e: com.jcraft.jsch.JSchException) {
            failure("connect", e.message ?: "ACP channel failed")
        } finally {
            channelRef.set(null)
            runCatching { channel.disconnect() }
        }
    }

    private fun openChannel() {
        channel.setCommand(acpEffectiveCommand(call.command, hostWindowsFlag()))
        channel.setErrStream(stderr)
        writer = BufferedWriter(OutputStreamWriter(channel.outputStream, Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(channel.inputStream, Charsets.UTF_8))
        channel.connect(ACP_CONNECT_TIMEOUT_MS)
        // Reader thread: protocol lines into a queue so the wait loop can
        // enforce the deadline and answer agent requests as they arrive.
        val readerThread = Thread { readLines(reader) }
        readerThread.isDaemon = true
        readerThread.name = "acp-reader"
        readerThread.start()
        deadlineMs = System.currentTimeMillis() + call.timeoutSeconds * 1000L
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
            while (true) {
                val line = readLineCapped(reader) ?: break
                lines.put(line)
            }
        } catch (e: java.io.IOException) {
            AppLog.w(TAG_ACP, "acp reader stopped: ${e.message}")
        } catch (e: AcpStageException) {
            AppLog.w(TAG_ACP, "acp reader stopped: ${e.message}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            AppLog.w(TAG_ACP, "acp reader interrupted")
        } finally {
            lines.put(EOF_MARKER)
        }
    }

    private fun converse(): JsonObject {
        send(acpRequestLine(1, "initialize", acpInitializeParams("rikkahub-agents", "1")))
        awaitResult(1, "initialize")

        send(acpRequestLine(2, "session/new", acpSessionNewParams(call.cwd)))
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
    private fun selectModel(sessionId: String, sessionResult: JsonObject): String? {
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
    private fun awaitPrompt(sessionId: String): JsonObject? {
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
            put("cwd", call.cwd)
            effectiveModel?.let { put("model", it) }
            put("stop_reason", promptResult.optString("stopReason") ?: "unknown")
            put("permission_grants", permissionGrants)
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
    )

    private fun send(line: String) {
        val out = writer ?: throw AcpStageException("connect", "ACP channel is not open")
        out.write(line)
        out.write("\n")
        out.flush()
    }

    /**
     * Wait for the reply to [expectedId], handling notifications and agent
     * requests in between. Returns the result object.
     */
    private fun awaitResult(expectedId: Int, stage: String): JsonObject {
        while (true) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0) throw AcpStageException("timeout", "timed out during $stage")
            val line = lines.poll(remaining, TimeUnit.MILLISECONDS)
                ?: throw AcpStageException("timeout", "timed out during $stage")
            if (line === EOF_MARKER) throw exitedEarly(stage)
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
    private fun handleIncoming(incoming: AcpIncoming, expectedId: Int): JsonObject? =
        when (incoming) {
            is AcpIncoming.Response -> handleResponse(incoming, expectedId)
            is AcpIncoming.ClientRequest -> {
                val (reply, granted) = acpClientRequestReply(incoming)
                if (granted) permissionGrants++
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
        val until = System.currentTimeMillis() + ACP_CANCEL_GRACE_MS
        while (System.currentTimeMillis() < until) {
            val line = lines.poll(200, TimeUnit.MILLISECONDS) ?: continue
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
private fun runAcpOnSession(
    session: Session,
    host: SshHostEntity,
    call: AcpCall,
    channelRef: AtomicReference<ChannelExec?>,
): JsonObject = AcpConversation(session, host, call, channelRef).run()

/** Error envelope for an ACP failure, with partial text when there is any. */
private fun acpFailureEnvelope(
    stage: String,
    message: String,
    hostName: String,
    partialText: String = "",
    permissionGrants: Int = 0,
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
            "partial_text" to partialText.takeIf { it.isNotEmpty() },
        ),
    )
}

private const val EOF_MARKER = "\u0000acp-eof"

/**
 * Read one line with a hard length cap. Returns null at end of stream.
 * An over-long line is a protocol error, not a reason to buffer unboundedly.
 */
private fun readLineCapped(reader: BufferedReader): String? {
    val sb = StringBuilder()
    while (true) {
        val ch = reader.read()
        if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
        if (ch == '\n'.code) return sb.toString().trimEnd('\r')
        sb.append(ch.toChar())
        if (sb.length > ACP_MAX_LINE_CHARS) {
            throw AcpStageException("protocol", "agent sent a line longer than $ACP_MAX_LINE_CHARS chars")
        }
    }
}
