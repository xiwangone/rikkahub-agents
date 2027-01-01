package me.rerere.workspace.sandbox

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.common.log.AppLogger
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult

/**
 * 控制面 dialect：三档共用同一套会话语义，差异只收在本文件内。
 *
 * - [E2B]：官方控制面，`X-API-Key` 鉴权，`/sandboxes` 路径，
 *   恢复走 `/connect`，创建可带 lifecycle 自动暂停声明。
 * - [QWEN]：千问平台，`Authorization: Bearer` 鉴权，旧版 `/v1/sandbox`
 *   路径，恢复走 `/resume`，暂停接口可能返回 500 但实际已暂停
 *   （须回查状态确认），不支持 lifecycle，靠本地闲置调度暂停。
 * - [CUSTOM]：用户自填 endpoint 的兼容服务，协议同 [E2B]。
 */
enum class SandboxDialect {
    E2B,
    QWEN,
    CUSTOM,
    ;

    companion object {
        fun of(type: SandboxProviderType): SandboxDialect = when (type) {
            SandboxProviderType.E2B -> E2B
            SandboxProviderType.QWEN -> QWEN
            SandboxProviderType.CUSTOM -> CUSTOM
            SandboxProviderType.SELF_HOSTED ->
                throw SandboxConfigException("Self-hosted sandbox does not use the cloud protocol")
        }
    }
}

/**
 * 外部云沙箱适配器（E2B / 千问 / 自定义兼容端点共用实现）。
 *
 * 控制面管会话生命周期（创建/暂停/恢复/终止/状态），envd 数据面管
 * 文件读写与命令执行。创建请求**必传** `network.allowPublicTraffic`
 * （取配置值、默认 false）：不传时部分平台默认公开沙箱端口，这是
 * 必须堵死的坑。envd 鉴权强制 secure，access token 只进请求头。
 *
 * [apiKey] 由调用方在使用时经凭证库解析后传入，只驻留内存：
 * 不落盘、不进日志、不拼进 URL，错误文案里出现也会被脱敏替换；
 * 传输层不跟随重定向，凭据不会被转发到其他主机。
 *
 * 会话丢失（控制面 404）抛 [SandboxLostException] 明示，不自动
 * 新建会话重跑——文件可能已不存在、命令结果未知。
 */
