package me.rerere.rikkahub.web

import android.content.Context
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.AuthenticationContext
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.auth.principal
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.isRemoteHostAllowed
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.WebAuthTokenRequest
import me.rerere.rikkahub.web.dto.WebAuthTokenResponse
import me.rerere.rikkahub.web.routes.aiIconRoutes
import me.rerere.rikkahub.web.routes.assetsRoutes
import me.rerere.rikkahub.web.routes.conversationRoutes
import me.rerere.rikkahub.web.routes.eventsRoutes
import me.rerere.rikkahub.web.routes.filesRoutes
import me.rerere.rikkahub.web.routes.folderRoutes
import me.rerere.rikkahub.web.routes.settingsRoutes
import java.security.MessageDigest
import java.util.Date

private const val WEB_JWT_ISSUER = "rikkahub-web"
private const val WEB_JWT_AUDIENCE = "rikkahub-web-client"
private const val WEB_JWT_SUBJECT = "web-access"
internal const val WEB_JWT_TTL_MILLIS = 24L * 60 * 60 * 1000
private const val WEB_ACCESS_TOKEN_QUERY_KEY = "access_token"
private const val WEB_AUTH_PROVIDER_NAME = "auth-jwt"
private const val WEB_AUTH_CHALLENGE_KEY = "rikkahub-web-api"

/**
 * Configure Web API for the Ktor application.
 * This should be called from app module when starting the web server.
 *
 * Example usage:
 * ```
 * startWebServer(port = 8080) {
 *     configureWebApi(context, chatService, conversationRepo, settingsStore, filesManager)
 * }
 * ```
 */
