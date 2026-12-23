package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.common.http.optInt
import me.rerere.workspace.ssh.JumpHostProxy
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.SshPlatform
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.sync.replaceFilePreservingTarget

import me.rerere.rikkahub.data.vault.CredentialDestination
import me.rerere.rikkahub.data.vault.message
import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference

private const val TAG_SSH = "SshTool"

/**
 * PowerShell 引号/编码根治：
 * 把命令转成 pwsh -EncodedCommand <base64>——base64 只含 [A-Za-z0-9+/=]，
 * 穿透 SSH exec 通道/远端 shell 零转义需求；脚本内先强制 UTF-8 输出编码，
 * 远端输出字节流确定为 UTF-8（解决 PowerShell 默认 GBK/ANSI 导致的乱码）。
 *
 * 触发条件：命令含非 ASCII（中文等）或 PowerShell 需管道/复杂引号——此时
 * 逐层转义易错，EncodedCommand 是唯一零转义保真路径。纯 ASCII 简单命令
 * （ls/dir/git status）不加壳，保持原样兼容非 pwsh 远端（Linux/华硕等）。
 */
internal fun preparePowerShellCommand(command: String): String {
    val isPowerShell = command.startsWith("powershell") || command.startsWith("pwsh") ||
        command.startsWith("PowerShell") || command.contains("PowerShell -") ||
        command.contains("powershell -")
    if (!isPowerShell) return command // 非 pwsh：保持原样（Linux 远端等）

    // 已经是 EncodedCommand 形式（background 分支的 wrapDetachedCommandSmart 已生成完整
    // "powershell ... -EncodedCommand <b64>"）：再包装会剥掉外层 powershell 前缀、把
    // "-EncodedCommand <b64>" 当脚本本体重新 base64，导致远端收到
    // "[Console]::OutputEncoding=UTF-8; -EncodedCommand <b64>" 而无 powershell 前缀，
    // 报"无法将 -EncodedCommand 识别为 cmdlet"。识别到已编码形式则原样返回，避免二次包装。
    if (command.contains("-EncodedCommand", ignoreCase = true)) return command

    // 剥掉用户已写的前缀 powershell/-NoProfile/-Command，取实际脚本。
    // 关键：剥掉 "powershell" 后，后续参数会落在行首（无前导空白），
    // 因此参数剥除正则必须同时容忍行首与中间（用 \s* 而非 \s+ 前缀）。
    val script = command
        .replace(Regex("^\\s*(powershell|pwsh|PowerShell)\\s+"), " ")
        .replace(Regex("(?i)\\s*-NoProfile\\s*"), " ")
        .replace(Regex("(?i)\\s*-NonInteractive\\s*"), " ")
        .replace(Regex("(?i)\\s*-Command\\s*"), " ")
        .trim()
        // -Command "..." 的引号是语法分隔（剥 -Command 后残留），不是脚本内容；
        // 不剥会导致 EncodedCommand 执行整段引号字符串=不执行只输出。
        .let { if (it.length >= 2 && it.startsWith("\"") && it.endsWith("\"")) it.substring(1, it.length - 1) else it }

    // 前置 UTF-8 输出编码 + 脚本本体
    val fullScript = "[Console]::OutputEncoding=[Text.Encoding]::UTF8; $script"
    val b64 = android.util.Base64.encodeToString(
        fullScript.toByteArray(Charsets.UTF_16LE), android.util.Base64.NO_WRAP
    )
    return "powershell -NoProfile -NonInteractive -EncodedCommand $b64"
}

/**
 * 服务器接受了 SSH 会话，但没在规定时间内应答 exec 请求。
 *
 * 此时命令**尚未开始执行**，重试一次（新会话）是安全的。单独成类型是为了让错误
 * 能说清「会话已建立、卡在 exec」，而不是笼统的 timeout。
 */
internal class ExecChannelOpenTimeoutException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** Run a single command on an open session. Returns a JSON object with exit_code/stdout/stderr. */
internal fun runOnSession(session: Session, command: String, timeoutMs: Int, stdin: String? = null): JsonObject {
    // 引号/编码根治：pwsh 命令自动转 EncodedCommand + UTF-8 前缀（见 preparePowerShellCommand）
    val effectiveCommand = preparePowerShellCommand(command)
    // Bounded sinks: cap peak memory at a few KB regardless of how much the remote command
    // emits, so a high-throughput command can't OOM the app before we truncate. See
    // [BoundedOutputStream].
    val stdout = BoundedOutputStream(MAX_RETURNED_STDOUT)
    val stderr = BoundedOutputStream(MAX_RETURNED_STDERR)
    val channel = session.openChannel("exec") as ChannelExec
    var hitDeadline = false
    try {
        channel.setCommand(effectiveCommand)
        channel.outputStream = stdout
        channel.setErrStream(stderr)
        // Feed stdin then EOF. Real `ssh host 'cmd'` closes stdin when there's no piped input,
        // but JSch leaves the channel's stdin open with neither data nor EOF unless we set an
        // input stream — so a command that reads stdin (`cat > file`, `read`, `base64 -d`)
        // blocks until the deadline. An empty stream yields an immediate EOF; a non-null [stdin]
        // is delivered first and then EOF, which is the quote-free way to pipe data or write a
        // file without a heredoc.
        channel.setInputStream(ByteArrayInputStream((stdin ?: "").toByteArray(Charsets.UTF_8)))
        // 通道打开与命令执行分开计时：服务器接受会话却不应答 exec 请求时，等满整个调用
        // 预算只会得到一个没有任何线索的 timeout。这里先给通道打开一个更短的独立预算，
        // 超时抛出可识别的类型（请求未被应答 = 命令尚未开始，重试安全）。
        val openBudgetMs = minOf(timeoutMs, CHANNEL_OPEN_TIMEOUT_MS)
        val openStart = System.currentTimeMillis()
        try {
            channel.connect(openBudgetMs)
        } catch (e: JSchException) {
            // 只有「等满预算才失败」才算服务器不应答；立刻报错（拒绝打开等）是真实错误。
            if (System.currentTimeMillis() - openStart >= openBudgetMs - 500) {
                throw ExecChannelOpenTimeoutException(
                    "exec channel open timed out after ${openBudgetMs}ms (session established, server did not answer the exec request)",
                    e,
                )
            }
            throw e
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!channel.isClosed) {
            if (System.currentTimeMillis() >= deadline) { hitDeadline = true; break }
            try { Thread.sleep(50) } catch (_: InterruptedException) {
                // Coroutine cancellation propagated through runInterruptible. Bail out.
                Thread.currentThread().interrupt()
                break
            }
        }
        if (hitDeadline) {
            // Command outlasted its timeout. Channel.exitStatus would return -1 here, which
            // earlier versions reported as exit_code=-1 + success=false — indistinguishable
            // from a real exit code -1. Make the timeout explicit so the model can choose
            // to bump timeout_seconds rather than retrying with a different command.
            return ToolErrors.envelopeFor(error = "command_timeout", message = "Command timed out", hint = "Command did not complete within ${timeoutMs / 1000}s. Bump timeout_seconds, or pass background=true to launch it detached so the call returns immediately with the launched PID. Partial stdout/stderr captured before the timeout is included.", extra = ToolErrors.extraOf("partial_stdout" to stdout.snapshot(), "partial_stderr" to stderr.snapshot()))
        }
        val exitCode = channel.exitStatus
        return buildJsonObject {
            put("success", exitCode == 0)
            put("exit_code", exitCode)
            put("stdout", stdout.snapshot())
            put("stderr", stderr.snapshot())
        }
    } finally {
        try { channel.disconnect() } catch (_: Throwable) {}
    }
}


