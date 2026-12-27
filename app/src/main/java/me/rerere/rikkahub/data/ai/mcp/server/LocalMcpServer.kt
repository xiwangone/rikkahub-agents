package me.rerere.rikkahub.data.ai.mcp.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.charset
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolApprovalPreparation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.local.ACP_SUBAGENT_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.local.acpStripSnapshotFields
import me.rerere.rikkahub.data.ai.tools.hardlineSupportsTool
import me.rerere.rikkahub.utils.isBindAvailable
import me.rerere.rikkahub.utils.isRemoteHostAllowed
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.UUID

/**
 * MCP 请求体上限：1 MB（1 * 1024 * 1024 字节）。JSON-RPC 单请求超过该值
 * 直接拒绝，避免无界读体占用内存。
 */
internal const val MCP_MAX_REQUEST_BODY_BYTES = 1L * 1024 * 1024

/**
 * 按上限读完通道并解码：累计超过 [maxBytes] 返回 null（调用方回 413），
 * 不把整段读进内存。
 */
internal suspend fun readCappedText(channel: ByteReadChannel, charset: Charset, maxBytes: Long): String? {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var totalBytes = 0L
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break
        totalBytes += read
        if (totalBytes > maxBytes) return null
        output.write(buffer, 0, read)
    }
    return String(output.toByteArray(), charset)
}

/**
 * 本地 MCP Server（Streamable HTTP，单 POST 端点）。
 *
 * 监听 127.0.0.1，作为 Backend serve `[[plugins]]` type="http" 的工具源：
 * `initialize` / `notifications/initialized` / `tools/list` / `tools/call` / `ping`。
 * 工具执行走 [LocalToolRegistry] + [LocalApprovalBridge]（审批在 App 进程内）。
 */
