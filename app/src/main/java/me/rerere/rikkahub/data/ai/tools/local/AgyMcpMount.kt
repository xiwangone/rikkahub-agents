package me.rerere.rikkahub.data.ai.tools.local

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.vault.CredentialMeta
import me.rerere.rikkahub.data.vault.CredentialVaultRepository

private const val TAG_AGY_MCP = "AgyMcpMount"
private const val AGY_MCP_MAX_BODY_BYTES = 256 * 1024
private const val AGY_MCP_MAX_HEAD_BYTES = 16 * 1024
private const val AGY_MCP_MEMORY_LIMIT = 20
private const val AGY_MCP_VAULT_LIMIT = 50
private const val AGY_MCP_TEXT_CAP = 12_000
private const val AGY_MCP_MAX_CONCURRENT = 8

/**
 * MCP mount for the external-agent client: the app offers its memory and
 * credential catalogue to the agent over the agent's supported MCP
 * extension mechanism. The agent loop, tools and context stay the agent's;
 * this surface is read-only. Memory search returns matching entries.
 * Credential tools return names, references and usage-posture summaries
 * only: values are never decrypted here, never enter MCP responses, and
 * stay behind the existing approval and session-authorization paths.
 * The endpoint exists only while a client session is open and the user
 * has enabled the mount; every request needs the per-session token.
 */

/** Tool implementations behind the MCP surface; text results, capped. */
internal interface AgyMcpTools {
    suspend fun memorySearch(query: String, limit: Int): String
    suspend fun vaultList(query: String): String
    suspend fun vaultDescribe(name: String): String
}

/** MCP `mcpServers` entry offered to the agent in session params. */
internal fun agyMcpServersEntry(url: String, token: String): JsonObject =
    buildJsonObject {
        put("name", "yao")
        put("type", "http")
        put("url", url)
        put(
            "headers",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("name", "Authorization")
                        put("value", "Bearer $token")
                    },
                ),
            ),
        )
    }

/** Manual configuration fallback for hosts reached outside a session. */
internal fun agyMcpConfigSnippet(url: String): String =
    "agy mcp add --type http --header \"Authorization: Bearer <session-token>\" yao $url"

/** Handle one MCP JSON-RPC message; null for notifications. */
internal suspend fun agyMcpHandle(request: JsonObject, tools: AgyMcpTools): JsonObject? {
    val rawId: JsonElement = request["id"] ?: return null
    if (!agyMcpValidRequestId(rawId)) return agyMcpError(JsonNull, -32600, "invalid request id")
    val id = rawId
    val version = request["jsonrpc"] as? JsonPrimitive
    if (version?.isString != true || version.content != "2.0") {
        return agyMcpError(id, -32600, "invalid JSON-RPC version")
    }
    val methodValue = request["method"] as? JsonPrimitive
    if (methodValue?.isString != true || methodValue.content.isBlank()) {
        return agyMcpError(id, -32600, "missing method")
    }
    val method = methodValue.content
    val params = when (val rawParams = request["params"]) {
        null -> JsonObject(emptyMap())
        is JsonObject -> rawParams
        else -> return agyMcpError(id, -32602, "params must be an object")
    }
    val outcome = runCatching {
        when (method) {
            "initialize" -> agyMcpResult(
                id,
                buildJsonObject {
                    put("protocolVersion", params.optString("protocolVersion") ?: "2025-03-26")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                    put(
                        "serverInfo",
                        buildJsonObject {
                            put("name", "yao")
                            put("version", "1")
                        },
                    )
                    put(
                        "instructions",
                        "Read-only memory search and credential catalogue. " +
                            "Credential values are never returned; use the \$\$name reference " +
                            "with the app's approval flow to inject a value.",
                    )
                },
            )
            "ping" -> agyMcpResult(id, buildJsonObject {})
            "tools/list" -> agyMcpResult(
                id,
                buildJsonObject { put("tools", agyMcpToolDefinitions()) },
            )
            "tools/call" -> agyMcpCallTool(id, params, tools)
            else -> agyMcpError(id, -32601, "method not found: $method")
        }
    }
    return outcome.getOrElse { e ->
        if (e is CancellationException) throw e
        AppLog.w(TAG_AGY_MCP, "tool call failed: ${e.javaClass.simpleName}")
        agyMcpError(id, -32603, "internal error")
    }
}
private suspend fun agyMcpCallTool(
    id: JsonElement,
    params: JsonObject,
    tools: AgyMcpTools,
): JsonObject {
    val nameValue = params["name"] as? JsonPrimitive
    if (nameValue?.isString != true || nameValue.content.isBlank()) {
        return agyMcpError(id, -32602, "missing tool name")
    }
    val args = when (val rawArguments = params["arguments"]) {
        null -> JsonObject(emptyMap())
        is JsonObject -> rawArguments
        else -> return agyMcpError(id, -32602, "arguments must be an object")
    }
    return agyMcpDispatchTool(id, nameValue.content, args, tools)
}

