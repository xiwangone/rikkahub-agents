package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import me.rerere.rikkahub.data.vault.message
import java.io.File
import me.rerere.workspace.ProotShellRunner
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellContext

private const val TAG_AGY_CHANNEL = "AgyChannels"
private const val AGY_DIRECT_CONNECT_TIMEOUT_MS = 15_000

/**
 * Local sandbox channel: the agent runs inside the selected local workspace
 * rootfs (proot/chroot) as a live interactive process. Sign-in state persists
 * in the rootfs home directory, owned by the agent itself. The official
 * installer ships a Linux arm64 build (glibc 2.28+); whether a given rootfs
 * runs it is measured by the probe, never assumed.
 */
internal class AgySandboxChannel(
    private val workspaceManager: WorkspaceManager,
    private val workspaceRepository: WorkspaceRepository,
    private val configuredRoot: String,
    private val nativeLibraryDir: File,
) : AgyChannel {
    private suspend fun resolveRoot(): String {
        if (configuredRoot.isNotBlank()) return configuredRoot
        val local = workspaceRepository.getAll()
            .firstOrNull { it.type == "LOCAL" }
            ?: throw AgyRemoteException("no local workspace for the sandbox channel")
        return local.root
    }

    private suspend fun open(command: String): AgyProcessHandle {
        val root = resolveRoot()
        val process = try {
            withContext(Dispatchers.IO) {
                // Live interactive process over the workspace proot runner;
                // the caller owns stdin/stdout and the process lifecycle.
                ProotShellRunner(nativeLibraryDir).start(
                    WorkspaceShellContext(
                        root = root,
                        command = command,
                        cwd = "",
                        filesDir = workspaceManager.filesDir(root),
                        linuxDir = workspaceManager.linuxDir(root),
                        tempDir = workspaceManager.tempDir(root),
                        workingDir = workspaceManager.filesDir(root),
                        timeoutMillis = 0L,
                        taskToken = java.util.UUID.randomUUID().toString(),
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            throw AgyRemoteException(e.message ?: "sandbox process failed to start", e)
        } catch (e: IllegalStateException) {
            throw AgyRemoteException(e.message ?: "sandbox process failed to start", e)
        }
        val stderr = BoundedOutputStream(64 * 1024)
        val errThread = Thread {
            runCatching {
                val buf = ByteArray(4096)
                while (true) {
                    val n = process.errorStream.read(buf)
                    if (n < 0) break
                    stderr.write(buf, 0, n)
                }
            }
        }
        errThread.isDaemon = true
        errThread.name = "agy-sandbox-stderr"
        errThread.start()
        return AgyProcessHandle(
            reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)),
            writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8)),
            exitCodeProvider = {
                if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()
            },
            closeAction = { process.destroyForcibly() },
            stderr = stderr,
        )
    }

    override suspend fun probeBindState(): AgyBindState = try {
        // The official Linux arm64 build needs glibc; a musl (Alpine) rootfs
        // can never run it, so say so up front instead of failing at exec.
        val libc = agyExecShort(
            { open(it) },
            "if [ -f /lib/libc.musl-aarch64.so.1 ] || [ -f /lib/libc.musl-x86_64.so.1 ]; " +
                "then echo LIBC=musl; else echo LIBC=glibc; fi",
        )
        if (agySandboxLibc(libc.stdout) == "musl") {
            AgyBindState.Failed(
                "musl rootfs (Alpine) cannot run the official agy build; " +
                    "use a glibc rootfs such as Ubuntu or Debian",
            )
        } else {
            agyProbeWithOpener({ open(it) }, windows = false)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: AgyRemoteException) {
        AgyBindState.Failed(e.message ?: "sandbox unavailable")
    } catch (e: java.io.IOException) {
        AgyBindState.Failed(e.message ?: "sandbox unavailable")
    }

    override suspend fun startLogin(): AgyLoginHandle =
        AgyLoginHandle(open(agyRemoteCommand("acp --login", windows = false)))

    override suspend fun startLoginFallback(): AgyLoginHandle =
        AgyLoginHandle(open(agyRemoteCommand("login --no-browser", windows = false)))

    override suspend fun openClientSession(command: String): AgyClientSession =
        AgyClientSession(open(acpEffectiveCommand(command, windows = false)))

    override suspend fun openClientSession(command: String, mcpLocalPort: Int?): AgyClientSession =
        // The sandbox shares the phone network namespace, so the app MCP
        // endpoint is reachable at the same loopback port.
        openClientSession(command).also { it.mcpRemotePort = mcpLocalPort }

    override suspend fun usageBuckets(): List<AgyUsageBucket> =
        agyUsageWithOpener { open(it) }

    override suspend fun remoteHome(): String {
        val result = agyExecShort({ open(it) }, "pwd")
        return acpParseRemoteHome(result.stdout)
            ?: throw AgyRemoteException("could not determine the sandbox home directory")
    }
}

