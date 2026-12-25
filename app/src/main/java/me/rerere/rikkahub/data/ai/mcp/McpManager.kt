@file:Suppress("TooGenericExceptionCaught", "TooManyFunctions", "ComplexCondition") // MCP/OAuth 网络与协议边界：底层异常类型不可枚举，统一按失败处理

package me.rerere.rikkahub.data.ai.mcp

import me.rerere.rikkahub.data.log.AppLog

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.ClassDiscriminatorMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.resolveAssistantFor
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.checkDifferent
import me.rerere.rikkahub.data.ai.LoggedOkHttpClients
import me.rerere.rikkahub.data.network.NetworkScope
import me.rerere.rikkahub.data.network.routingProxySelectorForScope
import me.rerere.rikkahub.data.tunnel.TsnetSocketFactory
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpManager"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L

// OAuth 相关常量
private val OAUTH_CALLBACK_TIMEOUT = 5.minutes

class McpManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
) {
    private val okHttpClient: OkHttpClient = LoggedOkHttpClients.builder()
        // MCP route: MCP servers (and their OAuth flows, which share this client)
        // follow the MCP scope's route. The tunnel socket factory lets tailnet
        // MCP servers connect; previously this client had neither a proxy
        // selector nor a tunnel socket factory, so MCP traffic ignored both
        // the configured proxy and the tunnel entirely.
        .proxySelector(routingProxySelectorForScope(settingsStore, NetworkScope.MCP))
        .socketFactory(TsnetSocketFactory())
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        // Redirects are followed by McpRedirectGuardInterceptor instead of
        // OkHttp so every hop is re-checked before it is sent: same-origin
        // passes, cross-host is re-validated (headless loopback refused,
        // self-hosted LAN stays reachable), https downgrades follow the
        // network-settings switch, and credential headers do not follow
        // a redirect to another origin. The cleartext gate installed by
        // LoggedOkHttpClients still applies per hop on top of this.
        .followSslRedirects(false)
        .followRedirects(false)
        .addInterceptor(
            McpRedirectGuardInterceptor(
                headlessProvider = {
                    me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuard.currentlyHeadless()
                },
                allowHttpsDowngradeProvider = {
                    me.rerere.common.http.CleartextGate.allowHttpsDowngrade
                },
            )
        )
        .build()
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }

    private val client = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
            })
        }
        install(SSE)
    }

    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
    )
    private val oauthHttpClient = OAuthHttpClient(okHttpClient)
    private val oauthDiscoveryClient = McpOAuthDiscoveryClient(okHttpClient)
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = oauthHttpClient,
        discoveryClient = oauthDiscoveryClient,
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = { id, status ->
            settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == id }?.let { target ->
                appScope.launch { setStatus(target, status) }
            }
        },
    )

    // These maps are mutated from several coroutines at once (the settings collector, the
    // mcp_add/mcp_update/mcp_set_enabled control tools, the reconnect ladder). Plain
    // mutableMapOf would throw ConcurrentModificationException on concurrent iterate+mutate,
    // so they're ConcurrentHashMap. Concurrency-safe maps alone don't prevent two ops for the
    // SAME id from interleaving (e.g. an add racing a remove, leaking a live Client); the
    // per-id lifecycleLocks below serialize add/remove/reconnect for a given server.
    private val clients: ConcurrentHashMap<McpServerConfig, Client> = ConcurrentHashMap()
    private val reconnectJobs: ConcurrentHashMap<Uuid, Job> = ConcurrentHashMap()
    private val reconnectAttempts: ConcurrentHashMap<Uuid, Int> = ConcurrentHashMap()
    private val lifecycleLocks = ConcurrentHashMap<Uuid, Mutex>()

    /** Per-server tool-call concurrency gates; see [McpCallGate]. */
    private val callGates = ConcurrentHashMap<Uuid, McpCallGate>()
    val syncingStatus = MutableStateFlow<Map<Uuid, McpStatus>>(mapOf())

    private fun lockFor(id: Uuid): Mutex = lifecycleLocks.getOrPut(id) { Mutex() }

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                // 任何无关设置变更都会重发 Settings → 不去重的话，MCP 配置没变也会全量重跑 diff
                // 并打 4 行日志（约 30-60s 一次，to_add/remove/replace 全空）；
                // 子类均为 data class，equals 逐字段比较可靠。
                .distinctUntilChanged()
                .collect { mcpServerConfigs ->
                    runCatching {
                        AppLog.i(TAG, "update configs: ${mcpServerConfigs.joinToString { redactConfigForLog(it) }}")
                        val newConfigs = mcpServerConfigs.filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
                        val currentConfigs = clients.keys.toList()
                        val (toAdd, toRemove) = currentConfigs.checkDifferent(
                            other = newConfigs,
                            eq = { a, b -> a.id == b.id }
                        )
                        // Enabled servers that already have a live client but whose
                        // connection-relevant fields (transport kind, url, headers) changed in
                        // Settings. Without this, editing an enabled server's url/transport/
                        // headers wouldn't take effect until app restart, since add/remove only
                        // react to id set membership and enable-only toggles are handled by
                        // toAdd/toRemove. addClient is removeClient-first, so re-adding swaps the
                        // live client over to the new config. Enable-only changes never land here
                        // (their connection fields are identical).
                        val toReplace = newConfigs.filter { newCfg ->
                            currentConfigs.firstOrNull { it.id == newCfg.id }
                                ?.let { connectionFieldsDiffer(it, newCfg) } == true
                        }
                        // 只打服务器名：完整配置里含 Authorization 等**出站头部明文**，
                        // 在日志里整段打印等于把密钥写进内存缓冲与文件日志。
                        AppLog.i(TAG, "to_add: ${toAdd.map { it.commonOptions.name }}")
                        AppLog.i(TAG, "to_remove: ${toRemove.map { it.commonOptions.name }}")
                        AppLog.i(TAG, "to_replace: ${toReplace.map { it.commonOptions.name }}")
                        toAdd.forEach { cfg ->
                            appScope.launch {
                                runCatching { addClient(cfg) }
                                    .onFailure {
                                        if (it is CancellationException) throw it
                                        AppLog.w(TAG, "addClient failed for ${cfg.commonOptions.name}", it)
                                    }
                            }
                        }
                        toRemove.forEach { cfg ->
                            appScope.launch { removeClient(cfg) }
                        }
                        toReplace.forEach { cfg ->
                            appScope.launch {
                                runCatching { addClient(cfg) }
                                    .onFailure {
                                        if (it is CancellationException) throw it
                                        AppLog.w(TAG, "reconnect-on-edit failed for ${cfg.commonOptions.name}", it)
                                    }
                            }
                        }
                    }.onFailure {
                        AppLog.w(TAG, "settings collector reconcile failed", it)
                    }
                }
        }
    }

    fun getClient(config: McpServerConfig): Client? {
        return clients.entries.find { it.key.id == config.id }?.value
    }

    fun getAllAvailableTools(assistantId: Uuid? = null): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.resolveAssistantFor(assistantId)
        return settings.mcpServers
            .filter {
                it.commonOptions.enable && it.id in assistant.mcpServers
            }
            .flatMap { server ->
                server.commonOptions.tools
                    .filter { tool -> tool.enable }
                    // Bound legacy stored definitions before they reach the
                    // model tool list; sync bounds new discoveries already.
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool.withinModelBudget()) }
            }
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): List<UIMessagePart> {
        val entry = clients.entries.find { it.key.id == serverId }
        var client = entry?.value
            ?: return listOf(UIMessagePart.Text("Failed to execute tool, because no such mcp client for the tool"))
        var config = entry.key

        // 调用前确保 OAuth 令牌新鲜。若发生刷新，已连接的 transport 仍携带过期令牌
        val freshConfig = oauthCoordinator.ensureFreshToken(config)
        if (freshConfig.commonOptions.oauth?.accessToken != config.commonOptions.oauth?.accessToken) {
            AppLog.i(TAG, "callTool: token refreshed, reconnecting ${config.commonOptions.name}")
            addClient(freshConfig)
            val newEntry = clients.entries.find { it.key.id == serverId }
                ?: return listOf(UIMessagePart.Text("Failed to execute tool, because no such mcp client for the tool"))
            client = newEntry.value
            config = newEntry.key
        }

        // 参数可能含敏感内容，且每次调用都会打：降为详单级并去掉参数正文。
        AppLog.d(TAG, "callTool: $toolName (server: ${config.commonOptions.name})")

        if (client.transport == null) {
            // connect 与 removeClient/reconnect 共用 per-id 锁：否则 close 进行中
            // 会往已关 client 上 connect，或产生双连接。
            lockFor(config.id).withLock {
                if (client.transport == null) client.connect(getTransport(config))
            }
        }
        val gate = callGates.getOrPut(serverId) { McpCallGate() }
        return gate.withPermit(
            onBusy = {
                AppLog.w(TAG, "callTool: server ${config.commonOptions.name} busy, rejecting $toolName")
                me.rerere.rikkahub.data.ai.tools.ToolErrors.partsFor(
                    error = "mcp_server_busy",
                    message = "MCP server '${config.commonOptions.name}' is busy: too many " +
                        "concurrent tool calls (limit ${gate.maxConcurrent} running, " +
                        "${gate.maxQueued} queued). The call was not executed; retry shortly.",
                    extra = me.rerere.rikkahub.data.ai.tools.ToolErrors.extraOf(
                        "server" to config.commonOptions.name,
                        "tool" to toolName,
                        "executed" to false,
                    ),
                )
            },
        ) {
            val rawResult = client.callTool(
                request = CallToolRequest(
                    params = CallToolRequestParams(
                        name = toolName,
                        arguments = args,
                    ),
                ),
                options = RequestOptions(timeout = 120.seconds),
            )
            // Bound the result at the client boundary (text truncation with
            // markers, image size checked before decoding, excess blocks
            // dropped with a marker) before anything reaches disk or the
            // model context.
            val result = sanitizeCallToolResult(rawResult)
            val parts = mutableListOf<UIMessagePart>()
            if (result.isError == true) {
                // MCP tool-level failure: surface it as an explicit error
                // envelope ahead of the server's own content instead of
                // letting the content read as a successful result.
                parts += me.rerere.rikkahub.data.ai.tools.ToolErrors.partsFor(
                    error = "mcp_tool_error",
                    message = "MCP tool '$toolName' on server '${config.commonOptions.name}' " +
                        "reported an error (isError=true)" +
                        if (result.content.isEmpty()) " with no content." else "; details follow.",
                    extra = me.rerere.rikkahub.data.ai.tools.ToolErrors.extraOf(
                        "server" to config.commonOptions.name,
                        "tool" to toolName,
                    ),
                )
            }
            result.content.forEach { block ->
                parts += when (block) {
                    is TextContent -> UIMessagePart.Text(block.text)
                    is ImageContent -> convertImageContentToFilePart(block)
                    else -> UIMessagePart.Text(JsonInstant.encodeToString(block))
                }
            }
            // Structured content with no text block to carry it: render it
            // (already size-bounded) instead of returning an empty result.
            val structured = result.structuredContent
            if (structured != null && result.content.none { it is TextContent }) {
                val bounded = truncateUtf8(structured.toString(), McpBudgets.MAX_BLOCK_TEXT_BYTES)
                parts += UIMessagePart.Text(
                    bounded.withTruncationMarker(McpBudgets.MAX_BLOCK_TEXT_BYTES)
                )
            }
            parts
        }
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart {
        // Length is checked on the encoded form before decoding, and again
        // on the decoded bytes; an oversized or undecodable image becomes
        // an explicit error part instead of failing the whole result.
        if (image.data.length.toLong() > maxBase64Chars(McpBudgets.MAX_IMAGE_BYTES)) {
            return UIMessagePart.Text(
                "[image content omitted: base64_chars=${image.data.length} exceeds " +
                    "limit_bytes=${McpBudgets.MAX_IMAGE_BYTES}; ask the server for a smaller image]"
            )
        }
        val bytes = try {
            Base64.decode(image.data)
        } catch (e: IllegalArgumentException) {
            AppLog.w(TAG, "convertImageContentToFilePart: invalid base64 image data", e)
            return UIMessagePart.Text(
                "[image content omitted: invalid base64 data, base64_chars=${image.data.length}]"
            )
        }
        if (bytes.size > McpBudgets.MAX_IMAGE_BYTES) {
            return UIMessagePart.Text(
                "[image content omitted: decoded_bytes=${bytes.size} exceeds " +
                    "limit_bytes=${McpBudgets.MAX_IMAGE_BYTES}; ask the server for a smaller image]"
            )
        }
        val ext = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$ext",
            mimeType = image.mimeType,
        )
        val uri = filesManager.getFile(entity).toUri()
        AppLog.i(TAG, "convertImageContentToFilePart: saved mcp image to $uri")
        return UIMessagePart.Image(url = uri.toString())
    }

    private fun getTransport(config: McpServerConfig): AbstractTransport = when (config) {
        is McpServerConfig.SseTransportServer -> {
            SseClientTransport(
                urlString = config.url,
                client = client,
                requestBuilder = {
                    headers.appendAll(StringValues.build {
                        config.resolveHeaders().forEach {
                            append(it.first, it.second)
                        }
                    })
                },
            )
        }

        is McpServerConfig.StreamableHTTPServer -> {
            StreamableHttpClientTransport(
                url = config.url,
                client = client,
                requestBuilder = {
                    headers.appendAll(StringValues.build {
                        config.resolveHeaders().forEach {
                            append(it.first, it.second)
                        }
                    })
                }
            )
        }
    }

    /** 合并用户自定义请求头与 OAuth Bearer 令牌。 */
    private fun McpServerConfig.resolveHeaders(): List<Pair<String, String>> {
        // 头部值支持 `$$凭证名`：出站前解析为真值（未命中保持原样）
        val base = commonOptions.headers.map { (n, v) ->
            n to me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveEmbedded(v)
        }
        val token = commonOptions.oauth?.takeIf { it.enabled }?.accessToken
        val hasAuthHeader = base.any { it.first.equals("Authorization", ignoreCase = true) }
        return if (!token.isNullOrBlank() && !hasAuthHeader) {
            base + ("Authorization" to "Bearer $token")
        } else {
            base
        }
    }

    suspend fun addClient(configInput: McpServerConfig) = withContext(Dispatchers.IO) {
        val config = oauthCoordinator.ensureFreshToken(configInput)
        lockFor(config.id).withLock {
            addClientLocked(config)
        }
    }

    // Lock-free body of addClient; callers must already hold lockFor(config.id). Splitting
    // it out avoids re-entering the (non-reentrant) per-id Mutex when addClient delegates to
    // the remove step, which would deadlock.
    private suspend fun addClientLocked(config: McpServerConfig) {
        removeClientLocked(config) // Remove first
        cancelReconnect(config.id)
        reconnectAttempts[config.id] = 0

        val transport = getTransport(config)
        val client = Client(
            clientInfo = Implementation(
                name = config.commonOptions.name,
                version = "1.0",
            )
        )

        // 注册 transport 回调以支持自动重连
        transport.onClose {
            AppLog.i(TAG, "Transport closed for ${config.commonOptions.name}")
            val currentStatus = syncingStatus.value[config.id]
            // 只有在已连接状态下才触发重连，避免正常关闭时重连
            if (currentStatus == McpStatus.Connected) {
                scheduleReconnect(config)
            }
        }

        transport.onError { error ->
            AppLog.e(TAG, "Transport error for ${config.commonOptions.name}: ${error.message}")
            if (isSseStreamGiveUpError(error)) return@onError
            val currentStatus = syncingStatus.value[config.id]
            // 只有在已连接状态下才触发重连
            if (currentStatus == McpStatus.Connected) {
                scheduleReconnect(config)
            }
        }

        // Defensive: removeClientLocked above should have cleared any prior entry for this id,
        // but a stale key (e.g. left by sync()'s remove+put under a different config instance)
        // would otherwise leak a live Client when we overwrite. Close+drop it explicitly.
        closeExistingFor(config.id)
        clients[config] = client
        runCatching {
            setStatus(config = config, status = McpStatus.Connecting)
            client.connect(transport)
            sync(config)
            setStatus(config = config, status = McpStatus.Connected)
            reconnectAttempts[config.id] = 0 // 重置重连计数
            AppLog.i(TAG, "addClient: connected ${config.commonOptions.name}")
        }.onFailure {
            if (it is CancellationException) throw it
            AppLog.e(TAG, "addClient: connect failed for ${config.commonOptions.name}", it)
            if (needsAuthorization(config, it)) {
                setStatus(config = config, status = McpStatus.NeedsAuthorization)
            } else {
                setStatus(config = config, status = McpStatus.Error(it.message ?: it.javaClass.name))
            }
        }
    }

    private suspend fun sync(config: McpServerConfig) {
        val client = clients[config] ?: return

        setStatus(config = config, status = McpStatus.Connecting)

        // Update tools
        if (client.transport == null) {
            client.connect(getTransport(config))
        }
        val serverTools = client.listTools().tools
        // 只记工具名（截断到前 20 个）：完整工具定义体积巨大，且服务端返回的
        // 工具数量本身不受信任，不能整表拼进日志。
        AppLog.d(
            TAG,
            "sync: ${serverTools.size} tools: " +
                serverTools.take(20).joinToString { it.name.take(64) }
        )
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { serverConfig ->
                    if (serverConfig.id != config.id) return@map serverConfig
                    val common = serverConfig.commonOptions
                    // Shared merge point: preserves user switches, ignores an
                    // empty server list when stored tools exist, and applies
                    // the tool-list budget before anything is persisted.
                    val tools = mergeTools(common.tools, serverTools)

                    // 更新clients: rekey the live Client under the freshened config (same id,
                    // updated tools). Drop ALL keys for this id first — not just the `config`
                    // instance — so a stale duplicate key can't leave a second entry behind.
                    // This block runs while the caller (addClient/reconnectClient/syncAll)
                    // already holds lockFor(id), so it's serialized against other lifecycle ops.
                    clients.keys.filter { it.id == config.id }.forEach { clients.remove(it) }
                    clients.put(
                        config.clone(
                            commonOptions = common.copy(
                                tools = tools
                            )
                        ), client
                    )

                    // 返回新的serverConfig，更新到settings store
                    serverConfig.clone(
                        commonOptions = common.copy(
                            tools = tools
                        )
                    )
                }
            )
        }

        setStatus(config = config, status = McpStatus.Connected)
    }

    suspend fun syncAll() = withContext(Dispatchers.IO) {
        clients.keys.toList().forEach { config ->
            runCatching {
                // sync() rekeys clients for this id; serialize against add/remove/reconnect.
                lockFor(config.id).withLock { sync(config) }
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "syncAll: sync failed for ${config.commonOptions.name}", it)
                if (needsAuthorization(config, it)) {
                    setStatus(config, McpStatus.NeedsAuthorization)
                } else {
                    setStatus(config, McpStatus.Error(it.message ?: it.javaClass.name))
                }
            }
        }
    }

    /**
     * Force a re-connect + tool re-sync for a single server identified by its id. Used by
     * the LLM-callable `mcp_test` tool: tearing down the existing client and re-`addClient`ing
     * gives us the same code path the initial connect uses, so a "test now" reflects exactly
     * what the next reconnect would do. Also resets the per-server backoff counter — a
     * successful manual test means the next genuine failure starts at the lowest delay
     * instead of inheriting whatever the auto-reconnect ladder had wound up to.
     *
     * Returns the in-memory config the manager ended up with (so callers can read the
     * fresh tool list), or null if no server with that id is currently registered.
     */
    suspend fun forceResync(serverId: Uuid): McpServerConfig? = withContext(Dispatchers.IO) {
        val current = clients.keys.firstOrNull { it.id == serverId }
            ?: settingsStore.settingsFlow.value.mcpServers.firstOrNull { it.id == serverId }
            ?: return@withContext null
        cancelReconnect(serverId)
        reconnectAttempts[serverId] = 0
        addClient(current)
        clients.keys.firstOrNull { it.id == serverId }
    }

    suspend fun removeClient(config: McpServerConfig) = withContext(Dispatchers.IO) {
        lockFor(config.id).withLock {
            removeClientLocked(config)
        }
    }

    // Lock-free body of removeClient; callers must already hold lockFor(config.id).
    private suspend fun removeClientLocked(config: McpServerConfig) {
        cancelReconnect(config.id)
        val toRemove = clients.entries.filter { it.key.id == config.id }
        toRemove.forEach { entry ->
            runCatching {
                entry.value.close()
            }.onFailure {
                AppLog.w(TAG, "removeClient: close failed for ${entry.key.commonOptions.name}", it)
            }
            clients.remove(entry.key)
            syncingStatus.emit(syncingStatus.value.toMutableMap().apply { remove(entry.key.id) })
            // 不要打印整个连接对象：它含 headers（Authorization 等明文）。
            AppLog.i(TAG, "removeClient: ${entry.key.commonOptions.name}")
        }
        reconnectAttempts.remove(config.id)
    }

    // Close and drop any client entry whose key id matches, without touching reconnect state.
    // Used as a last-line guard before overwriting clients[config] in the add/reconnect paths.
    private suspend fun closeExistingFor(id: Uuid) {
        clients.entries.filter { it.key.id == id }.forEach { entry ->
            runCatching { entry.value.close() }
                .onFailure { AppLog.w(TAG, "closeExistingFor: close failed for ${entry.key.commonOptions.name}", it) }
            clients.remove(entry.key)
        }
    }

    private fun scheduleReconnect(config: McpServerConfig) {
        val configId = config.id
        // 读-改-写必须原子：并发触发（onClose/onError）否则会重复记数、漏取消旧任务。
        val currentAttempt = reconnectAttempts.compute(configId) { _, v -> (v ?: 0) + 1 }!!

        if (currentAttempt > MAX_RECONNECT_ATTEMPTS) {
            AppLog.w(TAG, "Max reconnect attempts reached for ${config.commonOptions.name}")
            appScope.launch {
                setStatus(config, McpStatus.Error(context.getString(R.string.mcp_error_reconnect_exhausted)))
            }
            return
        }

        // 计算指数退避延迟
        val delayMs = calculateBackoffDelay(currentAttempt)
        AppLog.i(TAG, "Scheduling reconnect for ${config.commonOptions.name}, attempt $currentAttempt/$MAX_RECONNECT_ATTEMPTS, delay ${delayMs}ms")

        // 取消旧任务与写入新任务必须原子：分开写时并发调用可能取消掉对方刚建的任务。
        reconnectJobs.compute(configId) { _, old ->
            old?.cancel()
            appScope.launch {
                try {
                    setStatus(config, McpStatus.Reconnecting(currentAttempt, MAX_RECONNECT_ATTEMPTS))
                    delay(delayMs)

                    // 检查配置是否仍然启用
                    val currentConfig = settingsStore.settingsFlow.value.mcpServers
                        .find { it.id == configId && it.commonOptions.enable }

                    if (currentConfig == null) {
                        AppLog.i(TAG, "Config disabled or removed, cancelling reconnect for ${config.commonOptions.name}")
                        return@launch
                    }

                    AppLog.i(TAG, "Attempting reconnect for ${config.commonOptions.name}")
                    reconnectClient(currentConfig)
                } catch (e: CancellationException) {
                    AppLog.i(TAG, "Reconnect cancelled for ${config.commonOptions.name}")
                    throw e
                } catch (e: Exception) {
                    AppLog.e(TAG, "Reconnect failed for ${config.commonOptions.name}", e)
                    // 继续尝试重连
                    scheduleReconnect(config)
                }
            }
        }
    }

    private fun cancelReconnect(configId: Uuid) {
        reconnectJobs.remove(configId)?.cancel()
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        // 指数退避: baseDelay * 2^(attempt-1)，最大不超过 maxDelay
        val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
        return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private suspend fun reconnectClient(configInput: McpServerConfig) = withContext(Dispatchers.IO) {
        val config = oauthCoordinator.ensureFreshToken(configInput)
        // Serialize against add/remove for the same id so a reconnect can't race a user edit
        // and leave two live Clients registered.
        lockFor(config.id).withLock {
            // 先关闭旧客户端
            closeExistingFor(config.id)

            val transport = getTransport(config)
            val client = Client(
                clientInfo = Implementation(
                    name = config.commonOptions.name,
                    version = "1.0",
                )
            )

            // 注册回调
            transport.onClose {
                AppLog.i(TAG, "Transport closed for ${config.commonOptions.name}")
                val currentStatus = syncingStatus.value[config.id]
                if (currentStatus == McpStatus.Connected) {
                    scheduleReconnect(config)
                }
            }

            transport.onError { error ->
                AppLog.e(TAG, "Transport error for ${config.commonOptions.name}: ${error.message}")
                if (isSseStreamGiveUpError(error)) return@onError
                val currentStatus = syncingStatus.value[config.id]
                if (currentStatus == McpStatus.Connected) {
                    scheduleReconnect(config)
                }
            }

            clients[config] = client
            setStatus(config, McpStatus.Connecting)
            runCatching {
                client.connect(transport)
                sync(config)
            }.onSuccess {
                setStatus(config, McpStatus.Connected)
                reconnectAttempts[config.id] = 0 // 重置重连计数
                AppLog.i(TAG, "Reconnected successfully: ${config.commonOptions.name}")
            }.onFailure { e ->
                // 令牌失效/需要授权时停止重连，引导用户重新授权
                if (needsAuthorization(config, e)) {
                    cancelReconnect(config.id)
                    setStatus(config, McpStatus.NeedsAuthorization)
                } else {
                    throw e
                }
            }
        }
    }

    private suspend fun setStatus(config: McpServerConfig, status: McpStatus) {
        syncingStatus.emit(syncingStatus.value.toMutableMap().apply {
            put(config.id, status)
        })
    }

    fun getStatus(config: McpServerConfig): Flow<McpStatus> {
        return syncingStatus.map { it[config.id] ?: McpStatus.Idle }
    }

    // =====================================================================
    // OAuth 2.1 授权 (MCP 规范 2025-11-25)
    // =====================================================================

    /**
     * 发起 OAuth 授权流程：发现元数据 -> 动态注册 -> 浏览器授权 -> 交换令牌 -> 重新连接。
     * 通过 [Context] 打开 Custom Tab，用户完成后经 deep link 回调继续。
     */
    /**
     * 发起 OAuth 授权流程（交由 [McpOAuthCoordinator]：发现元数据 → 回环回调 → 交换令牌 → 重连）。
     * 用 loopback（http://127.0.0.1）回收授权码，不再依赖自定义 scheme 的 deep link。
     */
    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    /** 取消进行中的 OAuth 授权（用户中止）。 */
    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    /** 清除某个 Server 的 OAuth 授权状态（登出）。 */
    suspend fun clearAuthorization(config: McpServerConfig) {
        persistOAuthState(config.id, null)
    }

    /** 若令牌即将过期且存在 refresh_token，则提前刷新并持久化，返回更新后的配置。 */

    private suspend fun persistOAuthState(configId: Uuid, oauth: McpOAuthState?) {
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { server ->
                    if (server.id != configId) server
                    else server.clone(commonOptions = server.commonOptions.copy(oauth = oauth))
                }
            )
        }
    }

    private fun computeExpiry(expiresIn: Long?): Long =
        if (expiresIn != null && expiresIn > 0) {
            System.currentTimeMillis() + expiresIn * 1000
        } else {
            0L
        }

    /**
     * 判断某次连接/同步失败是否应引导用户进行 OAuth 授权。
     *
     * 手动 Authorization 必须优先于 OAuth。首次 Unauthorized 会引导用户授权；
     * coordinator 优先发现 RFC 9728 issuer，缺失时再尝试服务 origin 的授权服务器元数据。
     * 其他连接失败仅在发现受保护资源元数据后才提示 OAuth。
     */
    private suspend fun needsAuthorization(config: McpServerConfig, error: Throwable): Boolean =
        oauthCoordinator.needsAuthorization(config, error)

    /**
     * 是否为 Streamable HTTP 的 SSE 通知流重试耗尽错误。
     *
     * StreamableHttpClientTransport 除 POST 请求/响应外，还会额外开一条 GET 的 SSE 长连接
     * 用于接收服务端主动推送。部分 server 不支持或会主动关闭该流，SDK 内部按退避重试若干次后
     * 放弃，并向 onError emit "Maximum reconnection attempts exceeded"。
     *
     * 此时 POST 通道仍然健康（listTools/callTool 均可用），不应据此重建整个客户端——否则每次
     * 整体重连都会成功并清零计数，同时又开启一条新 SSE 流再次失败，形成无限重连循环。
     */
    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }

    /** 错误文本是否疑似未授权（HTTP 401 或 RFC 6750 定义的 OAuth token 错误）。 */
    private fun looksUnauthorized(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase()
        return message.contains("401") ||
            message.contains("unauthorized") ||
            message.contains("invalid_token") ||
            message.contains("invalid access token") ||
            message.contains("missing or invalid")
    }
}