/**
 * Run [command] with injected [env] delivered through a protected remote file
 * instead of assignments spliced into the command text (visible in the remote
 * process list and command audit logs). POSIX: 0600 file under /tmp, sourced
 * then deleted by trap. Windows: JSON file in the SFTP home directory with
 * inheritance removed via icacls before any value is written, loaded then
 * deleted by the wrapper. Upload/permission failure is explicit; there is no
 * fallback to putting values in the command.
 */
internal fun runWithEnvFile(
    session: Session,
    command: String,
    timeoutMs: Int,
    stdin: String?,
    env: Map<String, String>,
    envWindows: Boolean,
): JsonObject {
    if (env.isEmpty()) return runOnSession(session, command, timeoutMs, stdin)
    val sftp = session.openChannel("sftp") as com.jcraft.jsch.ChannelSftp
    var remotePath: String? = null
    try {
        sftp.connect(timeoutMs.coerceIn(1_000, 30_000))
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val wrapped = if (envWindows) {
            val home = sftp.home?.trimEnd('/')?.takeIf { it.isNotBlank() }
                ?: throw IOException("could not resolve remote home directory for env file")
            val path = "$home/.rikkahub-env-$id.json"
            remotePath = path
            // Empty file first, restrict ACL, only then write values.
            sftp.put(ByteArrayInputStream(byteArrayOf()), path.sftpLiteral(), com.jcraft.jsch.ChannelSftp.OVERWRITE)
            val winPath = path.removePrefix("/").replace('/', '\\')
            val acl = runOnSession(
                session,
                "icacls '${winPath.replace("'", "''")}' /inheritance:r " +
                    "\"\$env:USERNAME`:F\" \"SYSTEM:F\" \"Administrators:F\"; exit \$LASTEXITCODE",
                timeoutMs.coerceIn(1_000, 30_000),
            )
            val aclExit = (acl["exit_code"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull()
            if (aclExit != 0) {
                throw IOException("could not restrict env file ACL (icacls exit=$aclExit); env was not sent")
            }
            sftp.put(
                ByteArrayInputStream(buildWindowsEnvJson(env).toByteArray(Charsets.UTF_8)),
                path.sftpLiteral(),
                com.jcraft.jsch.ChannelSftp.APPEND,
            )
            wrapWindowsEnvFileCommand(command, winPath)
        } else {
            val path = "/tmp/.rikkahub-env-$id"
            remotePath = path
            sftp.put(ByteArrayInputStream(byteArrayOf()), path.sftpLiteral(), com.jcraft.jsch.ChannelSftp.OVERWRITE)
            sftp.chmod(0b110_000_000, path.sftpLiteral())
            val mode = sftp.lstat(path.sftpLiteral()).permissions and 0x1FF
            if (mode != 0b110_000_000) {
                throw IOException(
                    "env file mode is ${mode.toString(8)}, expected 600; env was not sent",
                )
            }
            sftp.put(
                ByteArrayInputStream(buildPosixEnvFileContent(env).toByteArray(Charsets.UTF_8)),
                path.sftpLiteral(),
                com.jcraft.jsch.ChannelSftp.APPEND,
            )
            wrapPosixEnvFileCommand(command, path)
        }
        return runOnSession(session, wrapped, timeoutMs, stdin)
    } finally {
        // Wrapper/trap normally deletes the file; this covers upload failures
        // and commands that never started.
        remotePath?.let { path -> runCatching { sftp.rm(path.sftpLiteral()) } }
        runCatching { sftp.disconnect() }
    }
}

/** Escape SFTP glob characters so a path is treated as a literal. */
internal fun String.sftpLiteral(): String =
    replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?")
        .replace("[", "\\[").replace("]", "\\]")

/**
 * One-shot SSH exec — for hosts the user doesn't want to save (anonymous / ad-hoc / one-time).
 * For frequently-used hosts, prefer save_ssh_host + ssh_exec_saved which is shorter for the LLM
 * to call and avoids leaking credentials into chat history on every call.
 *
 * @param settingsStore 全局默认平台来源；为 null 时全局默认一级不参与解析（显式参数与
 * banner 缓存仍生效）。调用方按已有传参方式从构造处传入。
 */
fun sshExecTool(context: Context, settingsStore: SettingsStore? = null): Tool = Tool(
    name = "ssh_exec",
    description = """
        SSH to a host and run one shell command; returns stdout/stderr/exit code. Confirm
        with the user before destructive/system-level commands. For repeat hosts prefer
        save_ssh_host + ssh_exec_saved so credentials never appear in chat history.
        Password and private key are both optional: omitting both uses none
        authentication (only servers that accept it, e.g. token-username relays).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("host", buildJsonObject { put("type", "string"); put("description", "Hostname or IP address") })
                put("port", buildJsonObject { put("type", "integer"); put("description", "SSH port, default 22") })
                put("user", buildJsonObject { put("type", "string"); put("description", "SSH username") })
                put("password", buildJsonObject { put("type", "string"); put("description", "Password (use only if no private_key)") })
                put("private_key", buildJsonObject { put("type", "string"); put("description", "Full PEM/OpenSSH private key contents") })
                put("passphrase", buildJsonObject { put("type", "string"); put("description", "Optional passphrase for the private key") })
                put("command", buildJsonObject { put("type", "string"); put("description", "Shell command to run on the remote host") })
                put("commands", buildJsonObject {
                    put("type", "array")
                    put("description", "A batch of commands to run in ONE connection (joined into a single script: newline-separated for POSIX, '; '-separated when any entry looks like PowerShell). Use instead of `command` to avoid one handshake per command — the app has no connection multiplexing, so batching is the cheapest way to run several steps.")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("stdin", buildJsonObject { put("type", "string"); put("description", "Optional data piped to the command's stdin (then EOF). Quote-free way to write a file (command=\"cat > /path\") or feed input; omit to send an immediate EOF.") })
                put("background", buildJsonObject { put("type", "boolean"); put("description", "If true, launch the command fully detached (nohup, streams redirected) and return immediately with its PID instead of waiting. Use for servers/long jobs that would otherwise block until timeout. Default false.") })
                put("env", buildJsonObject {
                    put("type", "object")
                    put("description", "Optional env vars for this call, e.g. {\"TOKEN\":\"abc\"}. Avoids inline `set X=...` quoting. Not supported when background=true. A value starting with `\$\$` is resolved by name from the credential vault (`\$\$CRED_NAME` → that credential's plaintext, same as workspace_shell's env; `\$\$CRED.field` → one plaintext metadata field of it, e.g. `\$\$MY_S3.access_key_id`, which needs no vault authorization because such fields are stored unencrypted); every other value is used literally as-is. Vault lookup requires an authorized vault session; an unresolvable `\$\$` reference fails the call rather than injecting the name.")
                })
                put("env_style", buildJsonObject {
                    put("type", "string")
                    put("description", "Environment syntax for `env`: 'auto' (default; assumes a Windows/pwsh remote, where `\$env:NAME` is used) or 'posix' (Linux/other remotes, using `NAME=... ; export NAME`).")
                })
                put("platform", buildJsonObject {
                    put("type", "string")
                    put("description", "Remote platform: 'auto' (default; falls back to the cached banner result, then the global default, then command-shape heuristics), 'linux' or 'windows'. Pass explicitly when the remote platform is known so command wrapping and env syntax pick the right form on the first call.")
                })
                put("timeout_seconds", buildJsonObject { put("type", "integer"); put("description", "Total timeout including connect+exec, default 30, max 300") })
            },
            required = listOf("host", "user")
        )
    },
    execute = {
        val p = (it.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val host = p.optString("host") ?: error("host is required")
        val user = p.optString("user") ?: error("user is required")
        // command / commands 二选一（可同给，commands 追加在 command 之后），合并成一次连接里的单条脚本
        val command =
            run {
                val single = p.optString("command")
                val batch: List<String> =
                    (p["commands"] as? kotlinx.serialization.json.JsonArray)
                        ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull }
                        .orEmpty()
                val joined = joinCommandBatch(listOfNotNull(single) + batch)
                if (joined.isBlank()) error("command or commands is required")
                joined
            }
        val port = p.optInt("port") ?: 22
        val stdin = p.optString("stdin")
        val background = p.optString("background")?.toBooleanStrictOrNull() ?: false
        val auth = SshAuth(
            password = p.optString("password"),
            privateKey = p.optString("private_key"),
            passphrase = p.optString("passphrase"),
        )
        val timeoutSec = (p.optInt("timeout_seconds") ?: 30).coerceIn(1, 300)
        if (background && stdin != null) {
            return@Tool listOf(UIMessagePart.Text(
                ToolErrors.envelopeFor(error = "invalid_argument", message = "stdin and background are mutually exclusive (a detached command reads from /dev/null)", hint = "Check the parameter values and retry with corrected arguments.").toString()
            ))
        }
        // 平台判定：显式参数 > 落盘缓存（探针结论优先于 banner 结论）> 全局默认设置；
        // 都未命中再退回命令特征
        val explicitPlatform = p.optString("platform")?.let { SshPlatform.fromPreference(it) }
        val knownPlatform = probePreferredWindows(context, host, port, user)
        val globalDefault = settingsStore?.settingsFlow?.value?.defaultSshPlatform
        val resolvedWindows = RemotePlatform.resolveWindows(explicitPlatform, knownPlatform, globalDefault)
        val (detachedCmd, bgLogPath) = if (background) wrapDetachedCommandSmart(command, windows = resolvedWindows) else (withUtf8ConsoleEncoding(command, resolvedWindows) to null)
        // env：以「同会话前置赋值语句」注入（background 走 detached 双层包装，不支持 env）。
        // 两种情况此前都是静默的（background 带 env 被忽略、非法键名被 envPrelude 丢弃）→ 现执行前显式拒绝。
        val envParam = p["env"] as? kotlinx.serialization.json.JsonObject
        envParamRejection(background, envParam)?.let { msg ->
            return@Tool listOf(UIMessagePart.Text(msg))
        }
        // 统一注入服务：解析 + 旧写法护栏 + 凭证解析；injected 同时用于下方输出脱敏（方案 C）。
        // env 引用按本次实际目标校验 endpoint 绑定（主值与具名秘密字段同口径）。
        val injected = readInjectedEnv(p, CredentialDestination.Ssh(host, port, user))
        val env = injected.env
        // 按 host 登记注入值：ssh_job_poll 是独立调用拿不到本次记录，靠这份登记脱敏
        if (injected.secrets.isNotEmpty()) {
            me.rerere.rikkahub.data.ai.tools.inject.SshInjectedSecrets.register(host, injected.secrets)
        }
        // 远端平台无法从命令内容可靠推断（验证：`cmd /c ...` 曾被判成 POSIX → 远端 pwsh 报错），
        // 因此默认按 Windows($env:) 处理，Linux 远端显式传 env_style=posix。
        // env_style 未显式指定时用已解析的平台（显式参数/缓存/全局默认）决定默认语法，
        // 仍未解析出来时保持旧默认 Windows。
        val envStyle = p.optString("env_style")
        val envWindows = resolveEnvWindows(envStyle, resolvedWindows)
        // Env values travel in a protected remote file (see runWithEnvFile),
        // never as assignments in the command text.
        val payload = runCancellableSshOp(timeoutSec * 1000L) { sessionRef ->
            execOneShot(
                context, host, port, user, auth, detachedCmd, timeoutSec * 1000, sessionRef, stdin,
                env = if (background) emptyMap() else env,
                envWindows = envWindows,
            )
        }
        // 由 `$$` 解析出的注入值：返回前在所有字符串字段（stdout/stderr/partial_*/error 消息）里替换为占位符
        val maskedPayload = injected.maskJsonObjectWithNote(payload, noteKey = "mask_note")
        val finalPayload = if (bgLogPath != null) {
            maskedPayload.toString() + "\n[bg_log_path] $bgLogPath"
        } else maskedPayload.toString()
        listOf(UIMessagePart.Text(finalPayload))
    }
)

/**
 * Wrap a suspend SSH operation in coroutine-friendly cancellation. JSch's blocking JNI
 * socket reads do NOT honour Thread.interrupt() reliably, so withTimeoutOrNull alone
 * leaves the operation running on the IO thread until the OS TCP timeout (~75s on most
 * kernels) even though we've already returned "timeout" to the model.
 *
 * Strategy: the inner [block] stashes its live Session in [sessionRef] as soon as it's
 * open. If the outer withTimeoutOrNull cancels (or anything else throws), we forcibly
 * disconnect that Session in finally — closing the underlying socket unblocks JSch's JNI
 * read on the IO thread.
 */
internal suspend fun runCancellableSshOp(
    timeoutMs: Long,
    /**
     * 超时/取消时强制关闭会话的钩子：缓存调用方传
     * `{ sharedSshSessionCache.invalidateSession(it) }`，让缓存条目随会话一起失效；
     * 不传则原地断开会话（一次性调用方）。
     */
    onForceDisconnect: ((Session) -> Unit)? = null,
    block: suspend (sessionRef: AtomicReference<Session?>) -> JsonObject,
): JsonObject {
    val sessionRef = AtomicReference<Session?>(null)
    val completed = java.util.concurrent.atomic.AtomicBoolean(false)
    return try {
        coroutineScope {
            // Watchdog: withTimeoutOrNull only returns after the cancelled block
            // finishes, and a JSch blocking read may ignore interruption. Closing
            // the session at the deadline is what actually unblocks it.
            val watchdog = launch {
                delay(timeoutMs)
                if (!completed.get()) {
                    sessionRef.get()?.let { s ->
                        if (onForceDisconnect != null) onForceDisconnect(s)
                        else runCatching { s.disconnect() }
                    }
                }
            }
            try {
                withTimeoutOrNull(timeoutMs) { block(sessionRef) }
                    ?: ToolErrors.envelopeFor(error = "timeout", message = "Operation timed out", hint = "Retry; if it persists, narrow the scope of the operation.")
            } finally {
                completed.set(true)
                watchdog.cancel()
            }
        }
    } finally {
        // Forcibly disconnect the session if it's still open. Safe to call on an already-
        // disconnected session — JSch's Session.disconnect is idempotent.
        sessionRef.getAndSet(null)?.let { s ->
            if (onForceDisconnect != null) onForceDisconnect(s) else runCatching { s.disconnect() }
        }
    }
}

/**
 * Probe → connect → run → disconnect. The probe is suspend (parallel async); the JSch
 * handshake + exec are blocking, so we hand them off to runInterruptible(IO) which gives
 * us best-effort thread interrupt on coroutine cancellation. The Session is stashed in
 * [sessionRef] so the outer [runCancellableSshOp] can also forcibly disconnect from
 * outside if interrupt isn't honoured by JNI.
 */
@Suppress("TooGenericExceptionCaught", "LongParameterList") // 建连参数本就一身（地址/端口/用户/凭证/命令/超时/跳板/选项），拆开只会把同一上下文拆散。
internal suspend fun execOneShot(
    context: Context,
    host: String,
    port: Int,
    user: String,
    auth: SshAuth,
    command: String,
    timeoutMs: Int,
    sessionRef: AtomicReference<Session?>,
    stdin: String? = null,
    /** 跳板（saved host 名已在 SshHostsTool 解析为 JumpSpec）。非空时目标经跳板隧道连 */
    jump: JumpSpec? = null,
    /** 自定义 ssh 选项（每行 "键 值"），透传 openSshSession */
    extraOptions: String? = null,
    /**
     * 主机密钥轮换开关：建连遇 host key 变更时，先清掉该 host 的旧 key 再单次重试连接。
     * 默认关——关时保持原有行为（结构化 host_key_changed 信封，不自动清 key）。
     */
    allowHostKeyRotation: Boolean = false,
    /**
     * 短时会话复用开关（B-2）：true 时按 (host, port, user, authHash, jump) 键复用
     * [SSH_SESSION_CACHE_TTL_MS] 内的已连会话，不再每调用一次就 newJSch + 完整密钥
     * 交换握手。只给 ssh_exec_saved 开；ssh_exec / ssh_job_poll 等一次性调用方保持
     * 默认 false。
     */
    useSessionCache: Boolean = false,
    /** Logical host identity for known_hosts when [host] is an alternate dial address. */
    hostKeyAlias: String? = null,
    logicalPort: Int = port,
    /** Injected env delivered via a protected remote file, never in the command text. */
    env: Map<String, String> = emptyMap(),
    envWindows: Boolean = false,
): JsonObject {
    // Stage 1 (suspend): low-level reachability probe in parallel across every transport.
    // JSch's connect timeout fires at the END of the SSH handshake, so when the network is
    // silently broken the LLM sees a 30s "timeout" with no clue why. Probing with a raw
    // java.net.Socket first lets us tell the model exactly which layer is failing, AND
    // pick the working network for JSch to bind to.
    // 跳板场景：探测目标是跳板主机（隧道由跳板代达），而非目标本身——目标可能只在
    // 跳板的内网可达，直连探测必然失败会误报 unreachable。
    val (probeHost, probePort) = if (jump != null) jump.host to jump.port else host to port
    val outcome = probeReachability(context, probeHost, probePort)
    if (outcome.winningNetwork == null && outcome.failures.isNotEmpty()) {
        return unreachableEnvelope(probeHost, probePort, outcome)
    }

    // Stage 2 (suspend): 带重试的 JSch 握手。重试探测与退避是 suspend 的，
    // 不能包在 runInterruptible 的非 suspend 块里，故握手先在 suspend 上下文完成。
    // 主机密钥轮换：开关开且报错是 host key 变更时，先清旧 key 再单次重连；
    // 清 key 失败（写不回）则不再重试，直接返回原错误——重连必然同样失败。
    // 短时会话复用（B-2）：useSessionCache=true 时每次建连都先查缓存，命中直接用，
    // miss 才握手；host-key 轮换的重试也走同一入口（首连失败不进缓存，重试仍是新握手）。
    // 返回（连接，建连时用的缓存键）：键只在建连时算一次，未开缓存时为 null。
    val presentedKey = AtomicReference<PresentedHostKey?>(null)
    suspend fun connectOnce(): Pair<SshConnection, SshSessionKey?> {
        val key = if (useSessionCache) {
            SshSessionKey(
                host, port, user, auth.cacheFingerprint(), jump?.cacheKeyPart(),
                sshConfigFingerprint(extraOptions, hostKeyAlias, logicalPort),
            )
        } else {
            null
        }
        val connection = if (key == null) {
            connectSshWithRetry(context, SshConnectTarget(host, port, user, auth, extraOptions, hostKeyAlias, logicalPort), timeoutMs, outcome.winningNetwork, jump) { presentedKey.set(it) }
        } else {
            val leased = sharedSshSessionCache.acquire(key, outcome.winningLabel) {
                connectSshWithRetry(context, SshConnectTarget(host, port, user, auth, extraOptions, hostKeyAlias, logicalPort), timeoutMs, outcome.winningNetwork, jump) { presentedKey.set(it) }
            }
            if (leased.fromCache) {
                AppLog.i(TAG_SSH, "ssh session reused for $host:$port (cached)")
            }
            SshConnection(leased.session, leased.tunnel)
        }
        return connection to key
    }
    val handshakeStart = System.currentTimeMillis()
    val (connection, cacheKey) = try {
        connectOnce()
    } catch (e: CancellationException) {
        throw e
    } catch (error: Throwable) {
        // Rotation is an explicit per-host opt-in. It only fires on a confirmed
        // key-change error, and it pins the exact key presented in the refused
        // handshake: the retry must present that same key, never trust-on-first-use
        // whatever answers the second attempt.
        val presented = presentedKey.get()
        val trustHost = hostKeyAlias?.takeIf { it.isNotBlank() } ?: host
        val rotationAllowed = allowHostKeyRotation && isConfirmedHostKeyChange(error.message)
        val presentedMatches = presented != null &&
            presented.host in knownHostsForms(trustHost, logicalPort)
        if (!rotationAllowed || !presentedMatches) {
            AppLog.w(TAG_SSH, "ssh handshake failed in ${System.currentTimeMillis() - handshakeStart}ms", error)
            return wrapConnectError(host, error)
        }
        val pinned = runCatching { pinHostKey(context, trustHost, logicalPort, presented) }.getOrNull()
        if (pinned == null) {
            AppLog.w(TAG_SSH, "ssh handshake failed in ${System.currentTimeMillis() - handshakeStart}ms (pin host key failed)", error)
            return wrapConnectError(host, error)
        }
        AppLog.i(TAG_SSH, "host key changed for $trustHost, pinned presented ${presented.type} key, retrying once")
        try {
            connectOnce()
        } catch (e: CancellationException) {
            throw e
        } catch (retryError: Throwable) {
            AppLog.w(TAG_SSH, "ssh handshake retry after host key rotation failed in ${System.currentTimeMillis() - handshakeStart}ms", retryError)
            return wrapConnectError(host, retryError)
        }
    }
    val session = connection.session
    val tunnel = connection.tunnel
    sessionRef.set(session)
    AppLog.i(TAG_SSH, "ssh session up via ${outcome.winningLabel ?: "default"} in ${System.currentTimeMillis() - handshakeStart}ms")

    // Stage 3 (blocking IO, interruptible): 命令执行。
    return executeOnSshSession(
        context, host, port, session, tunnel, cacheKey, sessionRef,
        SshExecRequest(command, timeoutMs, stdin, env, envWindows),
    )
}

/** 一次远程命令执行的请求参数（命令/超时/stdin/注入环境）。 */
private class SshExecRequest(
    val command: String,
    val timeoutMs: Int,
    val stdin: String?,
    val env: Map<String, String>,
    val envWindows: Boolean,
)

@Suppress("TooGenericExceptionCaught") // 阻塞执行与取消清理跨多类失败，统一收尾防会话泄漏。
private suspend fun executeOnSshSession(
    context: Context,
    host: String,
    port: Int,
    session: Session,
    tunnel: JumpHostProxy?,
    cacheKey: SshSessionKey?,
    sessionRef: AtomicReference<Session?>,
    request: SshExecRequest,
): JsonObject {
    return try {
        runInterruptible(Dispatchers.IO) {
            // 平台判定回填：banner 结论落盘，供**后续**同主机的命令包装判定使用
            // （当次来不及——命令在建连前就已包装好，见 RemotePlatform 注释）。
            // ⚠ runInterruptible 的块非 suspend 上下文，故用 runBlocking 包一下：
            //   写的是一个小 DataStore（毫秒级），且当前已在 IO 线程上。
            runCatching {
                kotlinx.coroutines.runBlocking {
                    RemotePlatformStore(context).put(host, port, RemotePlatform.isWindowsServer(session.serverVersion))
                }
            }
            try {
                val result = runWithEnvFile(
                    session, request.command, request.timeoutMs, request.stdin,
                    request.env, request.envWindows,
                )
                // 主机探针不在这里跑：探针最坏 30s，会吃掉调用方超时预算、丢弃已成功的
                // 命令输出（副作用已发生、模型重试会重复执行）。探针只走显式入口
                // （测试连接）或 AUTO 模式的进工作区自动补一次（独立协程 + 自有会话 +
                // 预算，不占调用方超时，见 WorkspaceRepositoryHelpers）。
                result
            // cancel-guard-ok: runInterruptible 内阻塞调用，取消由外层 catch 处理
            } catch (e: Throwable) {
                ToolErrors.envelopeFor(error = "tool_failed", message = "exec failed: ${e.message ?: "unknown"}")
            } finally {
                sessionRef.set(null)
                finishSshSession(cacheKey, session, tunnel, keepIfAlive = true)
            }
        }
    } catch (e: Throwable) {
        // runInterruptible 在块执行前被取消时，块内 finally 没跑：这里处理，避免会话泄漏。
        // 缓存路径一律失效（取消时通道状态未知，丢弃比复用半死会话安全）。
        sessionRef.set(null)
        finishSshSession(cacheKey, session, tunnel, keepIfAlive = false)
        throw e
    }
}

/**
 * SSH 会话用完的收尾（B-2，缓存与一次性两种路径共用，execOneShot 的 finally 与
 * 外层 catch 都走这里——把分支收敛到一处，避免 execOneShot 圈复杂度超 20）：
 * - 开了缓存：keepIfAlive 且会话还活着就归还（滑动 TTL），否则失效，下次调用重建；
 * - 未开缓存：断开会话并关闭跳板隧道（原地行为不变，close 也包进 runCatching，
 *   避免关闭失败掩盖执行结果）。
 */
private fun finishSshSession(
    cacheKey: SshSessionKey?,
    session: Session,
    tunnel: JumpHostProxy?,
    keepIfAlive: Boolean,
) {
    if (cacheKey == null) {
        runCatching { session.disconnect() }
        runCatching { tunnel?.close() }
        return
    }
    if (keepIfAlive && session.isConnected) sharedSshSessionCache.release(cacheKey, session) else sharedSshSessionCache.invalidate(cacheKey, session)
}

@Suppress("TooGenericExceptionCaught") // JSch and network APIs cross several unchecked/checked failure types; preserve retries without catching cancellation.
internal suspend fun connectSshWithRetry(
    context: Context,
    target: SshConnectTarget,
    timeoutMs: Int,
    initialNetwork: android.net.Network?,
    jump: JumpSpec?,
    onHostKeyChanged: ((PresentedHostKey) -> Unit)? = null,
): SshConnection {
    var attempt = 0
    while (attempt < 2) {
        attempt++
        try {
            // 每次重试重新选网，避免继续绑定已失效的Wi-Fi/蜂窝网络。
            // 探测是 suspend 的（包 runBlocking 会占住 IO 线程且取消不传导），故重试循环
            // 本身要是 suspend；每轮阻塞的 JSch 握手单独包进 runInterruptible。
            val network = if (attempt == 1) initialNetwork else probeNetworkForRetry(context, jump, target.host, target.port)
            return connectSshOnce(context, target, timeoutMs, network, jump, onHostKeyChanged)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: InterruptedException) {
            throw error
        } catch (error: FakeIpResolutionException) {
            // fake-IP 是确定性失败：重试只会白跑一轮 DNS 探测，直接上抛
            // （由 wrapConnectError 转成带原因的明确信封）
            throw error
        } catch (error: Exception) {
            val retryable =
                !isAuthFailure(error.message) && !isHostKeyChange(error.message)
            if (attempt >= 2 || !retryable) throw error
            AppLog.w(TAG_SSH, "ssh handshake attempt $attempt failed, retrying: ${error.message}")
            delay(800)
        }
    }
    throw IllegalStateException("ssh connect failed after retries")
}

/**
 * 单次 SSH 握手（含跳板目标接通）：测连通性每地址只试一次时用；重试循环也走它。
 * 每轮都建新的 JSch（身份与 known_hosts 重新加载，与旧的“两轮共用一个 JSch”等价）。
 */
internal suspend fun connectSshOnce(
    context: Context,
    target: SshConnectTarget,
    timeoutMs: Int,
    network: android.net.Network?,
    jump: JumpSpec?,
    onHostKeyChanged: ((PresentedHostKey) -> Unit)? = null,
): SshConnection {
    val jsch = newJSch(context)
    val resources = runInterruptible(Dispatchers.IO) {
        connectSingleSshAttempt(jsch, target, timeoutMs, network, jump, onHostKeyChanged)
    }
    if (jump != null) {
        connectJumpTarget(resources.session, resources.tunnel, timeoutMs)
    }
    return resources
}

private fun connectSingleSshAttempt(
    jsch: com.jcraft.jsch.JSch,
    target: SshConnectTarget,
    timeoutMs: Int,
    network: android.net.Network?,
    jump: JumpSpec?,
    onHostKeyChanged: ((PresentedHostKey) -> Unit)? = null,
): SshConnection {
    val host = target.host
    val port = target.port
    val user = target.user
    val auth = target.auth
    val extraOptions = target.extraOptions
    val hostKeyAlias = target.hostKeyAlias
    val logicalPort = target.logicalPort
    var tunnel: JumpHostProxy? = null
    var session: com.jcraft.jsch.Session? = null
    var keepResources = false
    try {
        val connected = if (jump != null) {
            val jumpSession = openSshSession(jsch, SshConnectTarget(jump.host, jump.port, jump.user, jump.auth), timeoutMs, network = network)
            val jumpTunnel = JumpHostProxy(jumpSession, 30_000L)
            tunnel = jumpTunnel
            jsch.getSession(user, host, port).also { target ->
                session = target
                val trustHost = hostKeyAlias?.takeIf { it.isNotBlank() } ?: host
                if (trustHost != target.host || port != logicalPort) target.setHostKeyAlias(trustHost)
                if (!auth.password.isNullOrBlank()) target.setPassword(auth.password)
                // 跳板目标主机的密钥校验与直连同一口径：首次信任、变更拒绝
                // （AcceptNewHostKeyRepository；JSch 本身没有 "accept-new"）。
                installHostKeyVerification(jsch, target, logicalPort, onHostKeyChanged)
                target.setConfig(Properties().apply {
                    setProperty("PreferredAuthentications", preferredAuthentications(auth))
                    // Same per-host options as the direct path; trust keys stay protected.
                    applyExtraSshOptions(this, extraOptions, host)
                })
                installSshIdentity(jsch, auth)
                if (!auth.proxyCommand.isNullOrBlank()) {
                    // 跳板与代理命令同时配时跳板优先，代理被忽略（两者都是传输层，
                    // 一个会话只能用一个）：记一条警告，不静默。
                    AppLog.w(TAG_SSH, "proxy command ignored for $host: jump host takes precedence")
                }
                target.serverAliveInterval = sshOptionInt(extraOptions, "ServerAliveInterval") ?: SERVER_ALIVE_INTERVAL_MS
                target.serverAliveCountMax = sshOptionInt(extraOptions, "ServerAliveCountMax") ?: SERVER_ALIVE_COUNT_MAX
                target.setProxy(jumpTunnel)
            }
        } else {
            openSshSession(jsch, target, timeoutMs, network = network, onHostKeyChanged = onHostKeyChanged)
        }
        session = connected
        // 跳板目标的握手在重试循环里单独做（suspend 看门狗），这里只建会话、不连接。
        keepResources = true
        return SshConnection(connected, tunnel)
    } finally {
        if (!keepResources) {
            runCatching { session?.disconnect() }
            runCatching { tunnel?.close() }
        }
    }
}

/**
 * 跳板目标握手 + 看门狗：超时未完成则关闭隧道，逼停可能卡住的握手。
 *
 * 看门狗用协程（delay + launch）而不用裸 Thread：与重试循环同一作用域，握手结束
 * 即取消。失败时收拾本轮建好的会话/隧道，与 connectSingleSshAttempt 的 finally
 * 同一口径（调用方不再重复清理）；取消原样上抛。
 */
private suspend fun connectJumpTarget(
    session: com.jcraft.jsch.Session,
    tunnel: JumpHostProxy?,
    timeoutMs: Int,
) {
    try {
        coroutineScope {
            val watchdog = launch {
                delay(JUMP_HANDSHAKE_TIMEOUT_MS.toLong())
                AppLog.w(TAG_SSH, "jump handshake watchdog fired after ${JUMP_HANDSHAKE_TIMEOUT_MS}ms, aborting tunnel")
                runCatching { tunnel?.close() }
            }
            try {
                runInterruptible(Dispatchers.IO) { session.connect(timeoutMs) }
            } finally {
                watchdog.cancel()
            }
        }
    } catch (e: CancellationException) {
        runCatching { tunnel?.close() }
        runCatching { session.disconnect() }
        throw e
    } catch (e: Exception) {
        runCatching { tunnel?.close() }
        runCatching { session.disconnect() }
        throw e
    }
}

/**
 * Translate JSch connection failures into structured envelopes the LLM can act on. Three
 * distinct branches:
 *   - host_key_changed: server identity differs from known_hosts. Hint to call
 *     ssh_forget_host_key only after explicit user confirmation.
 *   - auth_failed: credentials rejected. Hint to verify with user before retrying so the
 *     model doesn't burn round-trips brute-forcing the same wrong password.
 *   - generic connect_failed: anything else.
 */
/** 是否主机密钥变化错误：命中则不重试（需先 forget host key）。异常文案与 host_key_changed 错误码都识别。 */
internal fun isHostKeyChange(msg: String?): Boolean {
    val m = msg.orEmpty()
    return m.contains("HostKey", ignoreCase = true) ||
        m.contains("host key", ignoreCase = true) ||
        m.contains("host_key_changed", ignoreCase = true) ||
        m.contains("identification has changed", ignoreCase = true) ||
        m.contains("REMOTE HOST IDENTIFICATION", ignoreCase = true)
}

/** 是否认证失败：命中则不重试，避免锁死账户。异常文案与 auth_failed 错误码都识别；终端页、测连通、重试门与 fallback 判定共用同一口径。 */
/**
 * Narrow host-key-change signal that may trigger the opt-in rotation path.
 * [isHostKeyChange] stays broad for error classification; rotation (which
 * replaces trust) requires a confirmed change message.
 */
internal fun isConfirmedHostKeyChange(msg: String?): Boolean {
    val m = msg.orEmpty()
    return m.contains("HostKey has been changed", ignoreCase = true) ||
        m.contains("REMOTE HOST IDENTIFICATION HAS CHANGED", ignoreCase = true) ||
        m.contains("identification has changed", ignoreCase = true) ||
        m.contains("host_key_changed", ignoreCase = true)
}

internal fun isAuthFailure(msg: String?): Boolean {
    val m = msg.orEmpty()
    return m.contains("Auth fail", ignoreCase = true) ||
        m.contains("auth cancel", ignoreCase = true) ||
        m.contains("USERAUTH fail", ignoreCase = true) ||
        m.contains("Authentication failed", ignoreCase = true) ||
        m.contains("Permission denied", ignoreCase = true) ||
        m.contains("auth_failed", ignoreCase = true)
}

internal fun wrapConnectError(host: String, e: Throwable): JsonObject {
    if (e is FakeIpResolutionException) {
        return ToolErrors.envelopeFor(
            error = FAKE_IP_ERROR,
            message = FAKE_IP_ERROR,
            hint = "${e.host} resolved to ${e.fakeIp}, an address from the reserved fake-IP " +
                "range 198.18.0.0/15 — a proxy/VPN on this device is answering DNS for it, and " +
                "SSH from this app does not travel through that VPN, so the virtual address is " +
                "unreachable. Use the server's real IP, or adjust the proxy's split-routing / " +
                "fake-ip rules so this domain resolves normally.",
            extra = ToolErrors.extraOf(
                "host" to e.host,
                "ip" to e.fakeIp,
                "resolution" to "fake_ip_block",
            ),
        )
    }
    val msg = e.message.orEmpty()
    if (isHostKeyChange(msg)) {
        return ToolErrors.envelopeFor(error = "host_key_changed", message = "host_key_changed", hint = "Stored key for $host doesn't match what the server presented. If the user trusts this host (e.g. they just reinstalled it), call ssh_forget_host_key with host=\"$host\" then retry. Do NOT forget the key without explicit user confirmation — a changed key can also indicate an attacker.", extra = ToolErrors.extraOf("host" to host, "raw" to msg))
    }
    if (isAuthFailure(msg)) {
        return ToolErrors.envelopeFor(error = "auth_failed", message = "Authentication failed", hint = "Credentials rejected by $host. Verify the password / private_key / username with the user before retrying — DO NOT keep guessing or you'll lock the account out. If using a private_key, double-check the user passed the FULL PEM contents (including the BEGIN/END markers).", extra = ToolErrors.extraOf("host" to host, "raw" to msg))
    }
    return ToolErrors.envelopeFor(error = "connect_failed", message = "Connection failed", hint = "Check the host/port and retry.", extra = ToolErrors.extraOf("host" to host, "reason" to (msg.ifBlank { e::class.simpleName ?: "unknown" })))
}

/** Rewrite [file] from [lines] via temp file + atomic replace. Caller holds the file lock. */
private fun writeKnownHostsLines(file: File, lines: List<String>) {
    val parent = file.parentFile ?: throw IOException("known_hosts has no parent directory")
    if (!parent.exists() && !parent.mkdirs()) {
        throw IOException("Could not create known_hosts directory ${parent.absolutePath}")
    }
    val temp = File(parent, "${file.name}.tmp-${System.nanoTime()}")
    try {
        FileOutputStream(temp).bufferedWriter(Charsets.UTF_8).use { writer ->
            lines.forEach { writer.appendLine(it) }
        }
        replaceFilePreservingTarget(temp, file)
    } finally {
        if (temp.exists() && !runCatching { temp.delete() }.getOrDefault(false)) {
            AppLog.w(TAG_SSH, "Could not remove temporary known_hosts file ${temp.name}")
        }
    }
}

/** True when a known_hosts line records a key for one of [forms] (comma lists included). */
internal fun knownHostsLineMatches(line: String, forms: Set<String>): Boolean {
    val slot = knownHostsSlot(line) ?: return false
    return slot.first.split(",").any { it in forms }
}

/** [forgetHostKey] 的清理结果：App 与 Vault 两份 known_hosts 各自清掉的条数。 */
internal data class ForgetHostKeyResult(
    val appKnownHostsRemoved: Int,
    val vaultKnownHostsRemoved: Int,
) {
    val totalRemoved: Int get() = appKnownHostsRemoved + vaultKnownHostsRemoved
}

/**
 * Remove stored host keys for [host] from both known_hosts files. The read,
 * filter and rewrite happen inside the per-file lock on the latest on-disk
 * lines, so a concurrent first-use record for another host is preserved.
 * With [port] set, only that endpoint's forms (bare + [host]:port) are
 * removed; without it every form for the host goes (explicit forget tool).
 */
internal fun forgetHostKey(context: Context, host: String, port: Int? = null): ForgetHostKeyResult {
    val forms = if (port == null) null else knownHostsForms(host, port)
    val appRemoved = forgetHostKeyFromFile(knownHostsFile(context), host, forms)
    val vaultFile = File(context.filesDir, "vault_known_hosts")
    val vaultRemoved = if (!vaultFile.exists()) 0 else forgetHostKeyFromFile(vaultFile, host, forms)
    return ForgetHostKeyResult(appRemoved, vaultRemoved)
}

private fun forgetHostKeyFromFile(file: File, host: String, forms: Set<String>?): Int {
    if (!file.exists()) return 0
    synchronized(knownHostsLock(file)) {
        val lines = file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val kept = lines.filterNot { line ->
            if (forms != null) {
                knownHostsLineMatches(line, forms)
            } else {
                val slot = knownHostsSlot(line)
                slot != null && slot.first.split(",").any {
                    it == host || (it.startsWith("[$host]:"))
                }
            }
        }
        val removed = lines.size - kept.size
        if (removed == 0) return 0
        writeKnownHostsLines(file, kept)
        return removed
    }
}

/**
 * Pin [presented] as the trusted key for one logical endpoint, replacing its
 * previous records in the app trust store and clearing the legacy vault
 * store entry. Used by the opt-in rotation path: the retry then verifies
 * against exactly this key instead of trusting whatever answers next.
 */
internal fun pinHostKey(
    context: Context,
    host: String,
    port: Int,
    presented: PresentedHostKey,
): Int {
    val forms = knownHostsForms(host, port)
    val file = knownHostsFile(context)
    var removed = 0
    synchronized(knownHostsLock(file)) {
        val lines = if (file.exists()) {
            file.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        val kept = lines.filterNot { knownHostsLineMatches(it, forms) }
        removed = lines.size - kept.size
        val pinned = forms.map { form -> "$form ${presented.type} ${presented.keyBase64}" }
        writeKnownHostsLines(file, kept + pinned)
    }
    val vaultFile = File(context.filesDir, "vault_known_hosts")
    if (vaultFile.exists()) {
        removed += forgetHostKeyFromFile(vaultFile, host, forms)
    }
    return removed
}