class E2bSandboxProvider(
    private val config: SandboxConfig,
    private val apiKey: String,
    private val transport: SandboxHttpTransport = UrlConnectionSandboxTransport(),
    private val streamTransport: SandboxStreamTransport = UrlConnectionSandboxStreamTransport(),
    private val clock: () -> Long = System::currentTimeMillis,
) : CloudSandboxProvider {
    override val type: SandboxProviderType = config.providerType

    private val dialect: SandboxDialect = SandboxDialect.of(config.providerType)
    private val baseUrl: String = requireSandboxEndpoint(
        config.endpoint ?: when (dialect) {
            SandboxDialect.E2B -> SandboxConfig.E2B_DEFAULT_ENDPOINT
            SandboxDialect.QWEN -> SandboxConfig.QWEN_DEFAULT_ENDPOINT
            SandboxDialect.CUSTOM ->
                throw SandboxConfigException("CUSTOM sandbox requires an endpoint")
        },
    )

    private data class SessionInfo(
        val workspaceId: String,
        @Volatile var state: SandboxSessionState,
        @Volatile var envdAccessToken: String? = null,
        @Volatile var domain: String? = null,
        @Volatile var createdAtMs: Long = 0,
        @Volatile var lastActiveAtMs: Long = 0,
        /** 服务侧闲置到期时刻；0 表示未知（进程重启后接手的既有会话）。 */
        @Volatile var expiresAtMs: Long = 0,
        @Volatile var lastRenewAttemptMs: Long = 0,
    ) {
        /** 正在为终端续期，避免活动回调并发重复 connect。 */
        val renewing = AtomicBoolean(false)
    }

    private val sessions = ConcurrentHashMap<String, SessionInfo>()

    init {
        require(apiKey.isNotBlank()) { "Sandbox API key is blank" }
    }

    override fun createSession(workspaceId: String, config: SandboxConfig): SandboxSession {
        require(config.providerType == type) {
            "Provider $type cannot serve ${config.providerType}"
        }
        val template = config.template
            ?: if (dialect == SandboxDialect.E2B) SandboxConfig.E2B_DEFAULT_TEMPLATE else null
            ?: throw SandboxConfigException("$type sandbox requires a template id")
        val body = buildJsonObject {
            put("templateID", template)
            put("timeout", sandboxCreateTimeoutSeconds(config))
            // envd 鉴权强制 secure：数据面必须带 access token，不开免鉴权通道。
            put("secure", true)
            // 必传：不传时部分平台默认公开端口。取配置值，默认 false。
            putJsonObject("network") {
                put("allowPublicTraffic", config.allowPublicTraffic)
            }
            if (dialect == SandboxDialect.E2B) {
                // 闲置到期由服务侧暂停保文件（而非终止删文件），唤醒自动恢复。
                putJsonObject("lifecycle") {
                    put("onTimeout", "pause")
                    put("autoResume", true)
                }
            }
            putJsonObject("metadata") {
                put("workspaceId", workspaceId)
            }
        }
        val response = controlRequest(
            "POST",
            if (dialect == SandboxDialect.QWEN) "/v1/sandbox" else "/sandboxes",
            body.toString(),
        )
        val json = parseJsonObject(response, "create sandbox")
        val sessionId = json.stringField("sandboxID", "sandboxId", "id")
            ?: throw SandboxApiException(
                response.status,
                "Create sandbox response has no sandbox id: ${redact(response.bodyText()).take(MAX_ERROR_CHARS)}",
            )
        val now = clock()
        val info = SessionInfo(
            workspaceId = workspaceId,
            state = SandboxSessionState.RUNNING,
            envdAccessToken = json.stringField("envdAccessToken"),
            domain = json.stringField("domain"),
            createdAtMs = now,
            lastActiveAtMs = now,
            expiresAtMs = now + sandboxCreateTimeoutSeconds(config) * 1000L,
        )
        sessions[sessionId] = info
        return info.toSession(sessionId)
    }

    override fun pauseSession(sessionId: String): SandboxSession {
        val info = infoOf(sessionId)
        val response = rawControlRequest("POST", "${itemPath(sessionId)}/pause", "{}")
        when {
            response.isSuccess -> Unit
            response.status == HTTP_NOT_FOUND -> throw SandboxLostException(sessionId)
            dialect == SandboxDialect.QWEN && response.status >= HTTP_SERVER_ERROR -> {
                // 千问暂停接口可能返回 500 但实际已暂停：回查状态确认，
                // 确认已暂停才算成功，仍在运行则把原错误明示抛出。
                if (sessionState(sessionId) != SandboxSessionState.PAUSED) {
                    throw apiError(response, "pause sandbox")
                }
            }

            else -> throw apiError(response, "pause sandbox")
        }
        info.state = SandboxSessionState.PAUSED
        info.lastActiveAtMs = clock()
        return info.toSession(sessionId)
    }

    override fun resumeSession(sessionId: String): SandboxSession {
        val info = infoOf(sessionId)
        val path = if (dialect == SandboxDialect.QWEN) {
            "${itemPath(sessionId)}/resume"
        } else {
            "${itemPath(sessionId)}/connect"
        }
        val body = buildJsonObject { put("timeout", sandboxCreateTimeoutSeconds(config)) }
        val response = rawControlRequest("POST", path, body.toString())
        if (response.status == HTTP_NOT_FOUND) throw SandboxLostException(sessionId)
        if (!response.isSuccess) throw apiError(response, "resume sandbox")
        val json = runCatching { parseJsonObject(response, "resume sandbox") }.getOrNull()
        json?.stringField("envdAccessToken")?.let { info.envdAccessToken = it }
        json?.stringField("domain")?.let { info.domain = it }
        info.state = SandboxSessionState.RUNNING
        info.lastActiveAtMs = clock()
        info.expiresAtMs = info.lastActiveAtMs + sandboxCreateTimeoutSeconds(config) * 1000L
        return info.toSession(sessionId)
    }

    override fun terminateSession(sessionId: String) {
        val response = rawControlRequest("DELETE", itemPath(sessionId), null)
        // 已不存在视为已终止（删除工作区时可重复调用）；其余失败明示。
        if (!response.isSuccess && response.status != HTTP_NOT_FOUND) {
            throw apiError(response, "terminate sandbox")
        }
        sessions.remove(sessionId)
    }

    override fun sessionState(sessionId: String): SandboxSessionState {
        val response = rawControlRequest("GET", itemPath(sessionId), null)
        if (response.status == HTTP_NOT_FOUND) {
            sessions[sessionId]?.state = SandboxSessionState.LOST
            return SandboxSessionState.LOST
        }
        if (!response.isSuccess) throw apiError(response, "get sandbox state")
        val json = parseJsonObject(response, "get sandbox state")
        val rawState = json.stringField("state", "status")?.lowercase()
        val state = when (rawState) {
            "running" -> SandboxSessionState.RUNNING
            "paused" -> SandboxSessionState.PAUSED
            "terminated", "stopped", "killed" -> SandboxSessionState.TERMINATED
            "error", "failed" -> SandboxSessionState.LOST
            // 未知/缺失状态不谎报 RUNNING：明示抛错，调用方按失败处理。
            else -> throw SandboxApiException(
                response.status,
                "Unknown sandbox state: ${rawState ?: "(missing)"}",
            )
        }
        val info = infoOf(sessionId)
        info.state = state
        json.stringField("envdAccessToken")?.let { info.envdAccessToken = it }
        json.stringField("domain")?.let { info.domain = it }
        return state
    }

    override fun readFile(sessionId: String, path: String): ByteArray {
        ensureRunning(sessionId)
        val absolute = absoluteSessionPath(path)
        val url = "${envdBaseUrl(sessionId)}/files?path=${urlEncode(absolute)}&username=user"
        val response = envdRequest(sessionId, "GET", url, null, null)
        if (response.status == HTTP_NOT_FOUND) {
            throw IOException("Sandbox file not found: $absolute")
        }
        if (!response.isSuccess) throw apiError(response, "read sandbox file")
        sessions[sessionId]?.lastActiveAtMs = clock()
        return response.body
    }

    override fun writeFile(sessionId: String, path: String, bytes: ByteArray) {
        ensureRunning(sessionId)
        val absolute = absoluteSessionPath(path)
        val url = "${envdBaseUrl(sessionId)}/files?path=${urlEncode(absolute)}&username=user"
        val response = envdRequest(sessionId, "POST", url, bytes, "application/octet-stream")
        if (!response.isSuccess) throw apiError(response, "write sandbox file")
        sessions[sessionId]?.lastActiveAtMs = clock()
    }

    override fun execute(
        sessionId: String,
        command: String,
        cwd: String,
        timeoutMillis: Long,
        stdin: ByteArray?,
        env: Map<String, String>,
    ): WorkspaceCommandResult {
        ensureRunning(sessionId)
        val effectiveCommand = if (stdin != null) wrapStdin(command, stdin) else command
        val requestJson = buildJsonObject {
            putJsonObject("process") {
                put("cmd", "/bin/bash")
                put(
                    "args",
                    kotlinx.serialization.json.buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("-l"))
                        add(kotlinx.serialization.json.JsonPrimitive("-c"))
                        add(kotlinx.serialization.json.JsonPrimitive(effectiveCommand))
                    },
                )
                putJsonObject("envs") {
                    // 公网开启时注入 SANDBOX_HOST（链接 https://<port>-$SANDBOX_HOST），
                    // 关闭时不注入且剔除调用方同名变量，避免陈旧/伪造地址。
                    sandboxCommandEnv(env, config, sessionId, sessions[sessionId]?.domain)
                        .forEach { (name, value) -> put(name, value) }
                }
                put("cwd", absoluteSessionPath(cwd.ifBlank { "." }))
            }
        }
        val framed = encodeConnectEnvelope(requestJson.toString().toByteArray(Charsets.UTF_8))
        val response = try {
            envdRequest(
                sessionId = sessionId,
                method = "POST",
                url = "${envdBaseUrl(sessionId)}/process.Process/Start",
                body = framed,
                contentType = "application/connect+json",
                timeoutMillis = timeoutMillis + ENVD_TIMEOUT_SLACK_MILLIS,
                extraHeaders = mapOf("Connect-Protocol-Version" to "1"),
            )
        } catch (e: IOException) {
            if (isSandboxTimeout(e)) {
                return WorkspaceCommandResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "",
                    timedOut = true,
                )
            }
            throw e
        }
        if (!response.isSuccess) throw apiError(response, "execute sandbox command")
        sessions[sessionId]?.lastActiveAtMs = clock()
        return parseProcessResponse(response.body)
    }

    override fun declarePortMapping(sessionId: String, containerPort: Int): SandboxPortMapping {
        require(containerPort in 1..65535) { "Invalid container port: $containerPort" }
        if (!config.allowPublicTraffic) {
            // 公网开关关闭时只登记声明、不产生公网地址（创建时已必传 false）。
            return SandboxPortMapping(containerPort = containerPort)
        }
        ensureRunning(sessionId)
        // 千问/自定义档 domain 未知时 publicUrl 为空并由上层明示，
        // 不套用 E2B 官方后缀编造链接。
        val host = sandboxPublicHost(config, sessionId, sessions[sessionId]?.domain)
        return SandboxPortMapping(
            containerPort = containerPort,
            publicUrl = host?.let { sandboxPublicUrl(containerPort, it) },
        )
    }


    /** 已有会话的 WorkspaceBackend 视图（文件/命令面走 envd）。 */
    fun backendFor(sessionId: String): WorkspaceBackend =
        CloudSandboxBackend(provider = this, sessionId = sessionId)

    /**
     * 打开交互式终端：会话暂停时先唤醒，丢失时抛 [SandboxLostException]
     * 不自动新建。[reconnectGuard] 在每次按键重连前调用，调用方用它
     * 核对会话仍是当前会话（重置后旧终端不得连到新会话），不通过时
     * 抛 [SandboxLostException] 结束终端。[onActivity] 在终端有输入
     * 或输出时节流回调，供调用方刷新本地闲置计时。
     */
    fun openShell(
        sessionId: String,
        columns: Int,
        rows: Int,
        reconnectGuard: () -> Unit = {},
        onActivity: () -> Unit = {},
    ): SandboxShell = terminal.openShell(sessionId, columns, rows, reconnectGuard, onActivity)

    /** 终端有活动时给服务侧续期，见 [TerminalClient.keepAlive]。 */
    internal fun keepAlive(sessionId: String) = terminal.keepAlive(sessionId)

    private val terminal = TerminalClient()

    /** 云沙箱交互终端的 envd PTY 通道，与控制面/文件面分开维护。 */
    private inner class TerminalClient {
        /**
         * 打开交互式终端：会话暂停时先唤醒，丢失时抛 [SandboxLostException]
         * 不自动新建。[reconnectGuard] 在每次按键重连前调用，调用方用它
         * 核对会话仍是当前会话（重置后旧终端不得连到新会话），不通过时
         * 抛 [SandboxLostException] 结束终端。[onActivity] 在终端有输入
         * 或输出时节流回调，供调用方刷新本地闲置计时。
         */
        fun openShell(
            sessionId: String,
            columns: Int,
            rows: Int,
            reconnectGuard: () -> Unit = {},
            onActivity: () -> Unit = {},
        ): SandboxShell {
            ensureRunning(sessionId)
            val initial = startPty(sessionId, columns, rows)
            return SandboxShell(
                initialPty = initial,
                reconnect = { pid ->
                    reconnectGuard()
                    ensureRunning(sessionId)
                    connectPty(sessionId, pid)
                },
                onActivity = {
                    sessions[sessionId]?.lastActiveAtMs = clock()
                    keepAlive(sessionId)
                    onActivity()
                },
                columns = columns,
                rows = rows,
                clock = clock,
            )
        }

        /**
         * 终端有活动时给服务侧续期：剩余时间不多时在后台 connect 延长
         * 闲置到期，让沙箱在终端闲置后才暂停。只续期正在运行的会话，
         * 不唤醒已被暂停的（先回查状态确认）；续期失败记日志并退避，
         * 不打断终端输入输出。
         */
        internal fun keepAlive(sessionId: String) {
            if (config.idleTimeoutSeconds <= 0) return
            val info = sessions[sessionId] ?: return
            if (!needsRenewal(info) || !info.renewing.compareAndSet(false, true)) return
            Thread({
                try {
                    info.lastRenewAttemptMs = clock()
                    if (sessionState(sessionId) == SandboxSessionState.RUNNING &&
                        needsRenewal(info, checkRetry = false)
                    ) {
                        resumeSession(sessionId)
                    }
                } catch (e: IOException) {
                    AppLogger.w(TAG, "sandbox terminal keep-alive failed for $sessionId: ${e.message}")
                } catch (e: IllegalStateException) {
                    AppLogger.w(TAG, "sandbox terminal keep-alive failed for $sessionId: ${e.message}")
                } finally {
                    info.renewing.set(false)
                }
            }, "sandbox-keep-alive").apply { isDaemon = true }.start()
        }

        /** 到期未知、或剩余不足闲置阈值一半、且距上次尝试已退避够久时才续期。 */
        private fun needsRenewal(info: SessionInfo, checkRetry: Boolean = true): Boolean {
            val now = clock()
            if (checkRetry && now - info.lastRenewAttemptMs < RENEW_RETRY_MS) return false
            if (info.expiresAtMs == 0L) return true
            return info.expiresAtMs - now < config.idleTimeoutSeconds / 2 * 1000L
        }

        /** 启动带 PTY 的登录 shell。之后连接断开时进程继续运行，可用 [connectPty] 接回。 */
        private fun startPty(sessionId: String, columns: Int, rows: Int): SandboxPty {
            val script = "mkdir -p -- \"\$1\" && cd -- \"\$1\"; exec \"\$0\" -i -l"
            val message = buildJsonObject {
                putJsonObject("process") {
                    put("cmd", SHELL)
                    put(
                        "args",
                        kotlinx.serialization.json.buildJsonArray {
                            add(JsonPrimitive("-c"))
                            add(JsonPrimitive(script))
                            add(JsonPrimitive(SHELL))
                            add(JsonPrimitive(SandboxConfig.CLOUD_WORKSPACE_DIR))
                        },
                    )
                    putJsonObject("envs") {
                        sandboxCommandEnv(TERMINAL_ENVS, config, sessionId, sessions[sessionId]?.domain)
                            .forEach { (name, value) -> put(name, value) }
                    }
                }
                putJsonObject("pty") { putSize(columns, rows) }
            }
            return openPty(sessionId, "Start", message, onAbandoned = { it.kill() })
        }

        /** 接回 [pid] 的输出，断开期间的输出已经丢失；进程不存在时抛 [EnvdNotFoundException]。 */
        private fun connectPty(sessionId: String, pid: Int): SandboxPty {
            val message = buildJsonObject { putJsonObject("process") { put("pid", pid) } }
            return openPty(sessionId, "Connect", message, onAbandoned = { it.disconnect() })
        }

        /**
         * 打开事件流并等到进程启动。超时后不能直接断开，否则刚启动的
         * 进程没人管：等它最终打开后交给 [onAbandoned] 收尾。
         */
        private fun openPty(
            sessionId: String,
            method: String,
            message: JsonObject,
            onAbandoned: (SandboxPty) -> Unit,
        ): SandboxPty {
            val opened = CompletableFuture<SandboxPty>()
            Thread({
                // 失败必须回填 future，否则等待方只能等超时；异常原样经 future 抛出。
                runCatching {
                    val response = openEnvdStream(sessionId, method, message)
                    var handedOff = false
                    try {
                        requireStreamSuccess(response, "open sandbox terminal")
                        val pid = readStartedPid(response.input)
                        val pty = EnvdPty(sessionId, pid, response)
                        handedOff = true
                        pty
                    } finally {
                        if (!handedOff) response.close()
                    }
                }.onSuccess { opened.complete(it) }
                    .onFailure { opened.completeExceptionally(it) }
            }, "sandbox-pty-open").apply { isDaemon = true }.start()
            try {
                return opened.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (_: TimeoutException) {
                opened.thenAccept { pty -> runCatching { onAbandoned(pty) } }
                throw SandboxApiException(0, "Timed out waiting for the terminal to start in the sandbox")
            }
        }

        private fun openEnvdStream(
            sessionId: String,
            method: String,
            message: JsonObject,
        ): SandboxStreamResponse {
            val headers = mutableMapOf(
                "Content-Type" to "application/connect+json",
                "Connect-Protocol-Version" to "1",
                "Keepalive-Ping-Interval" to KEEPALIVE_SECONDS.toString(),
                // 避免代理攒够一块压缩数据才转发输出。
                "Accept-Encoding" to "identity",
            )
            sessions[sessionId]?.envdAccessToken?.let { headers["X-Access-Token"] = it }
            return streamTransport.open(
                SandboxHttpRequest(
                    method = "POST",
                    url = "${envdBaseUrl(sessionId)}/process.Process/$method",
                    headers = headers,
                    body = encodeConnectEnvelope(message.toString().toByteArray(Charsets.UTF_8)),
                    // 事件流不限时：终端闲置时长时间无数据，靠 keepalive 帧保活。
                    timeoutMillis = 0,
                ),
            )
        }

        private fun requireStreamSuccess(response: SandboxStreamResponse, what: String) {
            if (response.isSuccess) return
            val buffer = ByteArray(MAX_ERROR_CHARS)
            var read = 0
            while (read < buffer.size) {
                val count = response.input.read(buffer, read, buffer.size - read)
                if (count < 0) break
                read += count
            }
            val detail = buffer.copyOf(read).toString(Charsets.UTF_8)
            if (response.status == HTTP_NOT_FOUND) throw EnvdNotFoundException(redact(detail))
            throw SandboxApiException(
                response.status,
                "Failed to $what (HTTP ${response.status}): ${redact(detail)}",
            )
        }

        /** envd 进程面 unary 调用（SendInput / Update / SendSignal）。 */
        private fun envdRpc(sessionId: String, method: String, message: JsonObject) {
            val response = envdRequest(
                sessionId = sessionId,
                method = "POST",
                url = "${envdBaseUrl(sessionId)}/process.Process/$method",
                body = message.toString().toByteArray(Charsets.UTF_8),
                contentType = "application/json",
                extraHeaders = mapOf("Connect-Protocol-Version" to "1"),
            )
            if (response.isSuccess) return
            val error = runCatching {
                Json.parseToJsonElement(response.bodyText()).jsonObject
            }.getOrNull()
            val code = error?.stringField("code")
            val detail = error?.stringField("message") ?: redact(response.bodyText()).take(MAX_ERROR_CHARS)
            if (response.status == HTTP_NOT_FOUND || code == "not_found") {
                throw EnvdNotFoundException(detail)
            }
            throw SandboxApiException(
                response.status,
                "Failed to $method in sandbox (HTTP ${response.status}): $detail",
            )
        }

        /** 一个 PTY 进程的 envd 连接。 */
        private inner class EnvdPty(
            private val sessionId: String,
            override val pid: Int,
            private val response: SandboxStreamResponse,
        ) : SandboxPty {
            private val process = buildJsonObject { put("pid", pid) }

            override fun readOutput(onOutput: (ByteArray) -> Unit): Int = response.use {
                readUntilExit(response.input) { data ->
                    data["pty"]?.jsonPrimitive?.contentOrNull?.let { encoded ->
                        onOutput(Base64.getDecoder().decode(encoded))
                    }
                }
            }

            override fun write(bytes: ByteArray) {
                envdRpc(sessionId, "SendInput", buildJsonObject {
                    put("process", process)
                    putJsonObject("input") { put("pty", Base64.getEncoder().encodeToString(bytes)) }
                })
            }

            override fun resize(columns: Int, rows: Int) {
                envdRpc(sessionId, "Update", buildJsonObject {
                    put("process", process)
                    putJsonObject("pty") { putSize(columns, rows) }
                })
            }

            override fun kill() {
                try {
                    envdRpc(sessionId, "SendSignal", buildJsonObject {
                        put("process", process)
                        put("signal", "SIGNAL_SIGKILL")
                    })
                } finally {
                    disconnect()
                }
            }

            override fun disconnect() = response.close()
        }
    }

    // ---------- 内部 ----------

    private fun itemPath(sessionId: String): String {
        val collection = if (dialect == SandboxDialect.QWEN) "/v1/sandbox" else "/sandboxes"
        return "$collection/${urlEncode(sessionId)}"
    }

    private fun authHeaders(): Map<String, String> = when (dialect) {
        SandboxDialect.QWEN -> mapOf("Authorization" to "Bearer $apiKey")
        SandboxDialect.E2B, SandboxDialect.CUSTOM -> mapOf("X-API-Key" to apiKey)
    }

    private fun rawControlRequest(
        method: String,
        path: String,
        jsonBody: String?,
    ): SandboxHttpResponse {
        val headers = authHeaders() + ("Content-Type" to "application/json")
        return transport.execute(
            SandboxHttpRequest(
                method = method,
                url = baseUrl + path,
                headers = headers,
                body = jsonBody?.toByteArray(Charsets.UTF_8),
            ),
        )
    }

    private fun controlRequest(
        method: String,
        path: String,
        jsonBody: String?,
    ): SandboxHttpResponse {
        val response = rawControlRequest(method, path, jsonBody)
        if (!response.isSuccess) throw apiError(response, "sandbox control request")
        return response
    }

    private fun envdRequest(
        sessionId: String,
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        timeoutMillis: Long = SandboxHttpRequest.DEFAULT_TIMEOUT_MILLIS,
        extraHeaders: Map<String, String> = emptyMap(),
    ): SandboxHttpResponse {
        val headers = mutableMapOf<String, String>()
        // envd 鉴权：secure 会话必须带 access token，只进请求头。
        sessions[sessionId]?.envdAccessToken?.let { headers["X-Access-Token"] = it }
        contentType?.let { headers["Content-Type"] = it }
        headers.putAll(extraHeaders)
        return transport.execute(
            SandboxHttpRequest(
                method = method,
                url = url,
                headers = headers,
                body = body,
                timeoutMillis = timeoutMillis,
            ),
        )
    }

    private fun envdBaseUrl(sessionId: String): String {
        require(SAFE_SANDBOX_ID_RE.matches(sessionId)) {
            "Invalid sandbox session id: ${sessionId.take(64)}"
        }
        val domain = sessions[sessionId]?.domain
        if (domain != null) {
            require(isValidEnvdDomain(domain)) {
                "Invalid sandbox envd domain: ${domain.take(128)}"
            }
            return "https://$ENVD_PORT-$sessionId.$domain"
        }
        return when {
            dialect == SandboxDialect.CUSTOM -> "$baseUrl/sandboxes/${urlEncode(sessionId)}/envd"
            else -> "https://$ENVD_PORT-$sessionId.$DEFAULT_DOMAIN"
        }
    }

    /**
     * 使用前确保会话运行中：暂停的自动唤醒（文件仍在），丢失的明示抛错
     * 不自动重建。envd token 未知（进程重启后）时经 connect 回取。
     */
    private fun ensureRunning(sessionId: String) {
        when (sessionState(sessionId)) {
            SandboxSessionState.RUNNING -> {
                if (sessions[sessionId]?.envdAccessToken == null && dialect != SandboxDialect.QWEN) {
                    resumeSession(sessionId)
                }
            }

            SandboxSessionState.PAUSED -> resumeSession(sessionId)
            else -> throw SandboxLostException(sessionId)
        }
    }

    private fun infoOf(sessionId: String): SessionInfo =
        sessions.getOrPut(sessionId) {
            SessionInfo(
                workspaceId = "",
                state = SandboxSessionState.CREATING,
                createdAtMs = clock(),
                lastActiveAtMs = clock(),
            )
        }

    private fun SessionInfo.toSession(sessionId: String): SandboxSession = SandboxSession(
        id = sessionId,
        workspaceId = workspaceId,
        state = state,
        createdAtMs = createdAtMs,
        lastActiveAtMs = lastActiveAtMs,
    )

    private fun parseJsonObject(response: SandboxHttpResponse, what: String): JsonObject =
        runCatching { Json.parseToJsonElement(response.bodyText()).jsonObject }
            .getOrElse {
                throw SandboxApiException(
                    response.status,
                    "Invalid $what response: ${redact(response.bodyText()).take(MAX_ERROR_CHARS)}",
                )
            }

    private fun apiError(response: SandboxHttpResponse, what: String): SandboxApiException =
        SandboxApiException(
            response.status,
            "Failed to $what (HTTP ${response.status}): " +
                redact(response.bodyText()).take(MAX_ERROR_CHARS),
        )

    /** 错误文案脱敏：服务若回显请求内容，key 与 token 都不进异常/日志。 */
    private fun redact(text: String): String {
        var result = text.replace(apiKey, "***")
        sessions.values.forEach { info ->
            info.envdAccessToken?.let { result = result.replace(it, "***") }
        }
        return result
    }

    companion object {
        private const val TAG = "E2bSandbox"
        private const val ENVD_PORT = 49983
        private const val DEFAULT_DOMAIN = "e2b.app"
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_SERVER_ERROR = 500
        private const val ENVD_TIMEOUT_SLACK_MILLIS = 30_000L
        private const val MAX_ERROR_CHARS = 300
        private const val SHELL = "/bin/bash"
        private const val KEEPALIVE_SECONDS = 50L
        private const val START_TIMEOUT_SECONDS = 60L
        private const val RENEW_RETRY_MS = 5_000L
        private val SAFE_SANDBOX_ID_RE = Regex("^[A-Za-z0-9._-]{1,128}$")
        private val TERMINAL_ENVS = mapOf(
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
        )
    }
}