/**
 * Build a one-line summary of an MCP config that's safe to log. Uses the shared header
 * redactor so secret values never reach logcat. Logging the full data class via toString
 * (which is what `$mcpServerConfigs` would do) leaks every Authorization / X-Api-Key
 * value verbatim — addressed in the Phase 10 audit pass.
 */
/**
 * True when two same-id configs differ in any field that affects the live transport
 * connection (transport subclass, url, request headers, OAuth access token). Tool list /
 * enable / name changes are deliberately ignored: they don't require tearing down the
 * connection. Drives the settings collector's reconnect-on-edit path so editing an enabled
 * server's url/transport/headers takes effect without an app restart. The access token is
 * part of it because the transport bakes it into the Authorization header at connect time:
 * when an OAuth flow persists a fresh token (or clears it), the live client must be
 * replaced or it keeps the old credential and the status stays Authorizing forever.
 * Pre-authorization metadata (client id, endpoints) is not compared, so persisting it
 * mid-flow does not bounce the connection while the user is still in the browser.
 */
internal fun connectionFieldsDiffer(old: McpServerConfig, new: McpServerConfig): Boolean {
    if (old::class != new::class) return true
    val oldUrl = when (old) {
        is McpServerConfig.SseTransportServer -> old.url
        is McpServerConfig.StreamableHTTPServer -> old.url
    }
    val newUrl = when (new) {
        is McpServerConfig.SseTransportServer -> new.url
        is McpServerConfig.StreamableHTTPServer -> new.url
    }
    if (oldUrl != newUrl) return true
    if (old.commonOptions.headers != new.commonOptions.headers) return true
    return old.commonOptions.oauth?.accessToken != new.commonOptions.oauth?.accessToken
}