private fun agyMcpOptionalString(args: JsonObject, key: String): String? {
    val primitive = args[key] as? JsonPrimitive ?: return null
    return primitive.takeIf { it.isString }?.content
}

/** Parsed `limit` argument; null when present but not an integer. */
private fun agyMcpMemoryLimit(args: JsonObject): Int? {
    val rawLimit = args["limit"] ?: return 10
    val primitive = rawLimit as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.intOrNull?.coerceIn(1, AGY_MCP_MEMORY_LIMIT)
}

private fun agyMcpTextResult(id: JsonElement, text: String): JsonObject = agyMcpResult(
    id,
    buildJsonObject {
        put(
            "content",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", text.take(AGY_MCP_TEXT_CAP))
                    },
                ),
            ),
        )
        put("isError", false)
    },
)

private suspend fun agyMcpDispatchTool(
    id: JsonElement,
    name: String,
    args: JsonObject,
    tools: AgyMcpTools,
): JsonObject {
    val text = when (name) {
        "memory_search" -> {
            val query = agyMcpOptionalString(args, "query")
                ?: return agyMcpError(id, -32602, "memory_search requires a string query")
            val limit = agyMcpMemoryLimit(args)
                ?: return agyMcpError(id, -32602, "limit must be an integer")
            tools.memorySearch(query, limit)
        }
        "vault_list" -> {
            val query = if (args["query"] == null) "" else agyMcpOptionalString(args, "query")
                ?: return agyMcpError(id, -32602, "query must be a string")
            tools.vaultList(query)
        }
        "vault_describe" -> {
            val credentialName = agyMcpOptionalString(args, "name")
                ?: return agyMcpError(id, -32602, "vault_describe requires a string name")
            if (credentialName.isBlank()) return agyMcpError(id, -32602, "name must not be blank")
            tools.vaultDescribe(credentialName)
        }
        else -> return agyMcpError(id, -32602, "unknown tool: $name")
    }
    return agyMcpTextResult(id, text)
}

private fun agyMcpToolDefinitions(): JsonArray = JsonArray(
    listOf(
        agyMcpTool(
            "memory_search",
            "Search the user's stored memories (read-only). Returns matching entries with tier.",
            listOf("query" to "string", "limit" to "integer"),
            required = listOf("query"),
        ),
        agyMcpTool(
            "vault_list",
            "List credential catalogue entries matching a query: name, type, group, " +
                "description and usage posture. Values are never returned.",
            listOf("query" to "string"),
            required = emptyList(),
        ),
        agyMcpTool(
            "vault_describe",
            "Describe one credential by name: reference, type, endpoint and injection " +
                "posture summary. The value is never returned.",
            listOf("name" to "string"),
            required = listOf("name"),
        ),
    ),
)

