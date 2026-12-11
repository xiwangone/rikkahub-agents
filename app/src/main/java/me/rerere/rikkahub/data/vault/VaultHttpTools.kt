package me.rerere.rikkahub.data.vault

import me.rerere.common.http.optBoolean
import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.SafeRequestLoggingInterceptor
import me.rerere.common.http.jsonObjectOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.TimeUnit

/**
 * 重定向逐跳守门：只允许跟随到**同源**（scheme / host / port 全同）。
 *
 * 为什么需要：OkHttp 跨源重定向只剥 `Authorization` 一个头，而本工具的凭证头名由
 * `header_name` 决定（`X-Api-Key` 等）。不守门时，首跳 `https://公网/` 放行后对端
 * `302 → http://任意主机/`，凭证头原样跟过去——`insecure_http` 确认与「公网必须 https」
 * 只守了首跳。同源重定向凭证不出源站，照常跟随。
 *
 * 实现约束：OkHttp 要求 network interceptor 恰好调用一次 `proceed()`，不能在跳与跳之间
 * 短路；所以配 `followRedirects(false)` 关掉自动跟随，由本拦截器（application 级，
 * 允许多次 `proceed`）逐跳手动跟随。方法/请求体的改写规则与 OkHttp 自带实现一致
 * （301/302/303 改 GET 并去体，307/308 原样重发）。
 */
internal class SameOriginRedirectGuard(private val origin: HttpUrl) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        var attempt = 0
        while (true) {
            val response = chain.proceed(request)
            val location = response.header("Location")
            val code = response.code
            if (code !in REDIRECT_CODES || location == null) return response
            val target = request.url.resolve(location)
            if (target == null) {
                response.close()
                return blocked(request, location, "unresolvable Location")
            }
            if (!sameOrigin(target)) {
                response.close()
                return blocked(request, target.toString(), null)
            }
            if (++attempt > MAX_HOPS) {
                response.close()
                return blocked(request, target.toString(), "more than $MAX_HOPS redirects")
            }
            request = followUp(response, target)
            response.close()
        }
    }

    private fun sameOrigin(url: HttpUrl): Boolean =
        url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port

    /** 与 OkHttp `buildRedirectRequest` 同规则：301/302/303 改 GET 并去掉请求体相关头，307/308 原样重发。 */
    private fun followUp(response: Response, target: HttpUrl): Request {
        val previous = response.request
        val builder = previous.newBuilder().url(target)
        if (redirectsToGet(previous.method, response.code)) {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        }
        return builder.build()
    }

    /** OkHttp `internal.http.HttpMethod.redirectsToGet` 的同规则副本（internal API 跨模块不可引用）。 */
    private fun redirectsToGet(method: String, code: Int): Boolean = when (code) {
        303 -> method != "PROPFIND"
        307, 308 -> false
        else -> method != "PROPFIND" && method != "QUERY"
    }

    /** 合成响应而不是抛异常：普通 IOException 会被 OkHttp 判为可恢复错误，多路由时重发。 */
    private fun blocked(request: Request, target: String, reason: String?): Response {
        val why = if (reason == null) "different origin ($target)" else "$reason ($target)"
        val text =
            "vault_http_exec: redirect to $why was blocked because the credential header would be " +
                "forwarded there. Call again with that URL if you really want to reach it; it then " +
                "goes through the same scheme/host checks and approval."
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(BLOCKED_CODE)
            .message("Redirect blocked")
            .header("Content-Type", "text/plain; charset=utf-8")
            .body(text.toResponseBody("text/plain; charset=utf-8".toMediaType()))
            .build()
    }

    private companion object {
        const val BLOCKED_CODE = 403
        const val MAX_HOPS = 10
        val REDIRECT_CODES = listOf(300, 301, 302, 303, 307, 308)
    }
}

/**
 * vault_http_exec — 带 Vault 凭证调用 HTTP(S) API（P1）。
 *
 * 安全模型（与 vault_ssh_exec 一致）：
 * - 凭证在 App 进程内解密并注入请求头；AI 只拿到响应
 * - 每次调用需人工审批（needsApproval = true），审批面展示 URL + 凭证名
 * - 响应体经 SecretMasker 掩码（防响应中夹带其他凭证明文）
 * - 审计记录（logAccess）
 * - 凭证须通过目的地绑定（`metaJson.endpoint`，绑定后请求 URL 必须在基址之下）
 *   与类型校验（须为 api-key / cloud-ak 类型），否则拒绝。
 */