private fun redactConfigForLog(config: McpServerConfig): String {
    val transport = when (config) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    }
    val url = when (config) {
        is McpServerConfig.SseTransportServer -> config.url
        is McpServerConfig.StreamableHTTPServer -> config.url
    }
    val redactedHeaders = me.rerere.rikkahub.data.ai.mcp.control.McpHeaderRedactor
        .redactHeaders(config.commonOptions.headers)
    return buildString {
        append("McpServer(id=").append(config.id)
        append(", name='").append(config.commonOptions.name).append('\'')
        append(", transport=").append(transport)
        // URL 可能把密钥放在 query 上（如 `?tavilyApiKey=…`）：必须过脱敏器，
        // 否则这条 I 级日志会把明文密钥带进内存缓冲与文件日志。
        append(", url=").append(me.rerere.rikkahub.utils.LogRedactor.maskUrl(url))
        append(", enabled=").append(config.commonOptions.enable)
        append(", tools=").append(config.commonOptions.tools.size)
        append(", headers=[").append(redactedHeaders.joinToString { "${it.first}=${it.second}" }).append("]")
        append(")")
    }
}

internal val McpJson: Json by lazy {
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
        classDiscriminatorMode = ClassDiscriminatorMode.NONE
        explicitNulls = false
    }
}

