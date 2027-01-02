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
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.ai.tools.redactCredentialFileText

private const val TAG_AGY = "AgyRemoteClient"
private const val AGY_CONNECT_TIMEOUT_MS = 30_000
private const val AGY_EXEC_MAX_BYTES = 64 * 1024

/** Redact remote diagnostics before they enter UI, tool output, or logs. */
internal fun redactAgyRemoteDiagnostic(text: String): String =
    redactCredentialFileText(text.take(AGY_EXEC_MAX_BYTES)).take(AGY_EXEC_MAX_BYTES)

private fun sanitizedAgyCause(cause: Throwable?): Throwable? = cause?.let { source ->
    Exception(redactAgyRemoteDiagnostic(source.message ?: source.javaClass.simpleName)).also {
        it.stackTrace = source.stackTrace
    }
}

/** Failure with a user-presentable message; never carries credential material. */
internal class AgyRemoteException(message: String, cause: Throwable? = null) :
    Exception(redactAgyRemoteDiagnostic(message), sanitizedAgyCause(cause))

/** Result of one short remote command. */
internal data class AgyExecResult(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
)

/** Sign-in state of the agent on one host, measured live, never cached. */
internal sealed interface AgyBindState {
    data object Unknown : AgyBindState
    data object Checking : AgyBindState
    data class NotInstalled(val detail: String) : AgyBindState
    data class SignedOut(val version: String?) : AgyBindState
    data class SignedIn(val version: String?, val maskedEmail: String?) : AgyBindState
    data class Failed(val message: String) : AgyBindState
}

/**
 * One live agent process over any channel: SSH exec channel, local sandbox
 * process, or LAN bridge socket. The binding and client logic above this
 * seam is identical for every channel.
 */
internal class AgyProcessHandle(
    val reader: BufferedReader,
    val writer: BufferedWriter,
    private val exitCodeProvider: () -> Int?,
    private val closeAction: (healthy: Boolean) -> Unit,
    val stderr: BoundedOutputStream = BoundedOutputStream(AGY_EXEC_MAX_BYTES),
) {
    fun exitCode(): Int? = exitCodeProvider()
    fun close(healthy: Boolean) = closeAction(healthy)
}

/** Channel seam: probe, sign-in and ACP session over one transport. */
internal interface AgyChannel {
    suspend fun probeBindState(): AgyBindState
    suspend fun startLogin(): AgyLoginHandle

    /** Older CLI builds without `acp --login`: plain no-browser sign-in. */
    suspend fun startLoginFallback(): AgyLoginHandle = startLogin()
    suspend fun openClientSession(command: String): AgyClientSession

    /**
     * Open a client session with the app's MCP endpoint reachable from the
     * agent at 127.0.0.1:[mcpLocalPort] on the agent side (SSH reverse
     * forwarding, or the same loopback for the sandbox). The reachable
     * port is exposed as [AgyClientSession.mcpRemotePort]; null when the
     * channel cannot carry it.
     */
    suspend fun openClientSession(command: String, mcpLocalPort: Int?): AgyClientSession =
        openClientSession(command)

    suspend fun remoteHome(): String

    /** Quota buckets from the agent's own usage command; empty when none. */
    suspend fun usageBuckets(): List<AgyUsageBucket>
}

/** Shared short-command probe over a process opener. */
internal suspend fun agyProbeWithOpener(
    open: suspend (String) -> AgyProcessHandle,
    windows: Boolean?,
): AgyBindState {
    val version = agyExecShort(open, agyRemoteCommand("--version", windows))
    if (agyLooksNotInstalled(version.stdout + version.stderr, version.exitCode)) {
        return AgyBindState.NotInstalled(
            (version.stderr.ifBlank { version.stdout }).trim().take(300),
        )
    }
    val versionText = version.stdout.lineSequence().firstOrNull { it.isNotBlank() }
        ?.trim()?.take(80)
    val status = agyExecShort(open, agyRemoteCommand("login --status", windows))
    return if (status.exitCode == 0) {
        AgyBindState.SignedIn(
            version = versionText,
            maskedEmail = agyParseSignedInEmail(status.stdout)?.let { agyMaskEmail(it) },
        )
    } else {
        AgyBindState.SignedOut(versionText)
    }
}