private val SAFE_ENVD_DOMAIN_RE = Regex("^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$")

private fun isValidEnvdDomain(domain: String): Boolean {
    if (domain.isBlank() || domain.length > 253 || domain.contains("..")) return false
    if (domain.startsWith('.') || domain.endsWith('.')) return false
    return SAFE_ENVD_DOMAIN_RE.matches(domain)
}

/** PTY 尺寸的 JSON 写法（envd 的 size 对象）。 */
private fun JsonObjectBuilder.putSize(columns: Int, rows: Int) {
    putJsonObject("size") {
        put("cols", columns)
        put("rows", rows)
    }
}

/** 会话内相对路径 → 会话工作目录下的绝对路径，拒绝越界。 */
internal fun absoluteSessionPath(path: String): String {
    val relative = relativeSessionPath(path)
    return if (relative.isEmpty()) {
        SandboxConfig.CLOUD_WORKSPACE_DIR
    } else {
        "${SandboxConfig.CLOUD_WORKSPACE_DIR}/$relative"
    }
}

/**
 * stdin 经 base64 管道喂给命令：envd 进程接口是单向流，客户端 stdin
 * 无法在同一请求里流式送入，改由 shell 侧解码后作为命令的标准输入。
 */
internal fun wrapStdin(command: String, stdin: ByteArray): String {
    val encoded = Base64.getEncoder().encodeToString(stdin)
    return "printf %s '$encoded' | base64 -d | /bin/bash -l -c ${shellQuote(command)}"
}