class LocalMcpServer(
    private val port: Int,
    private val registry: LocalToolRegistry,
    private val approvalBridge: LocalApprovalBridge,
    /** 监听地址：127.0.0.1（默认，仅本机）或 0.0.0.0（对外） */
    private val host: String = HOST,
    /** 访问令牌提供者：非空则要求 Authorization: Bearer <token>；每次请求解析，支持凭证轮换 */
    private val authTokenProvider: (suspend () -> String?)? = null,
    /** 允许访问的来源网段白名单（CIDR，逗号分隔；空 = 不限制） */
    private val allowedNetworks: String = "",
) {

    private companion object {
        const val HOST = "127.0.0.1"
        const val PROTOCOL_VERSION = "2024-11-05"
        const val SERVER_NAME = "Yao"
        const val SESSION_HEADER = "Mcp-Session-Id"
    }

    @Volatile
    private var engine: io.ktor.server.engine.EmbeddedServer<*, *>? = null

    fun start() {
        if (engine != null) return
        // 与引擎同语义预检：端口被占时给出受控失败（调用方已接住并写入 state.error），
        // 不让 BindException 抛在引擎自己的协程里变成启动即崩
        if (!isBindAvailable(port, host)) {
            throw IllegalStateException("mcp server $host:$port unavailable (port in use?)")
        }
        val server = embeddedServer(CIO, port = port, host = host, module = { mcpModule() })
        server.start(wait = false)
        engine = server
    }

    fun stop() {
        engine?.stop(500, 1000)
        engine = null
    }

    private fun Application.mcpModule() {
        routing {
            post("/") {
                // 0) 网段白名单：allowedNetworks 为空 = 不限制
                // 双栈下 IPv4 来源可能带 ::ffff: 前缀，展示与判定统一归一为 IPv4。
                val remoteHost = call.request.local.remoteHost
                    .removePrefix("::ffff:").removePrefix("::FFFF:")
                if (!isRemoteHostAllowed(remoteHost, allowedNetworks)) {
                    call.respondText(
                        "network not allowed: $remoteHost",
                        ContentType.Text.Plain,
                        HttpStatusCode.Forbidden,
                    )
                    return@post
                }
                // 1) 访问令牌：authTokenRef 非空时强制校验（每次请求解析，支持凭证轮换）
                val expectedToken = authTokenProvider?.invoke()
                if (authTokenProvider != null) {
                    // 令牌已启用但解析失败（null/空白，如凭证解析临时出错）：必须拒绝而非跳过，
                    // 否则等于对绑定了鉴权的（尤其 0.0.0.0）主机 fail-open。
                    if (expectedToken.isNullOrBlank()) {
                        call.respondText(
                            "server access token unavailable",
                            ContentType.Text.Plain,
                            HttpStatusCode.ServiceUnavailable,
                        )
                        return@post
                    }
                    val provided =
                        call.request.headers["Authorization"]?.let {
                            if (it.startsWith("Bearer ", ignoreCase = true)) it.substring(7).trim() else it.trim()
                        }
                    if (provided.isNullOrBlank() ||
                        !MessageDigest.isEqual(provided.toByteArray(), expectedToken.toByteArray())
                    ) {
                        call.respondText(
                            "invalid or missing access token",
                            ContentType.Text.Plain,
                            HttpStatusCode.Unauthorized,
                        )
                        return@post
                    }
                }
                // 2) 请求体上限：先看 Content-Length 快速拒绝，再按上限流式读；
                //    无 Content-Length 的分块体同样受限，超限返回 413。
                val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (contentLength != null && contentLength > MCP_MAX_REQUEST_BODY_BYTES) {
                    call.respondText(
                        "request body too large",
                        ContentType.Text.Plain,
                        HttpStatusCode.PayloadTooLarge,
                    )
                    return@post
                }
                val charset = call.request.contentType().charset() ?: Charsets.UTF_8
                val raw = readCappedText(call.receiveChannel(), charset, MCP_MAX_REQUEST_BODY_BYTES)
                if (raw == null) {
                    call.respondText(
                        "request body too large",
                        ContentType.Text.Plain,
                        HttpStatusCode.PayloadTooLarge,
                    )
                    return@post
                }
                val (responseBody, sessionId) = dispatch(raw, remoteHost)
                if (responseBody == null) {
                    call.respond(HttpStatusCode.NoContent)
                } else {
                    if (sessionId != null) {
                        call.response.headers.append(SESSION_HEADER, sessionId)
                    }
                    call.respondText(responseBody, ContentType.Application.Json)
                }
            }
        }
    }

    private suspend fun dispatch(raw: String, remoteHost: String): Pair<String?, String?> {
        val request = runCatching {
            McpJson.json.decodeFromString<McpJsonRpcRequest>(raw)
        }.getOrNull()
        if (request == null) {
            return respond(
                id = null,
                error = McpError(McpErrorCodes.PARSE_ERROR, "Parse error: invalid JSON-RPC payload"),
            ) to null
        }
        val id = request.id
        return when (request.method) {
            "initialize" -> {
                val result = buildJsonObject {
                    put("protocolVersion", PROTOCOL_VERSION)
                    put("capabilities", buildJsonObject {
                        put("tools", buildJsonObject { put("listChanged", false) })
                    })
                    put("serverInfo", buildJsonObject {
                        put("name", SERVER_NAME)
                        put("version", "1.0.0")
                    })
                }
                respond(id, result) to "mcp-${System.currentTimeMillis()}"
            }
            "notifications/initialized" -> null to null
            "ping" -> respond(id, buildJsonObject {}) to null
            "tools/list" -> {
                val result = buildJsonObject {
                    put("tools", JsonArray(LocalMcpHardlineGuard.toolsForListing(registry.all()).map { it.toMcpToolDefinition() }))
                }
                respond(id, result) to null
            }
            "tools/call" -> {
                val params = request.params?.jsonObject
                val toolName = params?.get("name")?.jsonPrimitive?.contentOrNull
                val arguments = params?.get("arguments")?.jsonObject ?: JsonObject(emptyMap())
                val tool = toolName?.let { registry.get(it) }
                if (tool == null) {
                    respond(
                        id,
                        error = McpError(McpErrorCodes.METHOD_NOT_FOUND, "Unknown tool: $toolName"),
                    ) to null
                } else {
                    // 请求 id 缺省时生成唯一 id：审批登记按 id 索引，固定缺省值会让
                    // 并发调用互相覆盖。
                    val requestId = id?.toString() ?: "mcp-call-${UUID.randomUUID()}"
                    respond(id, executeCall(tool, arguments, requestId, remoteHost)) to null
                }
            }
            else -> {
                respond(
                    id,
                    error = McpError(McpErrorCodes.METHOD_NOT_FOUND, "Method not found: ${request.method}"),
                ) to null
            }
        }
    }

    private suspend fun executeCall(
        tool: Tool,
        arguments: JsonObject,
        requestId: String,
        remoteHost: String,
    ): JsonObject {
        // Freeze approval-bound arguments first, exactly as the chat
        // loop does: tools whose approval binds a resolved destination
        // (saved-host identity, configured command) must show and
        // execute the same values on this surface too, not resolve
        // them again after the approval tap.
        // External callers never author approval snapshot fields: on
        // this surface a pre-filled acp_subagent destination (including
        // cwd_frozen/model_frozen and the prepared marker) is stripped
        // and re-frozen from the current configuration, so the
        // notification summary and execution bind to the same values.
        val callerArguments = if (tool.name == ACP_SUBAGENT_TOOL_NAME) {
            acpStripSnapshotFields(arguments)
        } else {
            arguments
        }
        val effectiveArguments = when (val preparation = tool.prepareForApproval(callerArguments)) {
            is ToolApprovalPreparation.Failed -> return errorContent(
                preparation.output.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n") { it.text }
                    .ifBlank { "tool arguments could not be prepared for approval" },
            )
            is ToolApprovalPreparation.Prepared ->
                preparation.input as? JsonObject ?: callerArguments
        }
        // Hardline floor first: a standing YOLO / always-allow grant or a tapped
        // approval must not execute a blocked command through this direct surface.
        LocalMcpHardlineGuard.refusalReason(tool, effectiveArguments)?.let { reason ->
            return errorContent("command blocked by hardline policy: $reason")
        }
        val approved = approvalBridge.requireApproval(tool, effectiveArguments, requestId, remoteHost)
        if (!approved) {
            return errorContent("tool rejected by user (approval not granted)")
        }
        return try {
            val parts = tool.execute(effectiveArguments)
            buildJsonObject {
                put("content", JsonArray(parts.map { it.toMcpContent() }))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errorContent("tool execution failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun errorContent(text: String): JsonObject = buildJsonObject {
        put("isError", true)
        put("content", JsonArray(listOf(buildJsonObject {
            put("type", "text")
            put("text", text)
        })))
    }

    private fun respond(id: JsonElement?, result: JsonElement? = null, error: McpError? = null): String =
        McpJson.json.encodeToString(
            McpJsonRpcResponse(jsonrpc = "2.0", id = id, result = result, error = error)
        )
}

/**
 * Hardline floor for the local MCP direct-execution surface. Command-shaped
 * tools are checked before approval; a command-shaped tool the guard does not
 * understand is hidden from tools/list and refused at tools/call, so an
 * uninspected command path cannot be reached by naming it directly.
 */
internal object LocalMcpHardlineGuard {
    private val commandArgumentNames = setOf("command", "commands", "executable")
    private val directCommandTools = setOf(
        "termux_run_command",
        "termux_session_start",
        "termux_session_send",
        "ssh_exec",
        "ssh_exec_saved",
        "shizuku_exec",
        "workspace_shell",
        "workspace_run_background",
        "vault_ssh_exec",
        "browser_eval_js",
    )

    private fun requiresGuard(tool: Tool): Boolean {
        if (tool.name in directCommandTools) return true
        val properties = (tool.parameters() as? InputSchema.Obj)?.properties ?: return false
        return properties.keys.any { it in commandArgumentNames }
    }

    fun toolsForListing(tools: Collection<Tool>): List<Tool> =
        tools.filter { tool -> !requiresGuard(tool) || hardlineSupportsTool(tool.name) }

    fun refusalReason(tool: Tool, arguments: JsonObject): String? {
        if (!requiresGuard(tool)) return null
        if (!hardlineSupportsTool(tool.name)) {
            return "command tool has no hardline guard"
        }
        return HardlineCommandGuard.checkToolParsed(tool.name, arguments)
    }
}