fun Application.configureWebApi(
    context: Context,
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
    vaultRepository: me.rerere.rikkahub.data.vault.CredentialVaultRepository,
    vaultSessionManager: me.rerere.rikkahub.data.vault.VaultSessionManager,
) {
    val authTokenRateLimiter = WebAuthTokenRateLimiter()

    // 网段白名单：webServerAllowedNetworks 非空时，仅放行匹配 CIDR 的来源 IP（默认空 = 不限制）
    // 用插件 + 异常终止（而非 intercept），避免 Ktor 3 pipeline 上下文写法差异
    install(
        createApplicationPlugin("NetworkAllowList") {
            onCall { call ->
                val allowedNetworks = settingsStore.settingsFlow.value.webServerAllowedNetworks
                if (!isRemoteHostAllowed(call.request.local.remoteHost, allowedNetworks)) {
                    throw NetworkNotAllowedException(call.request.local.remoteHost)
                }
            }
        },
    )

    install(ContentNegotiation) {
        json(JsonInstant)
    }

    install(StatusPages) {
        status(HttpStatusCode.NotFound) { call, status ->
            call.respond(status, ErrorResponse("Not Found", status.value))
        }
        exception<ApiException> { call, cause ->
            call.respond(cause.status, ErrorResponse(cause.message, cause.status.value))
        }
        // 根路径静态路由（web 模块 staticResources("/")）收到带 `..` 的请求时，拒绝由 Ktor 自己
        // 抛出：StaticContentResolution.normalisedPath → io.ktor.server.plugins.BadRequestException。
        // 它不是本仓 ApiException 的子类，此前会落进下面的 Throwable 兜底 = 500，用"服务端错误"
        // 表达"客户端非法请求"。这里只补状态码映射：拒绝行为与越界防护本体（在 Ktor 内部）一字未动。
        exception<io.ktor.server.plugins.BadRequestException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(cause.message ?: "Bad request", HttpStatusCode.BadRequest.value),
            )
        }
        exception<NetworkNotAllowedException> { call, cause ->
            call.respond(
                HttpStatusCode.Forbidden,
                ErrorResponse(cause.message ?: "Network not allowed", HttpStatusCode.Forbidden.value),
            )
        }
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(cause.message ?: "Internal server error", 500)
            )
        }
    }

    // Web 服务只要在运行就必须鉴权，loopback 也不例外：Android 的 127.0.0.1
    // 不按 App 隔离，本机其他 App 同样能连。provider 始终注册且从不跳过；
    // 口令逐请求现读，未配置口令或设置尚未加载时一律 fail-closed 拒绝。
    install(Authentication) {
        provider(WEB_AUTH_PROVIDER_NAME) {
            authenticate { authContext ->
                val settings = settingsStore.settingsFlow.value
                if (settings.init) {
                    // 冷启动窗口：读到 dummy 值不等于「关闭」，一律拒绝直到设置真正加载完成
                    authContext.denyWebAuth(
                        AuthenticationFailedCause.NoCredentials,
                        HttpStatusCode.ServiceUnavailable,
                        "Web settings are not loaded",
                    )
                    return@authenticate
                }

                // 支持 `$$凭证名` 引用；逐请求现读，改口令后旧 token 立即失效。
                // 未配置与引用未命中分开报：后者是配置错误，绝不拿字面量当口令/JWT 密钥。
                val passwordResolution =
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs
                        .resolveStrict(settings.webServerAccessPassword)
                val currentPassword = when (passwordResolution) {
                    is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Literal ->
                        passwordResolution.value
                    is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Resolved ->
                        passwordResolution.value
                    else -> ""
                }
                if (currentPassword.isBlank()) {
                    val unresolved =
                        passwordResolution as?
                            me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Unresolved
                    authContext.denyWebAuth(
                        AuthenticationFailedCause.InvalidCredentials,
                        HttpStatusCode.Forbidden,
                        if (unresolved != null) {
                            "Access password credential reference unresolved: $$${unresolved.ref}"
                        } else {
                            "Access password is not configured"
                        },
                    )
                    return@authenticate
                }

                val call = authContext.call
                val token = extractAccessToken(
                    authorizationHeader = call.request.headers[HttpHeaders.Authorization],
                    queryToken = call.request.queryParameters[WEB_ACCESS_TOKEN_QUERY_KEY],
                )
                if (token == null) {
                    authContext.denyWebAuth(
                        AuthenticationFailedCause.NoCredentials,
                        HttpStatusCode.Unauthorized,
                        "Unauthorized",
                    )
                    return@authenticate
                }

                val jwtPrincipal = runCatching { buildWebJwtVerifier(currentPassword).verify(token) }
                    .getOrNull()
                    ?.takeIf { it.subject == WEB_JWT_SUBJECT }
                    ?.let { JWTPrincipal(it) }

                if (jwtPrincipal == null) {
                    authContext.denyWebAuth(
                        AuthenticationFailedCause.InvalidCredentials,
                        HttpStatusCode.Unauthorized,
                        "Unauthorized",
                    )
                } else if (
                    !webScopeAllowsMethod(
                        method = call.request.httpMethod.value,
                        scope = jwtPrincipal.payload.getClaim(WEB_JWT_SCOPE_CLAIM).asString(),
                    )
                ) {
                    // 集中拦截：read 档只能走只读方法，写操作一律 403，
                    // 不依赖每个写路由各自记得校验。
                    authContext.denyWebAuth(
                        AuthenticationFailedCause.InvalidCredentials,
                        HttpStatusCode.Forbidden,
                        "Full scope required",
                    )
                } else {
                    authContext.principal(WEB_AUTH_PROVIDER_NAME, jwtPrincipal)
                }
            }
        }
    }

    routing {
        route("/api") {
            webAuthTokenRoute(settingsStore, authTokenRateLimiter)

            // ai-icon 只回内置品牌图标（按名称匹配 assets，无用户数据），Web UI 用
            // img 标签加载、带不了 JWT 头，故有意放在鉴权外；其余路由都在下方。
            aiIconRoutes(context)

            // Vault 解密 API 已退役：凭证通道迁出 Web 完成——
            // App 内 AI 走 vault_* 直通（不经 Web）；沙箱 vault-get 改用 load-creds.sh 备用。
            // Web 服务恢复纯能力面（chat/files/settings——不含凭证）。

            // 结构上只注册一次；除发 token 与内置图标外，所有路由都经 provider 鉴权
            authenticate(WEB_AUTH_PROVIDER_NAME) {
                conversationRoutes(chatService, conversationRepo, folderRepo, settingsStore)
                folderRoutes(chatService, folderRepo, settingsStore)
                eventsRoutes(chatService, conversationRepo, folderRepo, settingsStore)
                settingsRoutes(settingsStore)
                filesRoutes(filesManager, context)
                assetsRoutes(context)
            }
        }
    }
}