/** Quota buckets through a process opener; throws with the agent output. */
internal suspend fun agyUsageWithOpener(
    open: suspend (String) -> AgyProcessHandle,
): List<AgyUsageBucket> {
    val result = agyExecShort(open, agyRemoteCommand("usage --json", windows = false))
    if (result.exitCode != 0) {
        throw AgyRemoteException(
            (result.stderr.ifBlank { result.stdout }).trim().take(300)
                .ifBlank { "usage query failed" },
        )
    }
    return parseAgyUsage(result.stdout)
}

/** Run one short command through [open] to completion with bounded output. */
internal suspend fun agyExecShort(
    open: suspend (String) -> AgyProcessHandle,
    command: String,
): AgyExecResult {
    val handle = open(command)
    return try {
        val stdout = runInterruptible(Dispatchers.IO) {
            val out = BoundedOutputStream(AGY_EXEC_MAX_BYTES)
            val buf = CharArray(4096)
            while (true) {
                val n = handle.reader.read(buf)
                if (n < 0) break
                out.write(String(buf, 0, n).toByteArray(Charsets.UTF_8))
            }
            out.snapshot()
        }
        var waitedMs = 0
        while (handle.exitCode() == null && waitedMs < 2_000) {
            kotlinx.coroutines.delay(50)
            waitedMs += 50
        }
        AgyExecResult(handle.exitCode(), stdout, redactAgyRemoteDiagnostic(handle.stderr.snapshot()))
    } finally {
        handle.close(true)
    }
}

/**
 * Transport for the agy client surface: sign-in binding plus a long-lived ACP
 * client session, both over the existing saved-host SSH infrastructure.
 *
 * The agent process runs unmodified on the remote host. This layer never
 * reads, stores or transmits agent credentials: sign-in happens inside the
 * agent's own login command, the pasted authorization code is forwarded to
 * its stdin from memory only, and the ACP session speaks the supported
 * protocol interface.
 */