internal fun shellQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

internal fun urlEncode(raw: String): String =
    URLEncoder.encode(raw, Charsets.UTF_8.name()).replace("+", "%20")

private fun JsonObject.stringField(vararg names: String): String? =
    names.firstNotNullOfOrNull { name ->
        this[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

/** Connect 协议信封：1 字节 flag + 4 字节大端长度 + JSON 载荷。 */
internal fun encodeConnectEnvelope(payload: ByteArray): ByteArray {
    val framed = ByteArray(5 + payload.size)
    framed[0] = 0
    framed[1] = (payload.size ushr 24).toByte()
    framed[2] = (payload.size ushr 16).toByte()
    framed[3] = (payload.size ushr 8).toByte()
    framed[4] = payload.size.toByte()
    payload.copyInto(framed, destinationOffset = 5)
    return framed
}

/**
 * 解析 envd 进程响应：Connect 信封流（start/data/end 事件，stdout/stderr
 * 为 base64）或兼容服务的裸 JSON（stdout/stderr/exitCode 字段）。
 */
internal fun parseProcessResponse(body: ByteArray): WorkspaceCommandResult {
    if (body.isEmpty()) {
        return WorkspaceCommandResult(exitCode = -1, stdout = "", stderr = "empty process response")
    }
    if (body[0] == '{'.code.toByte()) {
        val json = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
        return WorkspaceCommandResult(
            exitCode = json["exitCode"]?.jsonPrimitive?.intOrNull ?: -1,
            stdout = json["stdout"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            stderr = json["stderr"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        )
    }
    val stdout = StringBuilder()
    val stderr = StringBuilder()
    var exitCode = -1
    var offset = 0
    while (offset + 5 <= body.size) {
        val flag = body[offset].toInt() and 0xFF
        val length = ((body[offset + 1].toInt() and 0xFF) shl 24) or
            ((body[offset + 2].toInt() and 0xFF) shl 16) or
            ((body[offset + 3].toInt() and 0xFF) shl 8) or
            (body[offset + 4].toInt() and 0xFF)
        offset += 5
        require(length >= 0 && offset + length <= body.size) { "Invalid envd process frame" }
        val payload = body.copyOfRange(offset, offset + length).toString(Charsets.UTF_8)
        offset += length
        if (payload.isBlank()) continue
        val json = Json.parseToJsonElement(payload).jsonObject
        if (flag and CONNECT_END_STREAM_FLAG != 0) {
            json["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull?.let {
                stderr.append(it)
            }
            continue
        }
        val event = json["event"]?.jsonObject ?: continue
        event["data"]?.jsonObject?.let { data ->
            data["stdout"]?.jsonPrimitive?.contentOrNull?.let {
                stdout.append(String(Base64.getDecoder().decode(it), Charsets.UTF_8))
            }
            data["stderr"]?.jsonPrimitive?.contentOrNull?.let {
                stderr.append(String(Base64.getDecoder().decode(it), Charsets.UTF_8))
            }
        }
        event["end"]?.jsonObject?.let { end ->
            exitCode = end["exitCode"]?.jsonPrimitive?.intOrNull ?: exitCode
            end["error"]?.jsonPrimitive?.contentOrNull?.let { stderr.append(it) }
        }
    }
    return WorkspaceCommandResult(
        exitCode = exitCode,
        stdout = stdout.toString(),
        stderr = stderr.toString(),
    )
}

private const val CONNECT_END_STREAM_FLAG = 0x02
private const val MAX_ENVD_MESSAGE_BYTES = 16 * 1024 * 1024

/** 事件流总是以进程的 pid 开头。 */
internal fun readStartedPid(input: InputStream): Int {
    while (true) {
        val message = readEnvdMessage(input)
            ?: throw IOException("Sandbox did not start the terminal")
        val start = message["event"]?.jsonObject?.get("start")?.jsonObject ?: continue
        return start["pid"]?.jsonPrimitive?.intOrNull ?: 0
    }
}

/** 读事件流到进程退出，返回退出码；流先结束（断开/暂停）时抛 [IOException]。 */
internal fun readUntilExit(input: InputStream, onData: (JsonObject) -> Unit): Int {
    var exitCode: Int? = null
    while (true) {
        val event = (readEnvdMessage(input) ?: break)["event"]?.jsonObject ?: continue
        event["data"]?.let { onData(it.jsonObject) }
        // proto3 的 JSON 省略零值：没有 exitCode 就是 0。
        event["end"]?.let { exitCode = it.jsonObject["exitCode"]?.jsonPrimitive?.intOrNull ?: 0 }
    }
    return exitCode
        ?: throw IOException("Sandbox closed the connection before the terminal finished")
}

/** 读一帧流式消息；结束帧返回 null，其中带错误时抛出（not_found 单独区分）。 */
internal fun readEnvdMessage(input: InputStream): JsonObject? {
    val header = ByteArray(5)
    readFully(input, header)
    val flags = header[0].toInt() and 0xFF
    val size = ((header[1].toInt() and 0xFF) shl 24) or
        ((header[2].toInt() and 0xFF) shl 16) or
        ((header[3].toInt() and 0xFF) shl 8) or
        (header[4].toInt() and 0xFF)
    if (size !in 0..MAX_ENVD_MESSAGE_BYTES) {
        throw IOException("Unexpected response from the sandbox")
    }
    val payload = ByteArray(size)
    readFully(input, payload)
    val message = Json.parseToJsonElement(payload.toString(Charsets.UTF_8)).jsonObject
    if (flags and CONNECT_END_STREAM_FLAG == 0) return message
    message["error"]?.jsonObject?.let { error ->
        val code = error.stringField("code")
        val detail = error.stringField("message") ?: code
        if (code == "not_found") throw EnvdNotFoundException(detail.orEmpty())
        throw IOException("Sandbox terminal failed: ${detail ?: "unknown error"}")
    }
    return null
}

private fun readFully(input: InputStream, buffer: ByteArray) {
    var offset = 0
    while (offset < buffer.size) {
        val count = input.read(buffer, offset, buffer.size - offset)
        if (count < 0) {
            throw IOException("Lost the connection to the sandbox. The terminal may still be running")
        }
        offset += count
    }
}

/** 创建/恢复时传给服务侧的会话超时秒数：闲置阈值优先，无闲置暂停时给一小时。 */
internal fun sandboxCreateTimeoutSeconds(config: SandboxConfig): Int =
    if (config.idleTimeoutSeconds > 0) {
        config.idleTimeoutSeconds.coerceAtLeast(60)
    } else {
        3600
    }

internal fun isSandboxTimeout(e: Throwable): Boolean {
    var current: Throwable? = e
    while (current != null) {
        if (current is SocketTimeoutException) return true
        current = current.cause
    }
    return false
}