private fun Route.webAuthTokenRoute(
    settingsStore: SettingsStore,
    rateLimiter: WebAuthTokenRateLimiter,
) {
    post("/auth/token") {
        val remoteHost = call.request.local.remoteHost
        val retryAfterMillis = rateLimiter.tryAcquire(remoteHost)
        if (retryAfterMillis > 0) {
            call.response.headers.append(
                HttpHeaders.RetryAfter,
                ((retryAfterMillis + 999) / 1000).toString(),
            )
            call.respond(
                HttpStatusCode.TooManyRequests,
                ErrorResponse("Too many token requests", HttpStatusCode.TooManyRequests.value),
            )
            return@post
        }

        val settings = settingsStore.settingsFlow.value

        // Supports `$$credential-name` references; an unresolved reference is a
        // configuration error, never a literal password or JWT secret.
        val passwordResolution =
            me.rerere.rikkahub.data.vault.VaultProviderKeyRefs
                .resolveStrict(settings.webServerAccessPassword)
        val accessPassword = when (passwordResolution) {
            is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Literal ->
                passwordResolution.value
            is me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Resolved ->
                passwordResolution.value
            else -> ""
        }
        if (accessPassword.isBlank()) {
            val unresolved =
                passwordResolution as?
                    me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.Resolution.Unresolved
            throw BadRequestException(
                if (unresolved != null) {
                    "Access password credential reference unresolved: $$${unresolved.ref}"
                } else {
                    "Access password is not configured"
                },
            )
        }

        val request = call.receive<WebAuthTokenRequest>()
        if (!secureEquals(request.password, accessPassword)) {
            rateLimiter.recordFailure(remoteHost)
            throw UnauthorizedException("Invalid password")
        }
        rateLimiter.recordSuccess(remoteHost)

        val requestedScope =
            request.scope?.lowercase()?.takeIf { it == WEB_SCOPE_READ || it == WEB_SCOPE_FULL } ?: WEB_SCOPE_READ
        val (token, expiresAt) = createWebJwt(accessPassword, requestedScope, resolveWebClient(request.client))
        call.respond(
            HttpStatusCode.OK,
            WebAuthTokenResponse(token = token, expiresAt = expiresAt),
        )
    }
}

/**
 * 权限档与请求方法的放行判定：只读方法（GET/HEAD/OPTIONS）read 档可用，
 * 其余方法（POST/PUT/PATCH/DELETE 等写操作）必须 full 档；scope 缺失或
 * 未知值按 read 处理，不意外获得写权限。
 */
internal fun webScopeAllowsMethod(method: String, scope: String?): Boolean =
    method.uppercase() in setOf("GET", "HEAD", "OPTIONS") ||
        scope?.lowercase() == WEB_SCOPE_FULL

private fun createWebJwt(
    secret: String,
    scope: String = WEB_SCOPE_READ,
    client: String = WEB_CLIENT_API,
): Pair<String, Long> {
    val now = System.currentTimeMillis()
    val expiresAt = now + WEB_JWT_TTL_MILLIS
    val token = JWT.create()
        .withIssuer(WEB_JWT_ISSUER)
        .withAudience(WEB_JWT_AUDIENCE)
        .withSubject(WEB_JWT_SUBJECT)
        .withClaim(WEB_JWT_SCOPE_CLAIM, scope)
        .withClaim(WEB_JWT_CLIENT_CLAIM, client)
        .withIssuedAt(Date(now))
        .withExpiresAt(Date(expiresAt))
        .sign(Algorithm.HMAC256(secret))
    return token to expiresAt
}

private fun buildWebJwtVerifier(secret: String): JWTVerifier {
    return JWT.require(Algorithm.HMAC256(secret))
        .withIssuer(WEB_JWT_ISSUER)
        .withAudience(WEB_JWT_AUDIENCE)
        .withSubject(WEB_JWT_SUBJECT)
        .build()
}

private fun extractBearerToken(authorizationHeader: String?): String? {
    if (authorizationHeader.isNullOrBlank()) return null
    val prefix = "Bearer "
    if (!authorizationHeader.startsWith(prefix, ignoreCase = true)) return null
    return authorizationHeader.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
}

