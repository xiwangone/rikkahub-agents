package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.addCleartextGate
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * OAuth2 client-credentials 凭证的非敏感配置（落 metaJson 明文列）。
 *
 * 密文值本身就是 client_secret；client_id / token_url / scope / api_base_url
 * 都是标识与地址而非秘密，与 cloud-ak 的 access_key_id 同口径放明文元数据。
 */
internal data class OAuth2ClientConfig(
    val clientId: String,
    val tokenUrl: String,
    val scope: String,
    val apiBaseUrl: String,
    /** 域级委派主体（meta delegated_subject）；进缓存键，不同主体不串 token。 */
    val delegatedSubject: String = "",
) {
    companion object {
        /** 从元数据解析；缺 client_id / token_url 返回 null（调用方显式报错，不静默回落）。 */
        fun fromMeta(meta: Map<String, String>): OAuth2ClientConfig? {
            val clientId = meta["client_id"]?.trim().orEmpty()
            val tokenUrl = meta["token_url"]?.trim().orEmpty()
            if (clientId.isEmpty() || tokenUrl.isEmpty()) return null
            return OAuth2ClientConfig(
                clientId = clientId,
                tokenUrl = tokenUrl,
                scope = meta["scope"]?.trim().orEmpty(),
                apiBaseUrl = meta["api_base_url"]?.trim().orEmpty(),
                delegatedSubject = meta["delegated_subject"]?.trim().orEmpty(),
            )
        }
    }
}

/**
 * refresh-token 凭证密文形态：纯 refresh token，或 JSON
 * {"refresh_token":"...","client_secret":"..."}（机密客户端才需要后者；
 * Google 已安装应用 / Microsoft 公开客户端可只存 refresh token）。
 */