/**
 * Build the model-facing dispatchable name for one MCP tool:
 * `mcp__<slug>_<serverName>__<toolName>`. Shared by the tool-registration path (ChatService's
 * inline tool assembly + rerun path) and the mcp_list_tools diagnostic listing
 * (McpControlTools) so the two can never drift (#88) — a name shown to the model as "this is
 * what you call" must be byte-identical to the name the dispatch table was actually built
 * with. Keep the `mcp__` prefix intact: HardlineCommandGuard and ToolApprovalDefaults both
 * branch on `startsWith("mcp__")`. The slug is the first 8 hex chars of the server id with
 * dashes stripped, so two identically-named servers never collide. Pure.
 */
fun buildMcpToolName(serverId: Uuid, serverName: String, toolName: String): String {
    val serverSlug = serverId.toString().take(8).replace("-", "")
    val head = "mcp__" + serverSlug
    val namePart = sanitizeMcpNamePart(serverName)
    val toolPart = sanitizeMcpNamePart(toolName)
    // 预算 = 总长上限 - 固定前缀 - 分隔符（"_" + "__"）
    val budget = MCP_TOOL_NAME_MAX_LENGTH - head.length - 3
    if (budget <= 1) return head.take(MCP_TOOL_NAME_MAX_LENGTH)
    val nameKept = if (namePart.length <= budget / 2) namePart else namePart.take(budget / 2)
    val toolKept = toolPart.take((budget - nameKept.length).coerceAtLeast(1))
    return head + "_" + nameKept + "__" + toolKept
}

/** 模型提供方对工具/函数名的长度硬上限（超出会被 API 直接拒绝）。 */
internal const val MCP_TOOL_NAME_MAX_LENGTH = 64

/**
 * 模型提供方对工具/函数名的硬限制是 `^[a-zA-Z0-9_-]{1,64}$`（MCP 规范另允许 `.`，但多数
 * provider 会直接拒绝带 `.` 的名字，报 "String should match pattern"）。
 * 服务器名与工具名由用户自由填写，可能含空格、点、斜杠或中文 —— 直接拼进工具名会被模型 API
 * 拒绝，表现为「MCP 装了但模型调不动」。这里统一归一化：非 ASCII 字母数字与 `_`/`-` 的字符
 * 一律替换为 `_`，两侧下划线裁掉，空则退化为 `x`。保持纯函数与确定性（同样的输入 → 同样的名字）。
 */
internal fun sanitizeMcpNamePart(raw: String): String =
    raw.map { c -> if (c.code < 128 && (c.isLetterOrDigit() || c == '_' || c == '-')) c else '_' }
        .joinToString("")
        .trim('_')
        .ifBlank { "x" }
