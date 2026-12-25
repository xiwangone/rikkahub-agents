package me.rerere.rikkahub.data.ai.tools.local

import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.ProxyHTTP
import com.jcraft.jsch.ProxySOCKS4
import com.jcraft.jsch.ProxySOCKS5
import com.jcraft.jsch.SocketFactory as JschSocketFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * Split a proxy command into an argv list, then expand `%h` (target host) and
 * `%p` (target port) inside each token. Expansion runs after tokenising so a
 * host value containing spaces or quotes stays a single argv entry and can
 * never inject extra options (for example a second `-x` endpoint) into the
 * command. Single quotes are literal, double quotes allow `\"` and `\\`
 * escapes, and an unquoted backslash escapes the next character. Throws
 * [IllegalArgumentException] on an empty command or an unbalanced quote.
 */
internal fun splitProxyCommand(command: String, host: String, port: Int): List<String> =
    ProxyCommandScanner(command).scan().map { token ->
        token.replace("%h", host).replace("%p", port.toString())
    }

/** Proxy protocol a `nc` proxy command asks for. */
internal enum class NcProxyKind { HTTP, SOCKS4, SOCKS5 }

internal data class NcProxyEndpoint(
    val kind: NcProxyKind,
    val host: String,
    val port: Int,
)

private val NC_VALUE_OPTIONS = setOf("-w", "-W", "-i", "-s")

/**
 * First `-X` protocol and `-x` endpoint of an `nc` argv, or null when the
 * executable is not `nc`/`netcat`. Options end at the first positional (the
 * target host) and the first occurrence of each option wins, so a host value
 * that merely looks like an option is never reparsed as one.
 */
private fun ncProxyOptions(argv: List<String>): Pair<String?, String?>? {
    if (argv.isEmpty()) return null
    val exe = argv[0].substringAfterLast('/').substringAfterLast('\\').lowercase()
    if (exe != "nc" && exe != "netcat") return null
    var protocol: String? = null
    var endpoint: String? = null
    var i = 1
    while (i < argv.size) {
        val arg = argv[i]
        when {
            arg == "--" || !arg.startsWith("-") || arg == "-" -> break
            arg == "-X" -> {
                if (protocol == null) protocol = argv.getOrNull(i + 1)
                i += 2
            }
            arg.startsWith("-X") -> {
                if (protocol == null) protocol = arg.substring(2)
                i++
            }
            arg == "-x" -> {
                if (endpoint == null) endpoint = argv.getOrNull(i + 1)
                i += 2
            }
            arg.startsWith("-x") -> {
                if (endpoint == null) endpoint = arg.substring(2)
                i++
            }
            arg in NC_VALUE_OPTIONS -> i += 2
            else -> i++
        }
    }
    return protocol to endpoint
}

/**
 * Recognise the OpenSSH-style `nc` proxy spellings (`nc -X connect -x host:port %h %p`,
 * `nc -X 5 -x host:port %h %p`, ...). Android only ships toybox `nc`, which has no
 * `-X` / `-x` options and exits at once when given them, so these spellings are served
 * in-process by JSch's own proxy implementations instead of spawning a process.
 */
internal fun parseNcProxyArgv(argv: List<String>): NcProxyEndpoint? {
    val (protocol, endpoint) = ncProxyOptions(argv) ?: return null
    val kind = when (protocol?.lowercase()) {
        "connect" -> NcProxyKind.HTTP
        "4" -> NcProxyKind.SOCKS4
        "5" -> NcProxyKind.SOCKS5
        else -> return null
    }
    val (proxyHost, proxyPort) = endpoint?.let(::parseProxyHostPort) ?: return null
    return NcProxyEndpoint(kind, proxyHost, proxyPort)
}

/**
 * Why an `nc -X ... -x ...` spelling cannot be served by the built-in proxy,
 * or null when it is not that spelling at all. Authenticated endpoints
 * (`user:pass@host:port`) and malformed endpoints fail here with a clear
 * message instead of falling through to a local `nc` process that cannot
 * honour `-X`/`-x` on this platform. The endpoint value itself is never
 * echoed back: it may carry a password.
 */