private fun agyMcpTool(
    name: String,
    description: String,
    properties: List<Pair<String, String>>,
    required: List<String>,
): JsonObject = buildJsonObject {
    put("name", name)
    put("description", description)
    put(
        "inputSchema",
        buildJsonObject {
            put("type", "object")
            put(
                "properties",
                buildJsonObject {
                    properties.forEach { (key, type) ->
                        put(key, buildJsonObject { put("type", type) })
                    }
                },
            )
            put("required", JsonArray(required.map { JsonPrimitive(it) }))
        },
    )
}

private fun agyMcpResult(id: JsonElement, result: JsonObject): JsonObject =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

private fun agyMcpError(id: JsonElement, code: Int, message: String): JsonObject =
    buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
            },
        )
    }

private fun agyMcpValidRequestId(id: JsonElement): Boolean {
    val primitive = id as? JsonPrimitive ?: return false
    return primitive.isString || primitive.intOrNull != null || primitive.longOrNull != null
}

/**
 * Read-only tool provider over the app repositories. Credential summaries
 * are built from catalogue fields and whitelisted posture metadata only;
 * account-like identifiers and the encrypted value are never read out.
 */
internal class AgyMcpToolProvider(
    private val memoryRepository: MemoryRepository,
    private val vaultRepository: CredentialVaultRepository,
) : AgyMcpTools {
    override suspend fun memorySearch(query: String, limit: Int): String {
        val needle = query.trim()
        if (needle.isEmpty()) return "query is empty"
        val global = memoryRepository.getGlobalMemories()
        val hits = global.filter { it.content.contains(needle, ignoreCase = true) }
            .take(limit.coerceIn(1, AGY_MCP_MEMORY_LIMIT))
        if (hits.isEmpty()) return "no memories match"
        return hits.joinToString("\n") { "- [${it.tier}] ${it.content}" }
    }

    override suspend fun vaultList(query: String): String {
        val needle = query.trim()
        val entries = vaultRepository.getAll()
            .filter { !agyMcpIsTrashed(it.metaJson) }
            .filter {
                needle.isEmpty() ||
                    it.name.contains(needle, ignoreCase = true) ||
                    it.description.contains(needle, ignoreCase = true) ||
                    it.type.contains(needle, ignoreCase = true) ||
                    it.grp.contains(needle, ignoreCase = true)
            }
            .take(AGY_MCP_VAULT_LIMIT)
        if (entries.isEmpty()) return "no credentials match"
        return entries.joinToString("\n") { entry ->
            "- \$\$${entry.name} type=${entry.type.ifBlank { "unknown" }} " +
                "group=${entry.grp} ${entry.description}".trim()
        }
    }

    override suspend fun vaultDescribe(name: String): String {
        val entry = vaultRepository.getByName(name.trim())
            ?: return "no credential named ${name.trim()}"
        if (agyMcpIsTrashed(entry.metaJson)) return "no credential named ${name.trim()}"
        val meta = CredentialMeta.decode(entry.metaJson)
        val posture = AGY_MCP_POSTURE_KEYS.mapNotNull { key ->
            meta[key]?.takeIf { it.isNotBlank() }?.let { "$key=$it" }
        }
        return buildString {
            appendLine("reference: \$\$${entry.name}")
            appendLine("type: ${entry.type.ifBlank { "unknown" }}")
            appendLine("group: ${entry.grp}")
            if (entry.description.isNotBlank()) appendLine("description: ${entry.description}")
            if (posture.isNotEmpty()) appendLine("posture: ${posture.joinToString(", ")}")
            append("value: not exposed over MCP; injection needs app approval")
        }
    }
}

private val AGY_MCP_POSTURE_KEYS = listOf(
    "endpoint", "path", "header", "prefix", "query_param",
    "preset_id", "posture_name", "posture_mode", "sign_profile",
    "field_names",
)

internal fun agyMcpIsTrashed(metaJson: String): Boolean =
    CredentialMeta.decode(metaJson)["trashed_at"]?.isNotBlank() == true

/**
 * Minimal streamable-HTTP MCP endpoint for one client session. Binds
 * loopback unless the direct channel needs LAN reachability; the
 * per-session bearer token is required either way and compared in
 * constant time. Request and response bodies are never logged.
 */