/**
 * Resolves [host] once and returns a verified private/loopback/tailnet/ULA
 * address only when every resolved IP is in those ranges. Link-local addresses
 * (including cloud metadata 169.254.169.254) are excluded. Connecting to the
 * returned [InetAddress] prevents DNS rebinding between check and dial.
 */
internal fun agyResolvePrivateDirectAddress(host: String): InetAddress? {
    val addresses = runCatching { InetAddress.getAllByName(host) }.getOrNull()
        ?: return null
    if (addresses.isEmpty()) return null
    val allPrivate = addresses.all { addr ->
        !addr.isLinkLocalAddress && !addr.isAnyLocalAddress && !addr.isMulticastAddress &&
            (addr.isLoopbackAddress || addr.isSiteLocalAddress ||
                isCarrierGradeNat(addr) || isIpv6UniqueLocal(addr))
    }
    return if (allPrivate) addresses.first() else null
}

/**
 * Whether [host] resolves only to loopback/private/tailnet/ULA addresses.
 * The direct bridge speaks plaintext, so it is restricted to the local
 * network and tailnet ranges by the same rule as other plaintext endpoints.
 */
internal fun agyDirectHostIsPrivate(host: String): Boolean =
    agyResolvePrivateDirectAddress(host) != null

/** 100.64.0.0/10, the tailnet range, is not site-local per InetAddress. */
private fun isCarrierGradeNat(addr: InetAddress): Boolean {
    val bytes = addr.address
    if (bytes.size != 4) return false
    val first = bytes[0].toInt() and 0xFF
    val second = bytes[1].toInt() and 0xFF
    return first == 100 && second in 64..127
}

/** fc00::/7 IPv6 Unique Local Address range (private LAN / tailnet IPv6). */
private fun isIpv6UniqueLocal(addr: InetAddress): Boolean {
    val bytes = addr.address
    if (bytes.size != 16) return false
    return (bytes[0].toInt() and 0xFE) == 0xFC
}

/** Read one bounded, LF-terminated handshake line without buffering past '\n'. */
internal fun readAgyHandshakeLine(input: java.io.InputStream, maxBytes: Int = 1024): String? {
    require(maxBytes > 0)
    val buf = java.io.ByteArrayOutputStream()
    while (true) {
        val b = input.read()
        if (b < 0) return null
        if (b == '\n'.code) return buf.toString(Charsets.UTF_8.name())
        if (buf.size() >= maxBytes) throw java.io.IOException("bridge handshake line is too long")
        buf.write(b)
    }
}

internal fun agyBridgeHandshakeAccepted(statusLine: String?): Boolean = statusLine == "OK"

/**
 * Direct LAN/tailnet channel: connects to the host-side bridge service
 * (tools/agy-bridge), authenticates with a vault-held token, then relays the
 * agent's standard streams. The bridge only ever runs allowlisted agent
 * commands; the token never appears in settings or logs.
 */