fun vaultHttpExecTool(
    context: Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_http_exec",
    description = buildString {
        append("Call an HTTP(S) API using a credential stored in the vault. ")
        append("The credential value is injected as a request header inside the app process (default Authorization: <scheme> <value>); ")
        append("the AI only receives the response. Use for backend services / APIs that require a token or key. ")
        append("The credential must be an api-key (or cloud-ak) credential, and if the credential has an endpoint bound ")
        append("in its metadata, the URL must be under that endpoint. ")
        append("The response body is masked against credential patterns before returning. Approval required before making the request.")
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("method", buildJsonObject {
                    put("type", "string")
                    put("description", "HTTP method: GET/POST/PUT/PATCH/DELETE (default GET)")
                })
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "Full http(s) URL of the API endpoint")
                })
                put("credential_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Vault credential name whose value becomes the request header (see vault_credential_names)")
                })
                put("auth_scheme", buildJsonObject {
                    put("type", "string")
                    put("description", "Header value scheme: Bearer / Token / raw (default Bearer; raw = value used as-is)")
                })
                put("header_name", buildJsonObject {
                    put("type", "string")
                    put("description", "Header name to inject the credential into (default Authorization)")
                })
                put("extra_headers", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional JSON object of extra request headers, e.g. {\"Accept\":\"application/json\"}. Cannot override the credential header.")
                })
                put("body", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional request body (sent as JSON)")
                })
                put("timeout_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Timeout in seconds (default 30, max 120)")
                })
                put("insecure_http", buildJsonObject {
                    put("type", "boolean")
                    put(
                        "description",
                        "Only for plain http:// to a private/LAN host. Sending a credential over plain http " +
                            "exposes it on the link, so the first call to such a host must set this to true to " +
                            "acknowledge that. Once acknowledged the host stays allowed until the app process " +
                            "restarts. Public hosts always require https://."
                    )
                })
            },
            required = listOf("url", "credential_name"),
        )
    },
    needsApproval = { true },
    execute = { params -> runVaultHttpExec(context, repository, (params.jsonObjectOrNull ?: JsonObject(emptyMap()))) },
)

private const val MAX_RESPONSE_BODY = 8192

private val vaultHttpBaseClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .addInterceptor(SafeRequestLoggingInterceptor())
        .build()
}
private const val MAX_TIMEOUT_SECONDS = 120L