internal class AgyMcpHttpServer(
    private val tools: AgyMcpTools,
    bindAddress: InetAddress = InetAddress.getByName("127.0.0.1"),
) {
    val token: String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    // Bind one concrete address (loopback, or the LAN/tailnet address
    // the direct-channel agent will dial) instead of every interface:
    // 0.0.0.0 would also expose the endpoint on unrelated networks.
    private val socket = ServerSocket(0, 16, bindAddress)
    val port: Int get() = socket.localPort
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = java.util.concurrent.Semaphore(AGY_MCP_MAX_CONCURRENT)
    private val activeClients = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    fun start() {
        scope.launch {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: java.io.IOException) {
                    if (!socket.isClosed) {
                        AppLog.w(TAG_AGY_MCP, "accept failed: ${e.javaClass.simpleName}")
                    }
                    break
                }
                if (!inFlight.tryAcquire()) {
                    // Bounded concurrency: excess connections are refused
                    // visibly instead of queueing unbounded coroutines.
                    runCatching {
                        client.getOutputStream().write(
                            (
                                "HTTP/1.1 503 Service Unavailable\r\n" +
                                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.UTF_8),
                        )
                    }
                    runCatching { client.close() }
                    continue
                }
                activeClients.add(client)
                launch {
                    try {
                        handle(client)
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        throw error
                    } catch (error: java.io.IOException) {
                        // Client disconnect, read timeout, or close() shutting
                        // the socket mid-read are normal connection lifecycles,
                        // not server failures: they must not escape uncaught.
                        if (!socket.isClosed) {
                            AppLog.w(TAG_AGY_MCP, "client connection ended: ${error.javaClass.simpleName}")
                        }
                    } finally {
                        activeClients.remove(client)
                        inFlight.release()
                    }
                }
            }
        }
    }

    fun close() {
        runCatching { socket.close() }
        // Close active client sockets so blocked reads unwind immediately.
        activeClients.forEach { client -> runCatching { client.close() } }
        activeClients.clear()
        scope.cancel()
    }

    private suspend fun handle(client: Socket) {
        client.use { conn ->
            conn.soTimeout = 30_000
            val input = conn.getInputStream()
            val head = runInterruptible(Dispatchers.IO) { agyMcpReadRequestHead(input, token) } ?: return
            val out = conn.getOutputStream()
            fun respond(status: String, body: String) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                out.write(
                    ("HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                        .toByteArray(Charsets.UTF_8),
                )
                out.write(bytes)
                out.flush()
            }
            val requestParts = head.requestLine.split(' ')
            val method = requestParts.getOrNull(0)
            val path = requestParts.getOrNull(1)?.substringBefore('?')
            if (method != "POST") {
                respond("405 Method Not Allowed", "{}")
                return
            }
            if (path != "/mcp") {
                respond("404 Not Found", "{}")
                return
            }
            if (!head.authorized) {
                respond("401 Unauthorized", "{}")
                return
            }
            if (head.malformed) {
                respond("400 Bad Request", "{}")
                return
            }
            val contentLength = head.contentLength
            if (contentLength <= 0 || contentLength > AGY_MCP_MAX_BODY_BYTES) {
                respond("413 Payload Too Large", "{}")
                return
            }
            // Content-Length counts bytes, not chars: read exactly that many
            // bytes, then decode. Reading chars instead blocks until the
            // socket timeout on any non-ASCII (e.g. CJK) request body.
            val bodyBytes = runInterruptible(Dispatchers.IO) {
                agyMcpReadBodyBytes(input, contentLength)
            }
            val request = runCatching {
                Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)).jsonObjectOrNull
            }.getOrNull()
            if (request == null) {
                respond("400 Bad Request", "{}")
                return
            }
            val response = agyMcpHandle(request, tools)
            runInterruptible(Dispatchers.IO) {
                if (response == null) {
                    respond("202 Accepted", "")
                } else {
                    respond("200 OK", response.toString())
                }
            }
        }
    }
}