private fun extractAccessToken(authorizationHeader: String?, queryToken: String?): String? {
    return extractBearerToken(authorizationHeader)
        ?: queryToken?.trim()?.takeIf { it.isNotEmpty() }
}

private fun secureEquals(left: String, right: String): Boolean {
    return MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))
}

/**
 * 登记一次认证拒绝：状态码与响应体沿用原 `jwt { challenge { … } }` 的形状
 * （ErrorResponse，不带 WWW-Authenticate）。challenge 函数由 Ktor 在「路由层级没有任何
 * provider 给出 principal」时才执行，因此这里只登记，不直接 respond。
 */
private fun AuthenticationContext.denyWebAuth(
    cause: AuthenticationFailedCause,
    status: HttpStatusCode,
    message: String,
) {
    challenge(WEB_AUTH_CHALLENGE_KEY, cause) { challenge, call ->
        call.respond(status, ErrorResponse(message, status.value))
        challenge.complete()
    }
}


// ========== 权限档（scope）与网段白名单工具 ==========

/** JWT 中的权限档 claim 名 */
const val WEB_JWT_SCOPE_CLAIM = "scope"

/** 只读：GET 类能力 */
const val WEB_SCOPE_READ = "read"

/** 完全授权：写类能力（发消息/写文件/改设置/SSH 执行） */
const val WEB_SCOPE_FULL = "full"

/** 读取当前请求的权限档（缺失视为只读，避免历史 token 意外获得写权限） */
fun ApplicationCall.currentScope(): String =
    principal<JWTPrincipal>()?.payload?.getClaim(WEB_JWT_SCOPE_CLAIM)?.asString()
        ?.lowercase()
        ?.takeIf { it == WEB_SCOPE_READ || it == WEB_SCOPE_FULL }
        ?: WEB_SCOPE_READ

/** JWT 中的客户端类型 claim 名 */
const val WEB_JWT_CLIENT_CLAIM = "client"

/** Web 界面登录会话 */
const val WEB_CLIENT_UI = "web-ui"

/** Web API 调用（缺失/未知一律按此处理，旧令牌同样归入此类） */
const val WEB_CLIENT_API = "api"

/**
 * 归一化登录时声明的客户端类型：只有明确声明 web-ui 才记为 Web 界面
 * 会话，其余（缺失、api、未知值）一律按 Web API。与 scope 同级，
 * 声明者须先通过口令校验；Web 界面预审另有默认关的单独开关把关。
 */
internal fun resolveWebClient(requested: String?): String =
    if (requested?.lowercase() == WEB_CLIENT_UI) WEB_CLIENT_UI else WEB_CLIENT_API

/** 客户端类型 → 生成发起来源：Web 界面会话与 Web API 分开，API 永不预审。 */
internal fun conversationOriginForWebClient(client: String?): ConversationOrigin =
    if (resolveWebClient(client) == WEB_CLIENT_UI) {
        ConversationOrigin.WEB_UI
    } else {
        ConversationOrigin.WEB_API
    }

/** 读取当前请求的发起来源（令牌无 client claim 时按 Web API）。 */
fun ApplicationCall.currentConversationOrigin(): ConversationOrigin =
    conversationOriginForWebClient(
        principal<JWTPrincipal>()?.payload?.getClaim(WEB_JWT_CLIENT_CLAIM)?.asString(),
    )

/** 写类路由前置校验（纵深防御）：非 full 权限直接 403 并返回 true（调用方应 return）。
 * 常规写路由已由 authenticate 层集中拦截，这里保留给需要显式校验的调用方。 */
suspend fun ApplicationCall.denyUnlessFullScope(): Boolean {
    if (currentScope() == WEB_SCOPE_FULL) return false
    respond(
        HttpStatusCode.Forbidden,
        ErrorResponse("Full scope required", HttpStatusCode.Forbidden.value),
    )
    return true
}

/** 来源 IP 不在允许网段内时抛出，由 StatusPages 映射为 403 */
class NetworkNotAllowedException(remoteHost: String) :
    RuntimeException("Network not allowed: $remoteHost")
