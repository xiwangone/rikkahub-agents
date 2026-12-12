@file:Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod") // MCP/OAuth 网络与协议边界：底层异常类型不可枚举，统一按失败处理

package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthEndpointPolicy
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "McpOAuthCoordinator"
private const val TOKEN_REFRESH_LEEWAY_MS = 60_000L
internal const val MCP_OAUTH_CALLBACK_PORT = 52_134
internal const val MCP_OAUTH_CALLBACK_PATH = "/oauth/callback"
internal const val MCP_OAUTH_REDIRECT_URI =
    "http://localhost:$MCP_OAUTH_CALLBACK_PORT$MCP_OAUTH_CALLBACK_PATH"
// Client ID Metadata Document 地址，其 redirect_uris 需与 MCP_OAUTH_REDIRECT_URI 一致
internal const val MCP_OAUTH_CLIENT_METADATA_URL = "https://rikkahub.github.io/oauth/client.json"
private val OAUTH_CALLBACK_TIMEOUT = 5.minutes

/**
 * 负责 MCP OAuth 的授权、令牌刷新与持久化。
 *
 * 连接生命周期由配置流的消费者管理；令牌持久化后，配置变化会自然触发连接替换。
 */
// 构造参数较多是刻意的：这些都是 OAuth 流程的独立协作者（设置/作用域/HTTP/发现/回调服务/
// 授权启动器/状态回调），打包成一个“上下文对象”只会把依赖关系藏起来。
@Suppress("LongParameterList")
internal class McpOAuthCoordinator(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val oauthClient: OAuthHttpClient,
    private val discoveryClient: McpOAuthDiscoveryClient,
    private val callbackServer: OAuthLoopbackCallbackServer,
    private val authorizationLauncher: OAuthAuthorizationLauncher,
    private val updateStatus: (Uuid, McpStatus) -> Unit,
) {
    private val authorizationJobs = ConcurrentHashMap<Uuid, Job>()
    private val refreshLocks = ConcurrentHashMap<Uuid, Mutex>()

    fun startAuthorization(config: McpServerConfig, context: Context) {
        authorizationJobs.remove(config.id)?.cancel()
        // 关闭「launch 已跑、job 未入 map」的取消窗口：launch 本身同步返回 Job，
        // 把「注册进 map」放在同一个同步段里完成——cancelAuthorization 从任何线程
        // 读 map 时要么看到旧 job（已 remove+cancel），要么看到新 job，不会空窗。
        val job = appScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            updateStatus(config.id, McpStatus.Authorizing)
            try {
                authorize(config, context.applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "OAuth authorization failed for ${config.commonOptions.name}", e)
                updateStatus(config.id, McpStatus.Error.from(e, fallbackMessage = "OAuth authorization failed"))
            }
        }
        authorizationJobs[config.id] = job
        job.start()
        job.invokeOnCompletion { authorizationJobs.remove(config.id, job) }
    }

    fun cancelAuthorization(configId: Uuid) {
        authorizationJobs.remove(configId)?.cancel()
        updateStatus(configId, McpStatus.NeedsAuthorization)
    }

    fun forget(configId: Uuid) {
        authorizationJobs.remove(configId)?.cancel()
        refreshLocks.remove(configId)
    }

    suspend fun clearAuthorization(config: McpServerConfig): McpServerConfig {
        persistOAuthState(config.id, null)
        return settingsStore.settingsFlow.value.mcpServers.find { it.id == config.id }
            ?: config.clone(commonOptions = config.commonOptions.copy(oauth = null))
    }

    /**
     * 按 serverId 串行刷新。获得锁后重新读取配置，避免并发工具调用重复使用同一个 refresh token。
     */
    suspend fun ensureFreshToken(configInput: McpServerConfig): McpServerConfig {
        val lock = refreshLocks.computeIfAbsent(configInput.id) { Mutex() }
        return lock.withLock {
            val config = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
                ?: configInput
            val oauth = config.commonOptions.oauth ?: return@withLock config
            if (!oauth.enabled || oauth.refreshToken.isNullOrBlank()) return@withLock config

            val expired = oauth.expiresAt > 0 &&
                System.currentTimeMillis() >= oauth.expiresAt - TOKEN_REFRESH_LEEWAY_MS
            if (!oauth.accessToken.isNullOrBlank() && !expired) return@withLock config

            val tokenEndpoint = oauth.tokenEndpoint ?: return@withLock config
            val allowInsecureHttp = config.commonOptions.allowInsecureOAuthHttp
            if (!OAuthEndpointPolicy.isAllowedEndpoint(tokenEndpoint, allowInsecureHttp)) {
                AppLog.w(
                    TAG,
                    "Refusing token refresh for ${config.commonOptions.name}: " +
                        "stored token_endpoint is not allowed by the current OAuth HTTP setting",
                )
                return@withLock config
            }
            val clientId = oauth.clientId ?: return@withLock config
            try {
                val token = oauthClient.refreshToken(
                    OAuthHttpClient.RefreshTokenRequest(
                        tokenEndpoint = tokenEndpoint,
                        clientId = clientId,
                        clientSecret = oauth.clientSecret,
                        refreshToken = oauth.refreshToken,
                        resources = listOf(McpOAuthDiscoveryClient.canonicalResource(config.serverUrl)),
                        scope = oauth.scope,
                        allowInsecureHttp = allowInsecureHttp,
                    )
                )
                val updated = oauth.copy(
                    accessToken = token.accessToken,
                    refreshToken = token.refreshToken ?: oauth.refreshToken,
                    expiresAt = computeExpiry(token.expiresIn),
                    scope = token.scope ?: oauth.scope,
                )
                persistOAuthState(config.id, updated)
                config.clone(commonOptions = config.commonOptions.copy(oauth = updated))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppLog.w(TAG, "Token refresh failed for ${config.commonOptions.name}: ${failure.message}")
                config
            }
        }
    }

    suspend fun needsAuthorization(config: McpServerConfig, error: Throwable): Boolean {
        if (error is CancellationException) throw error
        // A user-supplied bearer/basic credential always wins over OAuth prompts.
        if (config.commonOptions.headers.any { it.first.equals("Authorization", ignoreCase = true) }) {
            return false
        }
        if (looksUnauthorized(error)) return true
        return try {
            discoveryClient.discoverProtectedResource(
                config.serverUrl,
                config.commonOptions.allowInsecureOAuthHttp,
            )
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            AppLog.i(TAG, "OAuth probe failed for ${config.commonOptions.name}: ${failure.message}")
            false
        }
    }

    // 纵深校验：发现层已验，协调层在持久化与跳转前再验一次
    private fun requireAllowedEndpoints(
        metadata: McpOAuthDiscoveryClient.AuthorizationServerMetadata,
        authorizationEndpoint: String,
        tokenEndpoint: String,
        allowInsecureHttp: Boolean,
    ) {
        OAuthEndpointPolicy.requireAllowedEndpoint(authorizationEndpoint, "authorization_endpoint", allowInsecureHttp)
        OAuthEndpointPolicy.requireAllowedEndpoint(tokenEndpoint, "token_endpoint", allowInsecureHttp)
        metadata.registrationEndpoint?.let {
            OAuthEndpointPolicy.requireAllowedEndpoint(it, "registration_endpoint", allowInsecureHttp)
        }
    }

    // If RFC 9728 protected-resource metadata is absent, probe the server origin
    // as the authorization-server issuer (legacy MCP OAuth discovery fallback).
    private suspend fun discoverProtectedResourceOrNull(
        config: McpServerConfig,
        serverUrl: String,
        allowInsecureHttp: Boolean,
    ): McpOAuthDiscoveryClient.ProtectedResourceMetadata? = try {
        discoveryClient.discoverProtectedResource(serverUrl, allowInsecureHttp)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        AppLog.i(TAG, "Protected-resource discovery failed; trying server origin: ${failure.message}")
        null
    }

    private suspend fun authorize(config: McpServerConfig, context: Context) = withContext(Dispatchers.IO) {
        val serverUrl = config.serverUrl
        val allowInsecureHttp = config.commonOptions.allowInsecureOAuthHttp
        require(serverUrl.isNotBlank()) { "Server URL is empty, cannot authorize" }

        val protectedResource = discoverProtectedResourceOrNull(config, serverUrl, allowInsecureHttp)
        val issuer = protectedResource?.authorizationServers?.firstOrNull()
            ?: McpOAuthDiscoveryClient.serverOrigin(serverUrl)
            ?: error("Cannot determine the authorization server")
        val metadata = discoveryClient.discoverAuthorizationServer(issuer, allowInsecureHttp)
        val authorizationEndpoint = metadata.authorizationEndpoint
            ?: error("Authorization server is missing authorization_endpoint")
        val tokenEndpoint = metadata.tokenEndpoint
            ?: error("Authorization server is missing token_endpoint")
        requireAllowedEndpoints(metadata, authorizationEndpoint, tokenEndpoint, allowInsecureHttp)
        val scope = config.commonOptions.oauth?.scope
            ?: protectedResource?.scopesSupported?.joinToString(" ")
            ?: metadata.scopesSupported?.joinToString(" ")

        val pkce = oauthClient.generatePkce()
        val state = oauthClient.generateState()
        val resource = McpOAuthDiscoveryClient.canonicalResource(serverUrl)
        val callbackSession = callbackServer.openSession(context, state)
        try {
            val redirectUri = callbackSession.redirectUri
            check(redirectUri == MCP_OAUTH_REDIRECT_URI) {
                "OAuth callback server address mismatch: $redirectUri"
            }
            val existing = config.commonOptions.oauth
            val canReuseClient = existing?.redirectUri == redirectUri && !existing.clientId.isNullOrBlank()
            var clientId = existing?.clientId.takeIf { canReuseClient }
            var clientSecret = existing?.clientSecret.takeIf { canReuseClient }
            if (clientId.isNullOrBlank() && metadata.registrationEndpoint == null &&
                metadata.clientIdMetadataDocumentSupported
            ) {
                // 无动态注册端点时，使用 Client ID Metadata Document（URL 即 client_id）
                clientId = MCP_OAUTH_CLIENT_METADATA_URL
                clientSecret = null
            }
            if (clientId.isNullOrBlank()) {
                val registrationEndpoint = metadata.registrationEndpoint
                    ?: error("Authorization server does not support dynamic registration, and no client_id was preconfigured")
                val registration = oauthClient.registerClient(
                    registrationEndpoint = registrationEndpoint,
                    request = OAuthHttpClient.ClientRegistrationRequest(
                        clientName = config.commonOptions.name.ifBlank { "RikkaHub" },
                        redirectUris = listOf(redirectUri),
                        scope = scope,
                    ),
                    allowInsecureHttp = allowInsecureHttp,
                )
                clientId = registration.clientId
                clientSecret = registration.clientSecret
            }

            persistOAuthState(
                config.id,
                (existing ?: McpOAuthState()).copy(
                    enabled = true,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    authorizationEndpoint = authorizationEndpoint,
                    tokenEndpoint = tokenEndpoint,
                    registrationEndpoint = metadata.registrationEndpoint,
                    redirectUri = redirectUri,
                    scope = scope,
                )
            )

            val authorizationUrl = oauthClient.buildAuthorizationUrl(
                OAuthHttpClient.AuthorizationRequest(
                    authorizationEndpoint = authorizationEndpoint,
                    clientId = clientId,
                    redirectUri = redirectUri,
                    pkce = pkce,
                    state = state,
                    scope = scope,
                    resources = listOf(resource),
                    allowInsecureHttp = allowInsecureHttp,
                )
            )
            withContext(Dispatchers.Main) {
                authorizationLauncher.launch(context, authorizationUrl)
            }

            val callback = callbackSession.awaitCallback(OAUTH_CALLBACK_TIMEOUT)
                ?: error("OAuth authorization timed out")
            callback.error?.let { error(buildAuthorizationError(it, callback.errorDescription)) }
            val code = callback.code ?: error("Authorization failed: no authorization code returned")

            val token = oauthClient.exchangeAuthorizationCode(
                OAuthHttpClient.AuthorizationCodeTokenRequest(
                    tokenEndpoint = tokenEndpoint,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    code = code,
                    codeVerifier = pkce.verifier,
                    redirectUri = redirectUri,
                    resources = listOf(resource),
                    allowInsecureHttp = allowInsecureHttp,
                )
            )
            persistOAuthState(
                config.id,
                McpOAuthState(
                    enabled = true,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    authorizationEndpoint = authorizationEndpoint,
                    tokenEndpoint = tokenEndpoint,
                    registrationEndpoint = metadata.registrationEndpoint,
                    redirectUri = redirectUri,
                    scope = token.scope ?: scope,
                    accessToken = token.accessToken,
                    refreshToken = token.refreshToken,
                    expiresAt = computeExpiry(token.expiresIn),
                )
            )
        } finally {
            withContext(NonCancellable) {
                callbackSession.close()
            }
        }
    }

    private fun buildAuthorizationError(error: String, description: String?): String =
        if (description.isNullOrBlank()) "Authorization failed: $error" else "Authorization failed: $error ($description)"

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