internal fun ncProxySpellingError(argv: List<String>): String? {
    val (protocol, endpoint) = ncProxyOptions(argv) ?: return null
    if (protocol == null || endpoint == null) return null
    if (protocol.lowercase() !in setOf("connect", "4", "5")) {
        return "unsupported nc proxy protocol: use -X connect, -X 4 or -X 5"
    }
    if ('@' in endpoint) {
        return "authenticated proxy endpoints (user:pass@host:port) are not supported; " +
            "remove the credentials from the -x endpoint"
    }
    if (parseProxyHostPort(endpoint) == null) {
        return "invalid proxy endpoint: expected host:port after -x"
    }
    return null
}

/** `host:port` (IPv6 in brackets, e.g. `[::1]:8080`) → host + port; null when malformed. */
private fun parseProxyHostPort(raw: String): Pair<String, Int>? {
    val text = raw.trim()
    if (text.any { it.isWhitespace() } || '@' in text) return null
    if (text.startsWith("[")) {
        val close = text.indexOf(']')
        if (close <= 1 || text.getOrNull(close + 1) != ':') return null
        val port = text.substring(close + 2).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return text.substring(1, close) to port
    }
    val sep = text.lastIndexOf(':')
    if (sep <= 0) return null
    val port = text.substring(sep + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
    return text.substring(0, sep) to port
}

/**
 * Build the JSch [Proxy] for a saved host's proxy-command string: a recognised `nc`
 * proxy spelling uses JSch's built-in HTTP / SOCKS implementation, anything else runs
 * as a local process. Throws [JSchException] when the command cannot be tokenised.
 */
internal fun buildSshProxy(command: String, host: String, port: Int): Proxy {
    val argv = try {
        splitProxyCommand(command, host, port)
    } catch (e: IllegalArgumentException) {
        throw JSchException("invalid proxy command: ${e.message}", e)
    }
    ncProxySpellingError(argv)?.let { reason ->
        throw JSchException("invalid proxy command: $reason")
    }
    parseNcProxyArgv(argv)?.let { nc ->
        return when (nc.kind) {
            NcProxyKind.HTTP -> ProxyHTTP(nc.host, nc.port)
            NcProxyKind.SOCKS4 -> ProxySOCKS4(nc.host, nc.port)
            NcProxyKind.SOCKS5 -> ProxySOCKS5(nc.host, nc.port)
        }
    }
    return ProcessProxyCommand(argv)
}

/**
 * Tokenizer for [splitProxyCommand]: tracks quote state, the current token
 * and the argv built so far. One method per quote state keeps each branch
 * flat instead of nesting the whole state machine in a single function.
 */
private class ProxyCommandScanner(private val text: String) {
    private val argv = mutableListOf<String>()
    private val current = StringBuilder()
    private var inSingle = false
    private var inDouble = false
    private var hasToken = false
    private var i = 0

    fun scan(): List<String> {
        while (i < text.length) {
            step(text[i])
            i++
        }
        if (inSingle || inDouble) {
            throw IllegalArgumentException("proxy command has an unbalanced quote")
        }
        flushToken()
        if (argv.isEmpty()) {
            throw IllegalArgumentException("proxy command is empty")
        }
        return argv
    }

    private fun step(c: Char) {
        when {
            inSingle -> stepSingle(c)
            inDouble -> stepDouble(c)
            c == '\'' -> {
                inSingle = true
                hasToken = true
            }
            c == '"' -> {
                inDouble = true
                hasToken = true
            }
            c == '\\' -> stepEscape()
            c.isWhitespace() -> flushToken()
            else -> {
                current.append(c)
                hasToken = true
            }
        }
    }

    private fun stepSingle(c: Char) {
        if (c == '\'') inSingle = false else current.append(c)
    }

    private fun stepDouble(c: Char) {
        when (c) {
            '"' -> inDouble = false
            '\\' -> stepDoubleEscape()
            else -> current.append(c)
        }
    }

    private fun stepDoubleEscape() {
        val next = text.getOrNull(i + 1)
        if (next == '"' || next == '\\') {
            current.append(next)
            i++
        } else {
            current.append('\\')
        }
    }

    private fun stepEscape() {
        val next = text.getOrNull(i + 1)
        if (next != null) {
            current.append(next)
            i++
        }
        hasToken = true
    }

    private fun flushToken() {
        if (hasToken) {
            argv.add(current.toString())
            current.clear()
            hasToken = false
        }
    }
}

/**
 * JSch [Proxy] that runs a local command (argv from [splitProxyCommand]) and
 * uses its stdin/stdout as the transport, the same role ProxyCommand plays in
 * OpenSSH. The process owns routing, so the caller must not resolve the
 * target host or open a tunnel first. Stderr is drained on a daemon thread and
 * its tail is carried in the failure message: the stream must stay pure SSH
 * bytes, and a command that exits at once (e.g. toybox nc rejecting -X) would
 * otherwise surface only as an unexplained EOF.
 */
internal class ProcessProxyCommand(
    private val argv: List<String>,
) : Proxy {
    private var process: Process? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val stderrTail = StringBuilder()
    private val stderrLock = Any()
    private var stderrReader: Thread? = null

    override fun connect(socketFactory: JschSocketFactory?, host: String, port: Int, timeout: Int) {
        if (process != null) return
        val proc = try {
            ProcessBuilder(argv).start()
        } catch (e: IOException) {
            throw JSchException("proxy command failed to start: ${e.message}", e)
        }
        process = proc
        val reader = Thread({ drainStderr(proc) }, "ssh-proxy-stderr").apply { isDaemon = true }
        stderrReader = reader
        reader.start()
        // The pipe has no socket read timeout: each read gets a watchdog that
        // destroys the process if it produces nothing within the connect
        // budget, so a hung proxy fails the handshake instead of hanging it.
        input = TimedProxyInputStream(
            proc.inputStream,
            timeout,
            { runCatching { proc.destroy() } },
            { exitFailureMessage(proc) },
        )
        output = proc.outputStream
    }

    private fun drainStderr(proc: Process) {
        val buf = ByteArray(1024)
        try {
            val err = proc.errorStream
            var n = err.read(buf)
            while (n >= 0) {
                appendStderr(buf, n)
                n = err.read(buf)
            }
            err.close()
        } catch (_: IOException) {
        }
    }

    private fun appendStderr(buf: ByteArray, n: Int) {
        synchronized(stderrLock) {
            stderrTail.append(String(buf, 0, n))
            if (stderrTail.length > MAX_STDERR_CHARS) {
                stderrTail.delete(0, stderrTail.length - MAX_STDERR_CHARS)
            }
        }
    }

    /** Non-null only when the process exited with a non-zero status: exit code plus stderr tail. */
    private fun exitFailureMessage(proc: Process): String? {
        val code = runCatching { proc.exitValue() }.getOrNull()
            ?: runCatching {
                // 输出 EOF 可能早于进程被回收：稍等它退出，否则拿不到退出码、报错只剩裸 EOF。
                if (proc.waitFor(EXIT_REAP_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    proc.exitValue()
                } else {
                    null
                }
            }.getOrNull()
            ?: return null
        if (code == 0) return null
        // Give the drain thread a moment to pick up the final stderr lines.
        runCatching { stderrReader?.join(1000) }
        val text = synchronized(stderrLock) { stderrTail.toString().trim() }
        return buildString {
            append("proxy command failed (exit $code)")
            if (text.isNotEmpty()) append(": ").append(text.take(MAX_STDERR_CHARS))
        }
    }

    override fun getInputStream(): InputStream =
        input ?: error("proxy command not connected")

    override fun getOutputStream(): OutputStream =
        output ?: error("proxy command not connected")

    override fun getSocket(): Socket? = null

    override fun close() {
        runCatching { process?.destroy() }
        runCatching { input?.close() }
        runCatching { output?.close() }
        process = null
        input = null
        output = null
    }

    private companion object {
        const val MAX_STDERR_CHARS = 400
        const val EXIT_REAP_WAIT_MS = 500L
    }
}


/**
 * Input stream with a per-read deadline enforced by destroying the producer
 * process. A blocking pipe read ignores thread interruption; closing the
 * process is what makes it return.
 */
internal class TimedProxyInputStream(
    private val delegate: InputStream,
    timeoutMs: Int,
    private val onTimeout: () -> Unit,
    private val failureMessage: (() -> String?)? = null,
) : InputStream() {
    private val timeoutMs: Long = if (timeoutMs > 0) timeoutMs.toLong() else 30_000L

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val watchdog = proxyWatchdog.schedule(
            { onTimeout() },
            timeoutMs,
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        val read = try {
            delegate.read(buffer, offset, length)
        } finally {
            watchdog.cancel(false)
        }
        if (read < 0) {
            failureMessage?.invoke()?.let { throw IOException(it) }
        }
        return read
    }

    override fun available(): Int = delegate.available()

    override fun close() = delegate.close()
}

private val proxyWatchdog: java.util.concurrent.ScheduledExecutorService =
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "ssh-proxy-watchdog").apply { isDaemon = true }
    }