internal class AgyRemoteClient(
    private val context: Context,
    private val repo: SshHostRepository,
    private val vaultRepository: CredentialVaultRepository,
    private val boundHostName: String = "",
) : AgyChannel {
    override suspend fun probeBindState(): AgyBindState = probeBindState(boundHostName)
    override suspend fun startLogin(): AgyLoginHandle = startLogin(boundHostName)
    override suspend fun startLoginFallback(): AgyLoginHandle =
        startLogin(boundHostName, fallback = true)
    override suspend fun openClientSession(command: String): AgyClientSession =
        openClientSession(boundHostName, command)
    override suspend fun openClientSession(command: String, mcpLocalPort: Int?): AgyClientSession =
        openClientSession(boundHostName, command, mcpLocalPort)
    override suspend fun remoteHome(): String = remoteHome(boundHostName)
    override suspend fun usageBuckets(): List<AgyUsageBucket> {
        val host = repo.getByName(boundHostName)
            ?: throw AgyRemoteException("no saved host: $boundHostName")
        return withHostSession(host) { session ->
            val windows = hostWindowsFlag(host, session)
            val result = execShort(session, agyRemoteCommand("usage --json", windows))
            if (result.exitCode != 0) {
                throw AgyRemoteException(
                    (result.stderr.ifBlank { result.stdout }).trim().take(300)
                        .ifBlank { "usage query failed" },
                )
            }
            parseAgyUsage(result.stdout)
        }
    }

    /** Measure version and sign-in state on [hostName] with short commands. */
    suspend fun probeBindState(hostName: String): AgyBindState {
        val host = repo.getByName(hostName)
            ?: return AgyBindState.Failed("no saved host: $hostName")
        return try {
            withHostSession(host) { session ->
                val windows = hostWindowsFlag(host, session)
                val version = execShort(session, agyRemoteCommand("--version", windows))
                if (agyLooksNotInstalled(version.stdout + version.stderr, version.exitCode)) {
                    return@withHostSession AgyBindState.NotInstalled(
                        (version.stderr.ifBlank { version.stdout }).trim().take(300),
                    )
                }
                val versionText = version.stdout.lineSequence().firstOrNull { it.isNotBlank() }
                    ?.trim()?.take(80)
                val status = execShort(session, agyRemoteCommand("login --status", windows))
                if (status.exitCode == 0) {
                    AgyBindState.SignedIn(
                        version = versionText,
                        maskedEmail = agyParseSignedInEmail(status.stdout)
                            ?.let { agyMaskEmail(it) },
                    )
                } else {
                    AgyBindState.SignedOut(versionText)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: AgyRemoteException) {
            AgyBindState.Failed(e.message ?: "connection failed")
        } catch (e: java.io.IOException) {
            AgyBindState.Failed(e.message ?: "connection failed")
        } catch (e: com.jcraft.jsch.JSchException) {
            // A cached session that died between opens surfaces here as a
            // channel failure, not an IOException; report it as a failed
            // probe instead of letting it escape to the caller.
            AgyBindState.Failed(e.message ?: "connection failed")
        }
    }

    /**
     * Start an interactive sign-in on [hostName]. The returned handle streams
     * the login URL once the agent prints it; [AgyLoginHandle.submitCode]
     * forwards the pasted code to the agent's stdin and completes when the
     * process exits. Cancelling the handle disconnects the exec channel,
     * which ends the remote login process.
     */
    suspend fun startLogin(hostName: String, fallback: Boolean = false): AgyLoginHandle {
        val host = repo.getByName(hostName)
            ?: throw AgyRemoteException("no saved host: $hostName")
        val lease = leaseSession(host)
        return try {
            val windows = hostWindowsFlag(host, lease.session)
            val channel = lease.session.openChannel("exec") as ChannelExec
            channel.setCommand(
                agyRemoteCommand(if (fallback) "login --no-browser" else "acp --login", windows),
            )
            val stderr = BoundedOutputStream(AGY_EXEC_MAX_BYTES)
            channel.setErrStream(stderr)
            val writer = BufferedWriter(OutputStreamWriter(channel.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(channel.inputStream, Charsets.UTF_8))
            withContext(Dispatchers.IO) { channel.connect(AGY_CONNECT_TIMEOUT_MS) }
            AgyLoginHandle(
                AgyProcessHandle(
                    reader = reader,
                    writer = writer,
                    exitCodeProvider = { channel.exitStatus.takeIf { it >= 0 } },
                    closeAction = { healthy ->
                        runCatching { channel.disconnect() }
                        lease.close(healthy)
                    },
                    stderr = stderr,
                ),
            )
        } catch (e: CancellationException) {
            lease.close(healthy = false)
            throw e
        } catch (e: java.io.IOException) {
            lease.close(healthy = false)
            throw AgyRemoteException(e.message ?: "could not start sign-in", e)
        } catch (e: com.jcraft.jsch.JSchException) {
            lease.close(healthy = false)
            throw AgyRemoteException(e.message ?: "could not start sign-in", e)
        }
    }

    /** Open a long-lived ACP client session on [hostName]. */
    suspend fun openClientSession(
        hostName: String,
        command: String,
        mcpLocalPort: Int? = null,
    ): AgyClientSession {
        val host = repo.getByName(hostName)
            ?: throw AgyRemoteException("no saved host: $hostName")
        val lease = leaseSession(host)
        return try {
            val windows = hostWindowsFlag(host, lease.session)
            val channel = lease.session.openChannel("exec") as ChannelExec
            channel.setCommand(acpEffectiveCommand(command, windows))
            val stderr = BoundedOutputStream(AGY_EXEC_MAX_BYTES)
            channel.setErrStream(stderr)
            val writer = BufferedWriter(OutputStreamWriter(channel.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(channel.inputStream, Charsets.UTF_8))
            withContext(Dispatchers.IO) { channel.connect(AGY_CONNECT_TIMEOUT_MS) }
            // Reverse-forward the app MCP endpoint to the host loopback so
            // the agent reaches it without any inbound exposure. A failed
            // forward leaves mcpRemotePort null and the caller mounts
            // nothing, saying so instead of failing the whole session.
            val mcpRemotePort = mcpLocalPort?.let { forwardMcpPort(lease, it) }
            AgyClientSession(
                AgyProcessHandle(
                    reader = reader,
                    writer = writer,
                    exitCodeProvider = { channel.exitStatus.takeIf { it >= 0 } },
                    closeAction = { healthy ->
                        if (mcpRemotePort != null) {
                            runCatching { lease.session.delPortForwardingR(mcpRemotePort) }
                        }
                        runCatching { channel.disconnect() }
                        lease.close(healthy)
                    },
                    stderr = stderr,
                ),
            ).also { it.mcpRemotePort = mcpRemotePort }
        } catch (e: CancellationException) {
            lease.close(healthy = false)
            throw e
        } catch (e: java.io.IOException) {
            lease.close(healthy = false)
            throw AgyRemoteException(e.message ?: "could not start agent", e)
        } catch (e: com.jcraft.jsch.JSchException) {
            lease.close(healthy = false)
            throw AgyRemoteException(e.message ?: "could not start agent", e)
        }
    }

    /** Reverse-forward [localPort] to a free host loopback port; null on failure. */
    private suspend fun forwardMcpPort(lease: AgySessionLease, localPort: Int): Int? {
        repeat(5) {
            val candidate = 20_000 + java.security.SecureRandom().nextInt(40_000)
            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    lease.session.setPortForwardingR(
                        "127.0.0.1", candidate, "127.0.0.1", localPort,
                    )
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w(TAG_AGY, "MCP reverse forward failed: ${e.javaClass.simpleName}")
            }.isSuccess
            if (ok) return candidate
        }
        return null
    }

    /** Resolve the remote login directory, used as the default session cwd. */
    suspend fun remoteHome(hostName: String): String {
        val host = repo.getByName(hostName)
            ?: throw AgyRemoteException("no saved host: $hostName")
        return withHostSession(host) { session ->
            val result = execShort(session, acpRemoteHomeCommand(hostWindowsFlag(host, session)))
            acpParseRemoteHome(result.stdout)
                ?: throw AgyRemoteException("could not determine the remote home directory")
        }
    }

    private fun hostWindowsFlag(host: SshHostEntity, session: Session): Boolean? =
        when (RemotePlatform.platformFromStored(host.platform)) {
            SshPlatform.WINDOWS -> true
            SshPlatform.LINUX -> false
            SshPlatform.AUTO -> RemotePlatform.isWindowsServer(session.serverVersion)
        }

    /** Run one short command to completion with bounded output. */
    private suspend fun execShort(session: Session, command: String): AgyExecResult =
        runInterruptible(Dispatchers.IO) {
            val channel = session.openChannel("exec") as ChannelExec
            try {
                channel.setCommand(command)
                val stderr = BoundedOutputStream(AGY_EXEC_MAX_BYTES)
                channel.setErrStream(stderr)
                val input = channel.inputStream
                channel.connect(AGY_CONNECT_TIMEOUT_MS)
                val stdout = BoundedOutputStream(AGY_EXEC_MAX_BYTES)
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    stdout.write(buf, 0, n)
                }
                // Exit status is set once the channel closes; poll briefly.
                var waitedMs = 0
                while (!channel.isClosed && waitedMs < 2_000) {
                    Thread.sleep(50)
                    waitedMs += 50
                }
                AgyExecResult(
                    channel.exitStatus.takeIf { it >= 0 },
                    stdout.snapshot(),
                    redactAgyRemoteDiagnostic(stderr.snapshot()),
                )
            } finally {
                runCatching { channel.disconnect() }
            }
        }

    private suspend fun <T> withHostSession(
        host: SshHostEntity,
        block: suspend (Session) -> T,
    ): T {
        val lease = leaseSession(host)
        var healthy = true
        try {
            return block(lease.session)
        } catch (e: CancellationException) {
            healthy = false
            throw e
        } catch (e: java.io.IOException) {
            healthy = false
            throw e
        } catch (e: AgyRemoteException) {
            healthy = false
            throw e
        } catch (e: com.jcraft.jsch.JSchException) {
            healthy = false
            throw AgyRemoteException(e.message ?: "SSH channel failed", e)
        } finally {
            lease.close(healthy)
        }
    }

    /**
     * Lease a cached SSH session for [host], trying dial targets in order for
     * connection-class failures. Mirrors the ACP sub-agent dial path so host
     * key handling, jump hosts and credential resolution stay in one place.
     */
    private suspend fun leaseSession(host: SshHostEntity): AgySessionLease {
        val auth = when (val r = resolveHostAuthDetailed(host, vaultRepository, context)) {
            is HostAuthResolution.Ready -> r.auth
            is HostAuthResolution.Unusable -> throw AgyRemoteException(r.reason)
        }
        val jumpSpec = when (val jr = resolveJump(host, repo, vaultRepository, context)) {
            is JumpResolution.Ready -> jr.spec
            JumpResolution.NotConfigured -> null
            is JumpResolution.Unusable -> throw AgyRemoteException(jr.reason)
        }
        val jumpOutcome = if (jumpSpec != null) {
            val outcome = probeReachability(context, jumpSpec.host, jumpSpec.port)
            if (outcome.winningNetwork == null && outcome.failures.isNotEmpty()) {
                throw AgyRemoteException("jump host unreachable: ${jumpSpec.host}:${jumpSpec.port}")
            }
            outcome
        } else {
            null
        }
        var lastError: Throwable? = null
        for ((dialHost, dialPort) in host.dialTargets()) {
            val attempt = dialAttempt(host, auth, jumpSpec, jumpOutcome, dialHost, dialPort)
            if (attempt.lease != null) return attempt.lease
            lastError = attempt.error
            if (!attempt.retry) break
        }
        throw AgyRemoteException(lastError?.message ?: "SSH connection failed", lastError)
    }

    private data class DialAttempt(
        val lease: AgySessionLease?,
        val error: Throwable?,
        val retry: Boolean,
    )

    private suspend fun dialAttempt(
        host: SshHostEntity,
        auth: SshAuth,
        jumpSpec: JumpSpec?,
        jumpOutcome: ProbeOutcome?,
        dialHost: String,
        dialPort: Int,
    ): DialAttempt {
        val outcome = jumpOutcome ?: probeReachability(context, dialHost, dialPort)
        if (outcome.winningNetwork == null && outcome.failures.isNotEmpty()) {
            return DialAttempt(
                null,
                AgyRemoteException("host unreachable: $dialHost:$dialPort"),
                retry = true,
            )
        }
        val cacheKey = SshSessionKey(
            dialHost,
            dialPort,
            host.user,
            auth.cacheFingerprint(),
            jumpSpec?.cacheKeyPart(),
            sshConfigFingerprint(host.sshOptions, host.host, host.port),
        )
        return try {
            val leased = sharedSshSessionCache.acquire(cacheKey, outcome.winningLabel) {
                connectSshWithRetry(
                    context,
                    SshConnectTarget(
                        dialHost, dialPort, host.user, auth,
                        host.sshOptions, host.host, host.port,
                    ),
                    AGY_CONNECT_TIMEOUT_MS,
                    outcome.winningNetwork,
                    jumpSpec,
                )
            }
            DialAttempt(AgySessionLease(cacheKey, leased.session), null, retry = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            DialAttempt(null, e, agyDialShouldRetry(e, dialHost, dialPort))
        } catch (e: com.jcraft.jsch.JSchException) {
            DialAttempt(null, e, agyDialShouldRetry(e, dialHost, dialPort))
        } catch (e: AgyRemoteException) {
            DialAttempt(null, e, agyDialShouldRetry(e, dialHost, dialPort))
        }
    }
}

/** One leased SSH session; close returns it to the cache when still healthy. */
internal class AgySessionLease(
    private val cacheKey: SshSessionKey,
    val session: Session,
) {
    private val closed = AtomicBoolean(false)

    fun close(healthy: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        if (healthy && session.isConnected) {
            sharedSshSessionCache.release(cacheKey, session)
        } else {
            sharedSshSessionCache.invalidate(cacheKey, session)
        }
    }
}

/**
 * Interactive sign-in handle. Output is read on a daemon thread; the login
 * URL is published as soon as it appears. The authorization code exists only
 * in the caller's memory and this handle's stdin write.
 */
internal class AgyLoginHandle internal constructor(
    private val handle: AgyProcessHandle,
) {
    private val reader: BufferedReader = handle.reader
    private val writer: BufferedWriter = handle.writer
    private val stderr: BoundedOutputStream = handle.stderr

    private val output = StringBuilder()
    private val finished = AtomicBoolean(false)

    val loginUrl = MutableStateFlow<String?>(null)
    val exitCode = MutableStateFlow<Int?>(null)
    val outputTail = MutableStateFlow("")

    init {
        val thread = Thread {
            try {
                val buf = CharArray(1024)
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    synchronized(output) {
                        output.append(buf, 0, n)
                        if (output.length > AGY_EXEC_MAX_BYTES) {
                            output.delete(0, output.length - AGY_EXEC_MAX_BYTES)
                        }
                        val snapshot = output.toString()
                        outputTail.value = snapshot.takeLast(2000)
                        if (loginUrl.value == null) {
                            loginUrl.value = agyExtractLoginUrl(snapshot)
                        }
                    }
                }
            } catch (e: java.io.IOException) {
                AppLog.w(TAG_AGY, "login reader stopped: ${e.message}")
            } finally {
                var waitedMs = 0
                while (handle.exitCode() == null && waitedMs < 2_000) {
                    Thread.sleep(50)
                    waitedMs += 50
                }
                exitCode.value = handle.exitCode() ?: -1
                finished.set(true)
            }
        }
        thread.isDaemon = true
        thread.name = "agy-login-reader"
        thread.start()
    }

    /** Forward the pasted code to the agent process stdin. */
    suspend fun submitCode(code: String) {
        runInterruptible(Dispatchers.IO) {
            writer.write(code.trim())
            writer.write("\n")
            writer.flush()
        }
    }

    /** Wait for the login process to exit; returns its exit code. */
    suspend fun awaitExit(timeoutMs: Long): Int? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            exitCode.value?.let { return it }
            kotlinx.coroutines.delay(200)
        }
        return exitCode.value
    }

    fun stderrTail(): String = redactAgyRemoteDiagnostic(stderr.snapshot()).trim().takeLast(1000)

    /** End the sign-in: disconnecting the channel ends the remote process. */
    fun cancel() {
        handle.close(healthy = false)
    }

    /** Release after a completed sign-in, keeping the SSH session cached. */
    fun close() {
        handle.close(healthy = true)
    }
}