internal class AgyDirectChannel(
    private val host: String,
    private val port: Int,
    private val tokenRef: String,
    private val vaultRepository: CredentialVaultRepository,
    private val context: Context,
) : AgyChannel {
    private suspend fun resolveToken(): String {
        if (tokenRef.isBlank()) throw AgyRemoteException("bridge token reference is not configured")
        val resolver = me.rerere.rikkahub.data.vault.CredentialResolver(
            vaultRepository,
            { name ->
                me.rerere.rikkahub.data.vault.VaultSessionManager(context)
                    .hasActiveAuthorization(name)
            },
        )
        val result = resolver.resolve(
            tokenRef,
            me.rerere.rikkahub.data.vault.CredentialPurpose.SSH_AUTH,
            caller = "agy-bridge",
            audit = true,
        )
        return (result as? me.rerere.rikkahub.data.vault.CredentialResolution.Granted)?.value
            ?: throw AgyRemoteException(
                result.message.ifBlank { "bridge token is unavailable from the vault" },
            )
    }

    private suspend fun open(command: String): AgyProcessHandle {
        val resolvedAddr = withContext(Dispatchers.IO) { agyResolvePrivateDirectAddress(host) }
            ?: throw AgyRemoteException(
                "direct bridge is restricted to loopback, private and tailnet addresses",
            )
        val token = resolveToken()
        val socket = Socket()
        try {
            runInterruptible(Dispatchers.IO) {
                socket.connect(InetSocketAddress(resolvedAddr, port), AGY_DIRECT_CONNECT_TIMEOUT_MS)
                val writer = BufferedWriter(
                    OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8),
                )
                val hello = buildJsonObject {
                    put("token", token)
                    put("command", command)
                }.toString()
                writer.write(hello)
                writer.write("\n")
                writer.flush()
            }
        } catch (e: CancellationException) {
            runCatching { socket.close() }
            throw e
        } catch (e: java.io.IOException) {
            runCatching { socket.close() }
            throw AgyRemoteException(e.message ?: "bridge connection failed", e)
        } catch (e: AgyRemoteException) {
            runCatching { socket.close() }
            throw e
        }
        val rawInput = socket.getInputStream()
        // Read the handshake status line directly from the raw socket before
        // wrapping in the trailer stream, so short "OK\n" replies return
        // immediately even when the remote process waits for client stdin.
        socket.soTimeout = AGY_DIRECT_CONNECT_TIMEOUT_MS
        val statusLine = try {
            runInterruptible(Dispatchers.IO) { readAgyHandshakeLine(rawInput) }
        } catch (e: java.io.IOException) {
            runCatching { socket.close() }
            throw AgyRemoteException(e.message ?: "bridge handshake failed", e)
        } finally {
            runCatching { socket.soTimeout = 0 }
        }
            ?: throw AgyRemoteException("bridge closed the connection")
        if (!agyBridgeHandshakeAccepted(statusLine)) {
            runCatching { socket.close() }
            AppLog.w(TAG_AGY_CHANNEL, "bridge refused connection")
            throw AgyRemoteException("bridge refused the connection")
        }
        val stderr = BoundedOutputStream(64 * 1024)
        val trailer = AgyBridgeTrailerStream(rawInput, stderr)
        val reader = BufferedReader(InputStreamReader(trailer, Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        return AgyProcessHandle(
            reader = reader,
            writer = writer,
            // Real exit code from the bridge trailer. socket.isClosed
            // only reports a local close, so it stayed null after a
            // remote exit and every probe read as signed-out.
            exitCodeProvider = { trailer.exitCode },
            closeAction = { runCatching { socket.close() } },
            stderr = stderr,
        )
    }

    override suspend fun probeBindState(): AgyBindState = try {
        agyProbeWithOpener({ open(it) }, windows = false)
    } catch (e: CancellationException) {
        throw e
    } catch (e: AgyRemoteException) {
        AgyBindState.Failed(e.message ?: "bridge unavailable")
    } catch (e: java.io.IOException) {
        AgyBindState.Failed(e.message ?: "bridge unavailable")
    }

    override suspend fun startLogin(): AgyLoginHandle =
        AgyLoginHandle(open(agyRemoteCommand("acp --login", windows = false)))

    override suspend fun startLoginFallback(): AgyLoginHandle =
        AgyLoginHandle(open(agyRemoteCommand("login --no-browser", windows = false)))

    override suspend fun openClientSession(command: String): AgyClientSession =
        AgyClientSession(open(acpEffectiveCommand(command, windows = false)))

    override suspend fun usageBuckets(): List<AgyUsageBucket> =
        agyUsageWithOpener { open(it) }

    override suspend fun remoteHome(): String {
        val result = agyExecShort({ open(it) }, "pwd")
        return acpParseRemoteHome(result.stdout)
            ?: throw AgyRemoteException("could not determine the bridge host home directory")
    }
}

/** Settings values plus collaborators needed to build a channel. */
internal data class AgyChannelConfig(
    val channel: String,
    val sshHostName: String,
    val sandboxRoot: String,
    val directHost: String,
    val directPort: Int,
    val directTokenRef: String,
    val context: Context,
    val repo: SshHostRepository,
    val vaultRepository: CredentialVaultRepository,
    val workspaceManager: WorkspaceManager,
    val workspaceRepository: WorkspaceRepository,
)

/** Build the configured channel from settings values. */
internal fun agyChannelFor(config: AgyChannelConfig): AgyChannel = when (config.channel) {
    "sandbox" -> AgySandboxChannel(
        config.workspaceManager,
        config.workspaceRepository,
        config.sandboxRoot,
        File(config.context.applicationInfo.nativeLibraryDir),
    )
    "direct" -> AgyDirectChannel(
        config.directHost, config.directPort, config.directTokenRef,
        config.vaultRepository, config.context,
    )
    else -> AgyRemoteClient(
        config.context, config.repo, config.vaultRepository, config.sshHostName,
    )
}

/**
 * Strips the bridge exit trailer (`\0AGY_EXIT:<code>:<len>\n<stderr>`)
 * from the agent stream, capturing the exit code and bounded stderr.
 * Only bytes at the tail that actually match a prefix of the NUL-led marker
 * are held back, so interactive JSON-RPC / login lines flush immediately
 * without waiting for more bytes. A stream that ends without a trailer
 * (older bridge) reports exit -1 (unknown) instead of hanging or guessing.
 */
internal class AgyBridgeTrailerStream(
    private val input: java.io.InputStream,
    private val stderr: BoundedOutputStream,
) : java.io.InputStream() {
    @Volatile
    var exitCode: Int? = null
        private set

    private val marker = "\u0000AGY_EXIT:".toByteArray(Charsets.UTF_8)
    private var pending = ByteArray(0)
    private var pos = 0
    private var underlyingEof = false
    private var trailerDone = false

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val available = pending.size - pos
            val markerAt = indexOfMarker()
            if (markerAt >= 0) {
                if (markerAt > pos) {
                    val n = minOf(len, markerAt - pos)
                    System.arraycopy(pending, pos, b, off, n)
                    pos += n
                    return n
                }
                consumeTrailer()
                return -1
            }
            if (underlyingEof) {
                if (available > 0) {
                    val n = minOf(len, available)
                    System.arraycopy(pending, pos, b, off, n)
                    pos += n
                    return n
                }
                if (exitCode == null) exitCode = -1
                return -1
            }
            // Hold back only a trailing suffix that actually matches a prefix
            // of the marker (starts with NUL), so normal UTF-8 / JSON-RPC
            // lines return immediately with zero holdback.
            val holdback = trailingMarkerPrefixLen()
            val serve = available - holdback
            if (serve > 0) {
                val n = minOf(len, serve)
                System.arraycopy(pending, pos, b, off, n)
                pos += n
                return n
            }
            if (!fill()) underlyingEof = true
        }
    }

    private fun indexOfMarker(): Int {
        if (trailerDone) return -1
        outer@ for (i in pos..pending.size - marker.size) {
            for (j in marker.indices) {
                if (pending[i + j] != marker[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun trailingMarkerPrefixLen(): Int {
        if (trailerDone) return 0
        val available = pending.size - pos
        val maxCheck = minOf(available, marker.size - 1)
        for (len in maxCheck downTo 1) {
            val start = pending.size - len
            var matched = true
            for (j in 0 until len) {
                if (pending[start + j] != marker[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return len
        }
        return 0
    }

    private fun fill(): Boolean {
        val chunk = ByteArray(8192)
        val n = input.read(chunk)
        if (n < 0) return false
        val kept = pending.copyOfRange(pos, pending.size)
        pending = kept + chunk.copyOf(n)
        pos = 0
        return true
    }

    private fun consumeTrailer() {
        trailerDone = true
        var headerEnd = -1
        while (headerEnd < 0) {
            for (i in pos + marker.size until pending.size) {
                if (pending[i] == '\n'.code.toByte()) {
                    headerEnd = i
                    break
                }
            }
            if (headerEnd < 0 && !fill()) break
        }
        if (headerEnd < 0) {
            exitCode = -1
            pos = pending.size
            return
        }
        val header = String(pending, pos, headerEnd - pos, Charsets.UTF_8)
        pos = headerEnd + 1
        val parts = header.removePrefix("\u0000AGY_EXIT:").split(":")
        exitCode = parts.getOrNull(0)?.toIntOrNull() ?: -1
        var remaining = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 64 * 1024) ?: 0
        while (remaining > 0) {
            val available = pending.size - pos
            if (available > 0) {
                val n = minOf(remaining, available)
                stderr.write(pending, pos, n)
                pos += n
                remaining -= n
            } else if (!fill()) {
                break
            }
        }
    }

    override fun close() {
        runCatching { input.close() }
    }
}