private suspend fun runVaultHttpExec(
    context: Context,
    repository: CredentialVaultRepository,
    o: kotlinx.serialization.json.JsonObject,
): List<UIMessagePart> {
    val fail: (String) -> List<UIMessagePart> = { msg -> listOf(UIMessagePart.Text("❌ $msg")) }

    val method = (o.optString("method") ?: "GET").uppercase()
        .takeIf { it in setOf("GET", "POST", "PUT", "PATCH", "DELETE") }
        ?: return fail("method only supports GET/POST/PUT/PATCH/DELETE")
    val url = o.optString("url")?.trim() ?: return fail("url is required")
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
        return fail("url must start with http(s)://")
    }
    // 明文 http：环回放行；私网首次需 insecure_http=true（之后记住该 host，重启清零）；
    // 公网拒绝 —— 凭证会裸发到互联网。私有网放行的理由见 [VaultHttpInsecureAllow]。
    if (url.startsWith("http://")) {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()
        if (host.isNullOrBlank()) return fail("http:// URL must include a host")
        if (!VaultHttpInsecureAllow.isPrivateHost(host)) {
            return fail(
                "Plain http:// is only allowed for loopback / private (LAN) hosts; " +
                    "use https:// for public endpoints (host=$host)"
            )
        }
        // 环回是本机：凭证不出主机，无需额外确认（与“私网”分开判）
        if (!VaultHttpInsecureAllow.isLoopbackHost(host) && !VaultHttpInsecureAllow.isAllowed(host)) {
            if (o.optBoolean("insecure_http") != true) {
                return fail(
                    "Plain http:// to private host $host exposes the credential header on the link. " +
                        "Re-send with insecure_http=true to acknowledge (the approval prompt shows the target). " +
                        "Once acknowledged this host stays allowed until the app process restarts."
                )
            }
            VaultHttpInsecureAllow.allow(host)
        }
    }
    val credName = o.optString("credential_name") ?: return fail("credential_name is required")
    val scheme = o.optString("auth_scheme") ?: "Bearer"
    val headerName = o.optString("header_name") ?: "Authorization"
    val body = o.optString("body").orEmpty()
    val timeout = (o.optInt("timeout_seconds") ?: 30).toLong().coerceIn(5L, MAX_TIMEOUT_SECONDS)

    val extraHeaders = runCatching {
        val raw = o.optString("extra_headers")
        if (raw.isNullOrBlank()) emptyMap()
        else kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject.entries.mapNotNull { (k, v) ->
            (k to ((v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null))
        }.toMap()
    }.getOrElse { return fail("extra_headers must be a valid JSON object") }

    // 取值统一走单点解析器：存在性 / 解密 / 审计一处实现，失败文案一致
    // HTTP_HEADER 现需会话授权：不传 isAuthorized 会直接被拒（AI 能借此代用户对任意服务发请求）；
    // 且按凭证名过滤——受限会话只能用白名单内的凭证。
    // 名字过滤由下面这道门执行（credName 已定）；解析器的检查只是复核"有会话"，
    // 不再重复按名过滤。
    val sessionManager = VaultSessionManager(context)
    if (!sessionManager.hasActiveAuthorization(credName)) {
        return fail("Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool")
    }
    val resolved =
        CredentialResolver(repository) { sessionManager.hasActiveAuthorization() }
            .resolve(
                credName,
                CredentialPurpose.HTTP_HEADER,
                caller = "ai-tool",
                destination = CredentialDestination.Http(url),
                use = CredentialUse.HTTP_HEADER,
            )
    val secret = (resolved as? CredentialResolution.Granted)?.value ?: return fail(resolved.message)

    return try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // 每跳都过同源守门：首跳 URL 已经过上面的明文/公网检查，但 OkHttp 跟随重定向时
            // 不会替 header_name ≠ Authorization 的凭证头做任何保护（见 SameOriginRedirectGuard）
            val httpUrl = url.toHttpUrl()
            val client = vaultHttpBaseClient.newBuilder()
                .connectTimeout(timeout, TimeUnit.SECONDS)
                .readTimeout(timeout, TimeUnit.SECONDS)
                .callTimeout(timeout * 2, TimeUnit.SECONDS)
                // 关掉自动跟随，由 SameOriginRedirectGuard 逐跳守门后再手动跟随
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(SameOriginRedirectGuard(httpUrl))
                .build()
            val reqBuilder = Request.Builder().url(httpUrl)
            val headerValue = if (scheme == "raw") secret else "$scheme $secret"
            reqBuilder.header(headerName, headerValue)
            extraHeaders.forEach { (k, v) ->
                if (!k.equals(headerName, ignoreCase = true)) reqBuilder.header(k, v)
            }
            if (body.isNotBlank()) {
                reqBuilder.method(method, body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            } else {
                reqBuilder.method(method, null)
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val code = resp.code
                val rawBody = resp.body?.string() ?: ""
                val truncated = rawBody.length > MAX_RESPONSE_BODY
                val bodyOut = if (truncated) rawBody.take(MAX_RESPONSE_BODY) + "\n...[truncated ${rawBody.length - MAX_RESPONSE_BODY} chars]" else rawBody
                val maskedBody = SecretMasker.mask(bodyOut, allVaultSecrets(repository))
                val contentType = resp.header("Content-Type") ?: ""
                listOf(
                    UIMessagePart.Text(
                        buildString {
                            append("status=$code")
                            if (contentType.isNotBlank()) append("\ncontent-type=$contentType")
                            if (maskedBody.isNotBlank()) append("\n--- body ---\n$maskedBody")
                            append("\n(Credentials were injected into the request headers and do not appear in this output)")
                        },
                    ),
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        listOf(UIMessagePart.Text("❌ HTTP request failed: ${e.message}"))
    }
}