/** Events surfaced by [AgyClientSession] to the UI. */
internal sealed interface AgyClientEvent {
    data class SessionUpdate(val params: JsonObject) : AgyClientEvent
    data class PermissionRequest(
        val requestId: JsonElement,
        val params: JsonObject,
    ) : AgyClientEvent
    data class AgentExited(val detail: String) : AgyClientEvent
}

/**
 * One long-lived ACP client session. Requests are correlated by id; session
 * updates and permission requests stream to [events]. Permission replies are
 * only ever sent from an explicit user choice via [replyPermission].
 */
internal class AgyClientSession internal constructor(
    private val handle: AgyProcessHandle,
) {
    private val reader: BufferedReader = handle.reader
    private val writer: BufferedWriter = handle.writer
    private val stderr: BoundedOutputStream = handle.stderr

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lines = LinkedBlockingQueue<String>(ACP_MAX_QUEUED_LINES)
    private val nextId = java.util.concurrent.atomic.AtomicInteger(1)
    private val pending = java.util.concurrent.ConcurrentHashMap<Int, kotlinx.coroutines.CompletableDeferred<JsonObject>>()
    private val closed = AtomicBoolean(false)

    val events = MutableSharedFlow<AgyClientEvent>(extraBufferCapacity = 256)
    val alive = MutableStateFlow(true)

    /** Active ACP session id, tracked so close can cancel the turn first. */
    @Volatile
    var activeSessionId: String? = null

    /**
     * Port on the agent side reaching the app MCP endpoint, when the
     * channel carries it. Null means the mount is unavailable here.
     */
    @Volatile
    var mcpRemotePort: Int? = null

    private var readerJob: Job? = null
    private var dispatchJob: Job? = null

    init {
        readerJob = scope.launch {
            try {
                while (true) {
                    val line = readLineCapped(reader) ?: break
                    lines.put(line)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                if (!closed.get()) {
                    AppLog.w(TAG_AGY, "acp client reader stopped: ${redactAgyRemoteDiagnostic(e.message.orEmpty())}")
                }
            } catch (e: AcpStageException) {
                // Overlong protocol line: end the session through the
                // normal EOF path instead of crashing the process.
                if (!closed.get()) {
                    AppLog.w(TAG_AGY, "acp client reader stopped: ${redactAgyRemoteDiagnostic(e.message.orEmpty())}")
                }
            } finally {
                lines.offer(AGY_EOF)
            }
        }
        dispatchJob = scope.launch { dispatchLoop() }
    }

    private suspend fun dispatchLoop() {
        while (true) {
            val line = runInterruptible(Dispatchers.IO) { lines.take() }
            if (line === AGY_EOF) break
            // One bad line or a failing event collector must not kill
            // the dispatch loop and strand every pending request.
            runCatching { dispatchOne(line) }.onFailure { e ->
                if (e is CancellationException) throw e
                AppLog.w(TAG_AGY, "acp dispatch failed: ${redactAgyRemoteDiagnostic(e.message.orEmpty())}")
            }
        }
        alive.value = false
        val detail = redactAgyRemoteDiagnostic(stderr.snapshot()).trim().takeLast(500)
        pending.values.forEach {
            it.completeExceptionally(
                AgyRemoteException("agent process exited" + if (detail.isNotEmpty()) ": $detail" else ""),
            )
        }
        pending.clear()
        if (!closed.get()) {
            events.emit(AgyClientEvent.AgentExited(detail))
        }
    }

    private suspend fun dispatchOne(line: String) {
        when (val incoming = acpDecodeLine(line)) {
            is AcpIncoming.Response -> {
                val deferred = pending.remove(incoming.id) ?: return
                val error = incoming.error
                if (error != null) {
                    deferred.completeExceptionally(AgyRemoteException(error.describe()))
                } else {
                    deferred.complete(incoming.result ?: JsonObject(emptyMap()))
                }
            }
            is AcpIncoming.ClientRequest -> {
                if (incoming.method == "session/request_permission") {
                    events.emit(AgyClientEvent.PermissionRequest(incoming.id, incoming.params))
                } else {
                    val (reply, _) = acpClientRequestReply(incoming, allowPermissionGrant = false)
                    runCatching { sendLine(reply) }
                }
            }
            is AcpIncoming.Notification -> {
                if (incoming.method == "session/update") {
                    events.emit(AgyClientEvent.SessionUpdate(incoming.params))
                }
            }
            is AcpIncoming.Garbage -> {
                if (incoming.line.isNotEmpty()) {
                    AppLog.w(TAG_AGY, "non-protocol line from agent: ${incoming.line.take(200)}")
                }
            }
        }
    }

    private suspend fun sendLine(line: String) {
        runInterruptible(Dispatchers.IO) {
            synchronized(writer) {
                writer.write(line)
                writer.write("\n")
                writer.flush()
            }
        }
    }

    /** Send one request and await its result object. */
    suspend fun request(method: String, params: JsonObject): JsonObject =
        requestOrNull(method, params, timeoutMs = null)
            ?: throw AgyRemoteException("agent session is closed")

    /**
     * Like [request] but the wait is bounded by [timeoutMs] and returns null
     * on expiry instead of hanging the caller; used for best-effort teardown
     * such as `session/close`.
     */
    suspend fun requestOrNull(
        method: String,
        params: JsonObject,
        timeoutMs: Long?,
    ): JsonObject? {
        if (!alive.value) throw AgyRemoteException("agent session is closed")
        val id = nextId.getAndIncrement()
        val deferred = kotlinx.coroutines.CompletableDeferred<JsonObject>()
        pending[id] = deferred
        try {
            sendLine(acpRequestLine(id, method, params))
        } catch (e: java.io.IOException) {
            pending.remove(id)
            throw e
        } catch (e: CancellationException) {
            pending.remove(id)
            throw e
        }
        if (timeoutMs == null) return deferred.await()
        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (result == null) pending.remove(id)
        return result
    }

    /** Best-effort `session/close` so the agent releases the stored session. */
    suspend fun closeSession(sessionId: String) {
        runCatching {
            requestOrNull("session/close", acpSessionCloseParams(sessionId), timeoutMs = 2_000)
        }
    }

    suspend fun notify(method: String, params: JsonObject) {
        sendLine(acpNotificationLine(method, params))
    }

    /** Reply to a permission request with the user's chosen option, or cancel. */
    suspend fun replyPermission(requestId: JsonElement, optionId: String?) {
        sendLine(acpPermissionReplyLine(requestId, optionId))
    }

    /** initialize + authenticate with the first advertised OAuth method. */
    suspend fun initializeAndAuthenticate(): JsonObject {
        val init = request(
            "initialize",
            acpInitializeParams("rikkahub-agents", "1"),
        )
        val methods = init["authMethods"]?.let {
            (it as? kotlinx.serialization.json.JsonArray)?.mapNotNull { entry ->
                (entry as? JsonObject)?.optString("id")
            }
        }.orEmpty()
        val methodId = methods.firstOrNull { it == "oauth-personal" } ?: methods.firstOrNull()
        if (methodId != null) {
            request("authenticate", acpAuthenticateParams(methodId))
        }
        return init
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Cancel the active turn before tearing the channel down so the
        // remote agent does not keep working as an orphan after the app
        // backgrounds or the SSH session drops. Best effort and bounded:
        // the channel close that follows ends the process regardless.
        activeSessionId?.let { id ->
            runCatching {
                synchronized(writer) {
                    writer.write(acpNotificationLine("session/cancel", acpCancelParams(id)))
                    writer.write("\n")
                    writer.flush()
                }
            }
        }
        readerJob?.cancel()
        dispatchJob?.cancel()
        scope.cancel()
        alive.value = false
        handle.close(healthy = true)
    }
}

private const val AGY_EOF = "\u0000agy-eof"

/** Log a failed dial attempt; true when another target is worth trying. */
private fun agyDialShouldRetry(e: Throwable, dialHost: String, dialPort: Int): Boolean {
    if (!isFallbackEligible(e.message.orEmpty())) return false
    AppLog.w(TAG_AGY, "ssh handshake failed for $dialHost:$dialPort, trying next", e)
    return true
}