internal data class AgyMcpHttpHead(
    val requestLine: String,
    val contentLength: Int,
    val authorized: Boolean,
    val malformed: Boolean = false,
)

/**
 * Read the request head byte by byte up to the blank line, without
 * buffering past it, so the body bytes stay in the stream for
 * [agyMcpReadBodyBytes]. Returns null on EOF before any byte or when
 * the head exceeds the size cap.
 */
internal fun agyMcpReadRequestHead(input: InputStream, token: String): AgyMcpHttpHead? {
    val rawHead = readRawHttpHeadBytes(input) ?: return null
    val lines = rawHead.toString(Charsets.UTF_8).split("\r\n", "\n")
    val requestLine = lines.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return null
    val (headers, duplicateCriticalHeader) = parseMcpHeaders(lines.drop(1))
    return AgyMcpHttpHead(
        requestLine = requestLine,
        contentLength = headers["content-length"]?.toIntOrNull() ?: 0,
        authorized = !duplicateCriticalHeader &&
            headers["authorization"]?.let { agyMcpTokenMatches(it, token) } == true,
        malformed = duplicateCriticalHeader,
    )
}

private fun readRawHttpHeadBytes(input: InputStream): ByteArray? {
    val head = ByteArrayOutputStream()
    val tail = ArrayDeque<Int>()
    while (head.size() <= AGY_MCP_MAX_HEAD_BYTES) {
        val next = input.read()
        if (next < 0) break
        head.write(next)
        tail.addLast(next)
        if (tail.size > 4) tail.removeFirst()
        if (isHttpHeadTerminated(tail)) break
    }
    if (head.size() == 0 || head.size() > AGY_MCP_MAX_HEAD_BYTES) return null
    return head.toByteArray()
}

private fun isHttpHeadTerminated(tail: ArrayDeque<Int>): Boolean {
    val endsCrlf = tail.size == 4 &&
        tail.elementAt(0) == '\r'.code && tail.elementAt(1) == '\n'.code &&
        tail.elementAt(2) == '\r'.code && tail.elementAt(3) == '\n'.code
    val endsLf = tail.size >= 2 &&
        tail.elementAt(tail.size - 2) == '\n'.code && tail.last() == '\n'.code
    return endsCrlf || endsLf
}

private fun parseMcpHeaders(lines: List<String>): Pair<Map<String, String>, Boolean> {
    val headers = mutableMapOf<String, String>()
    var duplicateCriticalHeader = false
    for (line in lines.takeWhile { it.isNotEmpty() }) {
        val colon = line.indexOf(':')
        if (colon <= 0) continue
        val name = line.substring(0, colon).trim().lowercase()
        val value = line.substring(colon + 1).trim()
        if ((name == "content-length" || name == "authorization") && headers.containsKey(name)) {
            duplicateCriticalHeader = true
        }
        headers[name] = value
    }
    return headers to duplicateCriticalHeader
}

/** Read exactly [contentLength] body bytes; fewer only on EOF. */
internal fun agyMcpReadBodyBytes(input: InputStream, contentLength: Int): ByteArray {
    val buffer = ByteArray(contentLength)
    var read = 0
    while (read < contentLength) {
        val n = input.read(buffer, read, contentLength - read)
        if (n < 0) break
        read += n
    }
    return if (read == contentLength) buffer else buffer.copyOf(read)
}

internal fun agyMcpTokenMatches(headerValue: String, token: String): Boolean {
    val trimmed = headerValue.trim()
    val space = trimmed.indexOf(' ')
    if (space <= 0) return false
    val scheme = trimmed.substring(0, space)
    if (!scheme.equals("Bearer", ignoreCase = true)) return false
    val presented = trimmed.substring(space + 1).trim()
    if (presented.isEmpty()) return false
    return MessageDigest.isEqual(
        presented.toByteArray(Charsets.UTF_8),
        token.toByteArray(Charsets.UTF_8),
    )
}
