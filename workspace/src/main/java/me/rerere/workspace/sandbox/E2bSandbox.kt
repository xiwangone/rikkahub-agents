package me.rerere.workspace.sandbox

import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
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
        var state: SandboxSessionState,
        var envdAccessToken: String? = null,
        var domain: String? = null,
        var createdAtMs: Long = 0,
        var lastActiveAtMs: Long = 0,
    )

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
        val response = controlRequest("POST", collectionPath(), body.toString())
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
        val state = when (json.stringField("state", "status")?.lowercase()) {
            "running" -> SandboxSessionState.RUNNING
            "paused" -> SandboxSessionState.PAUSED
            else -> SandboxSessionState.RUNNING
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
        touch(sessionId)
        return response.body
    }

    override fun writeFile(sessionId: String, path: String, bytes: ByteArray) {
        ensureRunning(sessionId)
        val absolute = absoluteSessionPath(path)
        val url = "${envdBaseUrl(sessionId)}/files?path=${urlEncode(absolute)}&username=user"
        val response = envdRequest(sessionId, "POST", url, bytes, "application/octet-stream")
        if (!response.isSuccess) throw apiError(response, "write sandbox file")
        touch(sessionId)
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
        touch(sessionId)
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

    // ---------- 内部 ----------

    private fun collectionPath(): String =
        if (dialect == SandboxDialect.QWEN) "/v1/sandbox" else "/sandboxes"

    private fun itemPath(sessionId: String): String = "${collectionPath()}/${urlEncode(sessionId)}"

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
        val domain = sessions[sessionId]?.domain
        return when {
            domain != null -> "https://$ENVD_PORT-$sessionId.$domain"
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

    private fun touch(sessionId: String) {
        sessions[sessionId]?.lastActiveAtMs = clock()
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
        private const val ENVD_PORT = 49983
        private const val DEFAULT_DOMAIN = "e2b.app"
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_SERVER_ERROR = 500
        private const val ENVD_TIMEOUT_SLACK_MILLIS = 30_000L
        private const val MAX_ERROR_CHARS = 300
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