internal data class OAuth2RefreshSecret(val refreshToken: String, val clientSecret: String) {
    companion object {
        fun parse(value: String): OAuth2RefreshSecret? {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith("{")) return OAuth2RefreshSecret(trimmed, "")
            val obj = runCatching { Json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
            val refresh = (obj["refresh_token"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (refresh.isEmpty()) return null
            val secret = (obj["client_secret"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            return OAuth2RefreshSecret(refresh, secret)
        }

        /** 轮换回写形态与原形态一致：带 client_secret 的仍写 JSON，否则纯 token。 */
        fun encode(secret: OAuth2RefreshSecret): String =
            if (secret.clientSecret.isBlank()) {
                secret.refreshToken
            } else {
                kotlinx.serialization.json.buildJsonObject {
                    put("refresh_token", JsonPrimitive(secret.refreshToken))
                    put("client_secret", JsonPrimitive(secret.clientSecret))
                }.toString()
            }
    }
}

/** refresh 换取结果：access token 缓存项 + 服务端轮换的新 refresh token（无轮换为 null）。 */
internal data class OAuth2RefreshResult(val cached: OAuth2CachedToken, val rotatedRefreshToken: String?)

/** 内存缓存的 access token；只存进程内，过期前 [REFRESH_SKEW_MS] 主动刷新。 */
internal data class OAuth2CachedToken(val accessToken: String, val expiresAtMs: Long) {
    fun isUsable(nowMs: Long): Boolean = accessToken.isNotBlank() && nowMs < expiresAtMs - REFRESH_SKEW_MS

    companion object {
        const val REFRESH_SKEW_MS = 60_000L
    }
}

internal object OAuth2TokenClient {

    /**
     * token_url 校验：https 放行；http 只允许环回/私网（与 vault_http_exec 明文口径一致，
     * client_secret 要发给这个地址，公网明文等于裸发）。带 userinfo 拒绝。
     * 返回 null = 通过，否则为拒绝原因。
     */
    fun validateTokenUrl(tokenUrl: String): String? {
        val url = tokenUrl.toHttpUrlOrNull() ?: return "token_url is not a valid http(s) URL"
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            return "token_url must not contain userinfo"
        }
        if (url.scheme == "https") return null
        val host = url.host.lowercase()
        if (VaultHttpInsecureAllow.isPrivateHost(host)) return null
        return "token_url must be https:// (plain http is only allowed for loopback / private hosts)"
    }

    /**
     * api_base_url 目标域校验：填了就要求请求 URL 在基址之下（同 scheme/host/端口、
     * 路径段边界），防 token 被带去别的站；没填不限制（与 endpoint 绑定同口径）。
     */
    fun validateApiTarget(config: OAuth2ClientConfig, requestUrl: String): String? {
        if (config.apiBaseUrl.isBlank()) return null
        if (CredentialBinding.httpEndpointMatches(config.apiBaseUrl, requestUrl)) return null
        return "Request URL is outside the credential api_base_url (${config.apiBaseUrl}); " +
            "the OAuth2 token is not sent to other destinations"
    }

    /**
     * 构造 token 请求（RFC 6749 §4.4 + §2.3.1）：client 认证走 HTTP Basic
     * （client_id:client_secret 先做 application/x-www-form-urlencoded 编码再 Base64），
     * 表单只带 grant_type 与可选 scope，secret 不进表单与 URL。
     */
    fun buildTokenRequest(config: OAuth2ClientConfig, clientSecret: String): Request {
        val basic = Base64.getEncoder().encodeToString(
            "${formEncode(config.clientId)}:${formEncode(clientSecret)}".toByteArray(Charsets.UTF_8),
        )
        val form = FormBody.Builder().add("grant_type", "client_credentials")
        if (config.scope.isNotBlank()) form.add("scope", config.scope)
        return Request.Builder()
            .url(config.tokenUrl)
            .header("Authorization", "Basic $basic")
            .header("Accept", "application/json")
            .post(form.build())
            .build()
    }

    /**
     * refresh_token grant 请求（RFC 6749 §6）：refresh token 只进表单体；
     * 有 client_secret 时 client 认证走 Basic，无则表单带 client_id（公开客户端）。
     */
    fun buildRefreshRequest(config: OAuth2ClientConfig, secret: OAuth2RefreshSecret): Request {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", secret.refreshToken)
        if (config.scope.isNotBlank()) form.add("scope", config.scope)
        val builder = Request.Builder().url(config.tokenUrl).header("Accept", "application/json")
        if (secret.clientSecret.isNotBlank()) {
            val basic = Base64.getEncoder().encodeToString(
                "${formEncode(config.clientId)}:${formEncode(secret.clientSecret)}".toByteArray(Charsets.UTF_8),
            )
            builder.header("Authorization", "Basic $basic")
        } else {
            form.add("client_id", config.clientId)
        }
        return builder.post(form.build()).build()
    }

    /** 解析 refresh 响应：access token 必填，refresh_token 出现即视为轮换。 */
    fun parseRefreshResponse(body: String, nowMs: Long): OAuth2RefreshResult? {
        val cached = parseTokenResponse(body, nowMs) ?: return null
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
        val rotated = (obj?.get("refresh_token") as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
        return OAuth2RefreshResult(cached, rotated)
    }

    private fun formEncode(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())

    /**
     * 解析 token 响应：必须有非空 access_token；expires_in 缺失/非法按 300 秒兜底
     * （宁可多刷新，不拿未知有效期的 token 长期用）。token_type 非 Bearer 时拒绝，
     * 避免把别的形态的令牌当 Bearer 发出。
     */
    fun parseTokenResponse(body: String, nowMs: Long): OAuth2CachedToken? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val token = (obj["access_token"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (token.isEmpty()) return null
        val tokenType = (obj["token_type"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (tokenType.isNotEmpty() && !tokenType.equals("Bearer", ignoreCase = true)) return null
        val expiresInSec = (obj["expires_in"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?.takeIf { it > 0 } ?: DEFAULT_EXPIRES_IN_SEC
        return OAuth2CachedToken(token, nowMs + expiresInSec * 1000)
    }

    /** 从错误响应提取 OAuth2 error 码（只取 error 字段，不回显响应全文，防夹带敏感内容）。 */
    fun parseErrorCode(body: String): String? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return (obj["error"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.take(64)
    }

    private const val DEFAULT_EXPIRES_IN_SEC = 300L

    internal val tokenHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // Token URLs already reject public plain http; the gate keeps the
            // same policy if a caller ever bypasses that validation.
            .addCleartextGate()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            // token 请求不跟随重定向：secret 的 Basic 头不能被 302 带去别处
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /**
     * 真换 token（阻塞 IO，调用方放 IO 线程）。失败抛 [OAuth2TokenException]，
     * 文案只含状态码与 error 码，不含 secret/token；不回落无认证请求。
     */
    /** refresh 换 access token（阻塞 IO）；失败抛错不回落，文案不含 token。 */
    fun fetchRefreshToken(
        config: OAuth2ClientConfig,
        secret: OAuth2RefreshSecret,
        nowMs: Long,
    ): OAuth2RefreshResult {
        validateTokenUrl(config.tokenUrl)?.let { throw OAuth2TokenException(it) }
        tokenHttpClient.newCall(buildRefreshRequest(config, secret)).execute().use { resp ->
            val body = readTokenResponseBody(resp)
            if (!resp.isSuccessful) {
                val code = parseErrorCode(body)
                throw OAuth2TokenException(
                    "OAuth2 refresh request failed: HTTP " + resp.code + if (code != null) " ($code)" else "",
                )
            }
            return parseRefreshResponse(body, nowMs)
                ?: throw OAuth2TokenException("OAuth2 refresh response did not contain a usable access_token")
        }
    }

    fun fetchToken(config: OAuth2ClientConfig, clientSecret: String, nowMs: Long): OAuth2CachedToken {
        validateTokenUrl(config.tokenUrl)?.let { throw OAuth2TokenException(it) }
        val request = buildTokenRequest(config, clientSecret)
        tokenHttpClient.newCall(request).execute().use { resp ->
            val body = readTokenResponseBody(resp)
            if (!resp.isSuccessful) {
                val code = parseErrorCode(body)
                throw OAuth2TokenException(
                    "OAuth2 token request failed: HTTP ${resp.code}" + if (code != null) " ($code)" else "",
                )
            }
            return parseTokenResponse(body, nowMs)
                ?: throw OAuth2TokenException("OAuth2 token response did not contain a usable access_token")
        }
    }
}

/** 限读 token 响应体（上限 [OAuth2TokenClient] 内部常量口径），不无界载入。 */
internal fun readTokenResponseBody(resp: okhttp3.Response): String {
    val input = resp.body?.byteStream() ?: return ""
    input.use {
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (total < buffer.size) {
            val n = it.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return String(buffer, 0, total, Charsets.UTF_8)
    }
}

internal class OAuth2TokenException(message: String) : Exception(message)

/**
 * token 内存缓存：按 凭证名+token_url+client_id+scope+secret 指纹分槽。
 * 槽键只存 secret 的 SHA-256 摘要（前 16 hex），明文不进键；secret / refresh token
 * 轮换后摘要变化，旧槽自然失效，不再复用到自然过期。进程重启清零，不落盘。
 */
internal class OAuth2TokenCache(
    private val fetch: (OAuth2ClientConfig, String, Long) -> OAuth2CachedToken,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val slots = mutableMapOf<String, OAuth2CachedToken>()

    private fun slotKey(
        credentialName: String,
        config: OAuth2ClientConfig,
        secret: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(secret.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
        return "$credentialName\n${config.tokenUrl}\n${config.clientId}\n${config.scope}\n${config.delegatedSubject}\n$digest"
    }

    @Synchronized
    fun tokenFor(credentialName: String, config: OAuth2ClientConfig, clientSecret: String): String {
        val key = slotKey(credentialName, config, clientSecret)
        val now = clock()
        slots[key]?.takeIf { it.isUsable(now) }?.let { return it.accessToken }
        val fresh = fetch(config, clientSecret, now)
        slots[key] = fresh
        return fresh.accessToken
    }

    @Synchronized
    fun usable(credentialName: String, config: OAuth2ClientConfig, secret: String): String? {
        val key = slotKey(credentialName, config, secret)
        return slots[key]?.takeIf { it.isUsable(clock()) }?.accessToken
    }

    @Synchronized
    fun put(
        credentialName: String,
        config: OAuth2ClientConfig,
        token: OAuth2CachedToken,
        secret: String,
    ) {
        slots[slotKey(credentialName, config, secret)] = token
    }

    @Synchronized
    fun clear() = slots.clear()
}

/**
 * 进程级单例缓存（vault_http_exec 共用）。
 *
 * client-credentials 的换取在 [OAuth2TokenCache.tokenFor] 的 synchronized 内
 * 完成，天然串行；refresh-token 换取不在缓存类里（要回写轮换后的新 token），
 * 由 [withRefreshLock] 按凭证名串行：并发两路拿同一旧 refresh token 去换，
 * 轮换型提供方会把第二次视为重放并可能吊销整个 token 家族。
 */
internal object VaultOAuth2Tokens {
    val cache = OAuth2TokenCache(fetch = { config, secret, now ->
        OAuth2TokenClient.fetchToken(config, secret, now)
    })

    private val credentialLocks = mutableMapOf<String, Mutex>()

    private fun credentialLockFor(credentialName: String): Mutex =
        synchronized(credentialLocks) { credentialLocks.getOrPut(credentialName) { Mutex() } }

    /** 同一凭证的 token 兑换单飞；JWT 与 refresh grant 共用锁，避免重复兑换。 */
    suspend fun <T> withCredentialLock(credentialName: String, block: suspend () -> T): T =
        credentialLockFor(credentialName).withLock { block() }

    /** 保留旧调用名，所有 grant 共享凭证级锁。 */
    suspend fun <T> withRefreshLock(credentialName: String, block: suspend () -> T): T =
        withCredentialLock(credentialName, block)
}
