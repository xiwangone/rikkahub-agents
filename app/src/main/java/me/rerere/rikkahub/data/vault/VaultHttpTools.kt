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
import me.rerere.rikkahub.utils.LogRedactor
import me.rerere.common.http.addCleartextGate
import me.rerere.common.http.jsonObjectOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        append("For an oauth2-client-credentials credential (check vault_credential_names first), pass its name as ")
        append("credential_name and call the API URL directly: the app exchanges client_id/client_secret for a Bearer ")
        append("token inside the process (cached until near expiry) and injects Authorization: Bearer; do not fetch ")
        append("a token yourself. Example: an EOS credential with meta token_url=https://auth.eoscloud.io/oauth2/token ")
        append("and api_base_url=https://compute.eoscloud.io can call https://compute.eoscloud.io/v1/... directly. ")
        append("For a cloud-ak credential with meta sign_profile set (volc / aliyun-rpc / tencent-tc3 / huawei / ")
        append("aws-sigv4 / generic-hmac, plus access_key_id and region/service as the profile needs), pass its name ")
        append("and call the API URL directly: the app signs the request inside the process and the secret key never ")
        append("leaves the vault; do not compute signatures yourself. Example: a volc credential with ")
        append("sign_profile=volc, region=cn-beijing, service=ecs can call ")
        append("https://open.volcengineapi.com/?Action=DescribeInstances&Version=2020-04-01 directly. ")
        append("Signing failures return a JSON envelope with code/stage/hint. ")
        append("A basic-auth credential injects Authorization: Basic from metadata username/account plus the stored password. ")
        append("An oauth2-refresh-token credential exchanges its stored refresh token inside the process (Google: token_url=https://oauth2.googleapis.com/token; Microsoft: token_url=https://login.microsoftonline.com/common/oauth2/v2.0/token, both with meta client_id and api_base_url); rotated refresh tokens are written back encrypted. ")
        append("For services that take the key as a URL query parameter, pass query_param (or set metadata query_param) instead of pasting the key into url; the app appends it and masks it in output. ")
        append("Omit auth_scheme/header_name to use the credential metadata posture (header/prefix); url may be a relative path when metadata has endpoint. ")
        append("A multi-fields credential carries several secret fields (check names for fields=...): the app renders its metadata body_template/header_template with {{field}} placeholders in-process; pass body as a JSON object of non-secret parameters only (for example {\"action\":\"infoDomain\"}), never paste field values yourself. Missing fields are listed by name in the error envelope. ")
        append("An mtls-client-cert credential presents its client certificate during the TLS handshake (https only, no credential header is sent); a cookie-session credential injects its Cookie header and fails explicitly once expires_at passes (refresh is manual re-login by the user, never automatic capture); a saml-assertion credential posts its assertion as the SAMLResponse form field (omit body, or place {{saml_response}} in body). ")
        append("Any credential may carry extra named fields (check names for fields=...): put {{field}} placeholders in body or extra_headers, or pass inject_fields as a comma list (single/batch) or * for all fields; selected fields render in-process from metadata body_template/header_template when set. \$\$NAME.field references one field elsewhere. ")
        append("Errors return a JSON envelope {\"error\":{\"code\",\"stage\",\"hint\"}}. Approval required before making the request.")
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
                    put("description", "Full http(s) URL, or a relative path joined onto the credential metadata endpoint; may be omitted when metadata has endpoint+path")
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
                    put("description", "Header name to inject the credential into. Omit to use credential metadata header (legacy default Authorization)")
                })
                put("extra_headers", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional extra request headers as a JSON object (preferred) or JSON string, e.g. {\"Accept\":\"application/json\"}. Cannot override the credential header.")
                })
                put("body", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional request body (default content type application/json)")
                })
                put("content_type", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional body content type, e.g. application/x-www-form-urlencoded or text/plain (default application/json; charset=utf-8)")
                })
                put("query_param", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional query parameter name to inject an api-key credential as, e.g. api_key. Overrides metadata query_param. Do not paste the key into url yourself.")
                })
                put("inject_fields", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional extra-field selection for {{field}} placeholders in body/extra_headers and metadata templates: comma-separated field names, or * for all fields. Omitted = fields named by placeholders.")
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
            required = listOf("credential_name"),
        )
    },
    needsApproval = { true },
    prepareForApproval = { input ->
        // Pre-check vault authorization before the approval card is shown, so an
        // unauthorized call fails here instead of wasting one approval click.
        val name = input.jsonObjectOrNull?.optString("credential_name")
        if (name.isNullOrBlank() || VaultSessionManager(context).hasActiveAuthorization(name)) {
            me.rerere.ai.core.ToolApprovalPreparation.Prepared(input)
        } else {
            me.rerere.ai.core.ToolApprovalPreparation.Failed(
                listOf(
                    UIMessagePart.Text(
                        vaultErrorEnvelope(
                            code = "vault_not_authorized",
                            stage = "approval_precheck",
                            hint = "Complete Vault authorization first (30 minutes or always valid), then call this tool again",
                        ),
                    ),
                ),
            )
        }
    },
    execute = { params -> runVaultHttpExec(context, repository, (params.jsonObjectOrNull ?: JsonObject(emptyMap()))) },
)

private const val MAX_RESPONSE_BODY = 8192

private val vaultHttpBaseClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        // Defense in depth: the tool already rejects public plain http and
        // requires acknowledgement for private hosts; the gate also covers
        // every derived client (mTLS variants) and redirect hops.
        .addCleartextGate()
        .addInterceptor(SafeRequestLoggingInterceptor())
        .build()
}
private const val MAX_TIMEOUT_SECONDS = 120L

private suspend fun runVaultHttpExec(
    context: Context,
    repository: CredentialVaultRepository,
    o: kotlinx.serialization.json.JsonObject,
): List<UIMessagePart> {
    val fail: (String) -> List<UIMessagePart> = { msg ->
        listOf(UIMessagePart.Text(vaultErrorEnvelope("invalid_argument", "validate_params", msg)))
    }

    val method = (o.optString("method") ?: "GET").uppercase()
        .takeIf { it in setOf("GET", "POST", "PUT", "PATCH", "DELETE") }
        ?: return fail("method only supports GET/POST/PUT/PATCH/DELETE")
    val credName = o.optString("credential_name") ?: return fail("credential_name is required")
    // Metadata posture (header/prefix/endpoint/path) supplies defaults; explicit
    // parameters override. Missing entry falls back to legacy defaults and the
    // resolver below reports the missing credential.
    val defaults = vaultHttpDefaultsFor(repository, credName, o)
    val url = defaults.url
    if (url.isBlank()) return fail("url is required (or set endpoint/path in credential metadata)")
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
        return fail("url must start with http(s):// or be a relative path with metadata endpoint set")
    }
    plainHttpRejection(url, o.optBoolean("insecure_http") == true)?.let { return fail(it) }
    val scheme = defaults.scheme
    val headerName = defaults.headerName
    val body = o.optString("body").orEmpty()
    val timeout = (o.optInt("timeout_seconds") ?: 30).toLong().coerceIn(5L, MAX_TIMEOUT_SECONDS)

    val extraHeaders = parseExtraHeaders(o) ?: return fail("extra_headers must be a valid JSON object")

    // URL 与头名先验再解密：userinfo 会把另一套口令发往目的地；头名/头值含
    // 控制字符时 OkHttp 会抛错，提前明确拒绝，不让凭证先解密再失败。
    val parsedUrl = url.toHttpUrlOrNull() ?: return fail("url is not a valid http(s) URL")
    if (parsedUrl.username.isNotEmpty() || parsedUrl.password.isNotEmpty()) {
        return fail("url must not contain userinfo (user:password@host); the vault credential is sent as a header")
    }
    if (!isValidHeaderName(headerName)) return fail("header_name is not a valid HTTP header name")
    if (extraHeaders.any { (k, v) -> !isValidHeaderName(k) || v.any { it == '\r' || it == '\n' } }) {
        return fail("extra_headers contains an invalid header name or value")
    }

    // 取值统一走单点解析器：存在性 / 解密 / 审计一处实现，失败文案一致
    // HTTP_HEADER 现需会话授权：不传 isAuthorized 会直接被拒（AI 能借此代用户对任意服务发请求）；
    // 且按凭证名过滤——受限会话只能用白名单内的凭证。
    // 解析器复核时同样按名过滤：限名会话只能用白名单内的凭证，
    // 不能靠「存在任意会话」在解析层放行。
    val (granted, resolveError) = resolveVaultHttpCredential(context, repository, credName, url)
    if (granted == null) {
        return listOf(
            UIMessagePart.Text(
                vaultErrorEnvelope("credential_unavailable", "resolve_credential", resolveError),
            ),
        )
    }
    val secret = granted.value
    val renderedExtraHeaders = try {
        renderExtraHeaderFields(extraHeaders, granted, o.optString("inject_fields"))
    } catch (e: VaultTypedException) {
        return fail(e.message ?: "invalid inject_fields")
    }
    if (renderedExtraHeaders.any { (k, v) -> !isValidHeaderName(k) || v.any { it == '\r' || it == '\n' } }) {
        return fail("extra_headers contains an invalid header name or value after field rendering")
    }
    // OAuth2 client-credentials：密文是 client_secret，先在进程内换 Bearer token 再注入；
    // 配置缺失/目标域不符/token 换取失败都显式报错，绝不回落无认证或拿 secret 当 token 发。
    val oauth2Config = when (val resolvedConfig = resolveOAuth2Config(granted, credName, url)) {
        is OAuth2ConfigResult.NotOAuth2 -> null
        is OAuth2ConfigResult.Rejected -> return fail(resolvedConfig.reason)
        is OAuth2ConfigResult.Ready -> resolvedConfig.config
    }

    // cloud-ak 且 meta 带 sign_profile：进程内签名注入，SK 不进请求/日志/回显；
    // 配置缺项/目标域不符以统一信封报错，绝不回落拿 SK 当静态头发送。
    val cloudAkConfig = when (val r = resolveCloudAkConfig(granted, credName, url)) {
        is CloudAkConfigResult.NotCloudAk -> null
        is CloudAkConfigResult.Rejected -> return fail(r.reason)
        is CloudAkConfigResult.Ready -> r.config
    }

    val posture = resolveInjectPosture(granted, credName, o, body, url, method)
        .getOrElse { e -> return fail(e.message ?: "invalid injection posture") }
    val basicHeader = posture.basicHeader
    val queryParam = posture.queryParam
    val contentType = posture.contentType
    val effectiveBody = posture.bodyOverride ?: body
    // Refresh-token grant: exchange before the request so a rotated refresh
    // token can be written back encrypted; access token stays in memory cache.
    val refreshToken = resolveRefreshAccessToken(repository, granted, credName, url)
        .getOrElse { e ->
            if (e is CancellationException) throw e
            return fail(e.message ?: "OAuth2 refresh failed")
        }

    return try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // 每跳都过同源守门：首跳 URL 已经过上面的明文/公网检查，但 OkHttp 跟随重定向时
            // 不会替 header_name ≠ Authorization 的凭证头做任何保护（见 SameOriginRedirectGuard）
            val httpUrl = parsedUrl
            val client = buildVaultHttpClient(timeout, httpUrl, posture.mtls)
            val prepared = prepareVaultRequest(
                VaultRequestInput(
                    httpUrl, cloudAkConfig, oauth2Config, credName, secret,
                    method, url, body, scheme, headerName, renderedExtraHeaders,
                    basicHeader, queryParam, refreshToken,
                    typedHeaders = posture.typedHeaders,
                    skipCredentialHeader = posture.skipCredentialHeader,
                ),
            )
            val signed = prepared.signed
            val oauth2Token = prepared.oauth2Token
            val reqBuilder = prepared.builder
            if (effectiveBody.isNotBlank()) {
                reqBuilder.method(
                    method,
                    effectiveBody.toRequestBody(
                        (signed?.headers?.get("Content-Type") ?: contentType ?: "application/json; charset=utf-8")
                            .toMediaType(),
                    ),
                )
            } else {
                reqBuilder.method(method, null)
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                listOf(UIMessagePart.Text(formatVaultHttpResponse(resp, oauth2Token, repository)))
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: CloudAkException) {
        listOf(UIMessagePart.Text("❌ ${e.message}"))
    } catch (e: OAuth2TokenException) {
        listOf(UIMessagePart.Text("❌ ${e.message}"))
    } catch (e: Exception) {
        val safeMessage = safeVaultErrorMessage(e.message, "HTTP request failed")
        listOf(UIMessagePart.Text(vaultErrorEnvelope("http_request_failed", "execute", safeMessage)))
    }
}

/**
 * Per-call client: same-origin redirect guard on every hop, plus the mTLS
 * client identity when present. Platform trust manager and hostname
 * verification stay in force; material never touches disk.
 */
private fun buildVaultHttpClient(
    timeout: Long,
    origin: HttpUrl,
    mtls: VaultMtls.Material?,
): OkHttpClient {
    val builder = vaultHttpBaseClient.newBuilder()
    mtls?.let { material ->
        builder.sslSocketFactory(material.sslContext.socketFactory, material.trustManager)
    }
    return builder
        .connectTimeout(timeout, TimeUnit.SECONDS)
        .readTimeout(timeout, TimeUnit.SECONDS)
        .callTimeout(timeout * 2, TimeUnit.SECONDS)
        // 关掉自动跟随，由 SameOriginRedirectGuard 逐跳守门后再手动跟随
        .followRedirects(false)
        .followSslRedirects(false)
        .addInterceptor(SameOriginRedirectGuard(origin))
        .build()
}

/**
 * Bounded-read, mask, then truncate: masking before truncation keeps a
 * secret split by the display limit from leaking in halves. The exchanged
 * access token is not in the vault, so it is replaced explicitly first.
 */
private suspend fun formatVaultHttpResponse(
    resp: Response,
    oauth2Token: String?,
    repository: CredentialVaultRepository,
): String {
    val (rawBody, streamTruncated) = readBoundedBody(resp)
    val tokenMasked = oauth2Token?.takeIf { it.isNotBlank() }
        ?.let { rawBody.replace(it, "***") } ?: rawBody
    val maskedBody = truncateMaskedBody(
        SecretMasker.mask(tokenMasked, allVaultSecrets(repository)),
        streamTruncated,
    )
    val contentType = resp.header("Content-Type") ?: ""
    return buildString {
        append("status=${resp.code}")
        if (contentType.isNotBlank()) append("\ncontent-type=$contentType")
        if (maskedBody.isNotBlank()) append("\n--- body ---\n$maskedBody")
        append("\n(Credentials were injected into the request headers and do not appear in this output)")
    }
}

/**
 * 通用异常文案进错误信封前的脱敏：异常消息是自由文本，可能夹带请求 URL
 * （含 query 注入的凭证）或键值形态的秘密，按自由文本规则掩码后再回显。
 */
internal fun safeVaultErrorMessage(message: String?, fallback: String): String =
    message?.let { LogRedactor.maskText(it) } ?: fallback

/** 响应体读取上限（字节）：遮罩需要看到展示范围之外的上下文，但不能无界载入。 */
internal const val MAX_RESPONSE_READ_BYTES = 64 * 1024

/** HTTP 头名合法性（RFC 9110 token）；空名与含分隔符/控制字符一律拒绝。 */
internal fun isValidHeaderName(name: String): Boolean =
    name.isNotEmpty() && name.all { it in "!#$%&'*+-.^_`|~" || it.isLetterOrDigit() }

/**
 * 流式限读响应体：最多读 [MAX_RESPONSE_READ_BYTES] 字节，多出的部分不读
 * （连接随 use 关闭）。返回文本与「是否还有未读内容」。
 * 字符集取响应声明，缺省 UTF-8；解码失败按 UTF-8 替换字符处理，不抛错。
 */
internal fun readBoundedBody(resp: Response): Pair<String, Boolean> {
    val body = resp.body ?: return "" to false
    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val buffer = ByteArray(MAX_RESPONSE_READ_BYTES)
    var total = 0
    var truncated = false
    body.byteStream().use { input ->
        while (total < buffer.size) {
            val n = input.read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        if (total == buffer.size && input.read() >= 0) truncated = true
    }
    return String(buffer, 0, total, charset) to truncated
}

/**
 * 遮罩后截断展示：展示上限 [MAX_RESPONSE_BODY] 字符；遮罩后仍超限或流式
 * 读取被截断时附截断提示（不报未读字节数，未读部分没有计数）。
 */
internal fun truncateMaskedBody(masked: String, streamTruncated: Boolean): String {
    val over = masked.length > MAX_RESPONSE_BODY
    if (!over && !streamTruncated) return masked
    val shown = if (over) masked.take(MAX_RESPONSE_BODY) else masked
    return shown + "\n...[truncated]"
}

/** OAuth2 配置解析结果：非 oauth2 类型 / 配置就绪 / 拒绝（原因可直接展示）。 */
private sealed interface OAuth2ConfigResult {
    data object NotOAuth2 : OAuth2ConfigResult
    data class Ready(val config: OAuth2ClientConfig) : OAuth2ConfigResult
    data class Rejected(val reason: String) : OAuth2ConfigResult
}

private fun resolveOAuth2Config(
    granted: CredentialResolution.Granted,
    credName: String,
    url: String,
): OAuth2ConfigResult {
    if (granted.entry.type != CredentialType.OAUTH2_CC &&
        granted.entry.type != CredentialType.OAUTH2_REFRESH
    ) return OAuth2ConfigResult.NotOAuth2
    val config = OAuth2ClientConfig.fromMeta(CredentialMeta.decode(granted.entry.metaJson))
        ?: return OAuth2ConfigResult.Rejected(
            "OAuth2 credential $credName is missing client_id/token_url metadata; " +
                "set them in the credential editor (meta client_id, token_url, optional scope/api_base_url)",
        )
    OAuth2TokenClient.validateApiTarget(config, url)?.let {
        return OAuth2ConfigResult.Rejected(it)
    }
    return OAuth2ConfigResult.Ready(config)
}

/** 构造凭证头值；OAuth2 形态返回 Bearer token 并带回 token 本体供响应掩码。 */
private fun buildCredentialHeader(
    oauth2Config: OAuth2ClientConfig?,
    credName: String,
    secret: String,
    scheme: String,
    refreshAccessToken: String? = null,
): Pair<String, String?> {
    if (refreshAccessToken != null) return "Bearer $refreshAccessToken" to refreshAccessToken
    if (oauth2Config != null) {
        val token = VaultOAuth2Tokens.cache.tokenFor(credName, oauth2Config, secret)
        return "Bearer $token" to token
    }
    return (if (scheme == "raw") secret else "$scheme $secret") to null
}

/** 解析 extra_headers JSON 对象；格式错返回 null（调用方显式报错）。 */
private fun parseExtraHeaders(o: JsonObject): Map<String, String>? = runCatching {
    // Object form preferred; legacy JSON-string form stays accepted.
    val element = o["extra_headers"] ?: return@runCatching emptyMap()
    val obj = when (element) {
        is JsonObject -> element
        is JsonPrimitive -> {
            val raw = element.contentOrNull.orEmpty()
            if (raw.isBlank()) return@runCatching emptyMap()
            kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonObject
        }
        else -> return@runCatching null
    }
    obj.entries.mapNotNull { (k, v) ->
        (k to ((v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null))
    }.toMap()
}.getOrNull()

/** cloud-ak 签名配置解析结果：非签名形态 / 配置就绪 / 拒绝（统一信封文案）。 */
private sealed interface CloudAkConfigResult {
    data object NotCloudAk : CloudAkConfigResult
    data class Ready(val config: CloudAkConfig) : CloudAkConfigResult
    data class Rejected(val reason: String) : CloudAkConfigResult
}

private fun resolveCloudAkConfig(
    granted: CredentialResolution.Granted,
    credName: String,
    url: String,
): CloudAkConfigResult {
    if (granted.entry.type != CredentialType.CLOUD_AK) return CloudAkConfigResult.NotCloudAk
    val meta = CredentialMeta.decode(granted.entry.metaJson)
    // 未设 sign_profile 的 cloud-ak 保持既有静态头注入，不强行签名。
    if (meta["sign_profile"].isNullOrBlank()) return CloudAkConfigResult.NotCloudAk
    val config = CloudAkConfig.fromMeta(meta)
        ?: return CloudAkConfigResult.Rejected(
            CloudAkException(
                code = "missing_signing_config",
                stage = "resolve_config",
                hint = "credential $credName is missing metadata: " +
                    CloudAkConfig.missingFields(meta).joinToString(", ") +
                    "; set them in the credential editor",
            ).message.orEmpty(),
        )
    CloudAkSigner.validateTarget(config, url)?.let {
        return CloudAkConfigResult.Rejected(it.message.orEmpty())
    }
    return CloudAkConfigResult.Ready(config)
}

/** 已注入凭证的请求草稿：builder 已带凭证/签名头与 extra_headers。 */
private data class PreparedVaultRequest(
    val builder: Request.Builder,
    val signed: CloudAkSigned?,
    val oauth2Token: String?,
)

/**
 * 构造带凭证的请求：cloud-ak 签名头（或 aliyun-rpc query 参数）、OAuth2 Bearer、
 * 静态头三选一；extra_headers 不能覆盖任何凭证/签名相关头。
 */
private data class VaultRequestInput(
    val httpUrl: HttpUrl,
    val cloudAkConfig: CloudAkConfig?,
    val oauth2Config: OAuth2ClientConfig?,
    val credName: String,
    val secret: String,
    val method: String,
    val url: String,
    val body: String,
    val scheme: String,
    val headerName: String,
    val extraHeaders: Map<String, String>,
    val basicHeader: String? = null,
    val queryParam: String? = null,
    val refreshAccessToken: String? = null,
    val typedHeaders: Map<String, String> = emptyMap(),
    val skipCredentialHeader: Boolean = false,
)

private fun prepareVaultRequest(input: VaultRequestInput): PreparedVaultRequest {
    val (httpUrl, cloudAkConfig, oauth2Config, credName, secret) = input
    val method = input.method
    val url = input.url
    val body = input.body
    val scheme = input.scheme
    val headerName = input.headerName
    val extraHeaders = input.extraHeaders
    val signed = cloudAkConfig?.let { CloudAkSigner.sign(it, secret, method, url, body) }
    val effectiveUrl = effectiveVaultUrl(httpUrl, input.queryParam, secret, signed)
    val builder = Request.Builder().url(effectiveUrl)
    // OAuth2/签名形态固定 Authorization，忽略 auth_scheme/header_name，
    // 避免把 token/签名塞进自定义头或漏掉前缀。
    val effectiveHeader = if (oauth2Config != null || cloudAkConfig != null) {
        "Authorization"
    } else {
        headerName
    }
    val oauth2Token: String?
    when {
        input.skipCredentialHeader -> {
            input.typedHeaders.forEach { (k, v) -> builder.header(k, v) }
            oauth2Token = null
        }
        signed != null -> {
            signed.headers.forEach { (k, v) -> builder.header(k, v) }
            oauth2Token = null
        }
        input.queryParam != null -> oauth2Token = null
        input.basicHeader != null -> {
            builder.header("Authorization", input.basicHeader)
            oauth2Token = null
        }
        else -> {
            val (headerValue, token) = buildCredentialHeader(
                oauth2Config, credName, secret, scheme, input.refreshAccessToken,
            )
            builder.header(effectiveHeader, headerValue)
            oauth2Token = token
        }
    }
    val protectedHeaders = protectedVaultHeaders(input, signed, effectiveHeader)
    extraHeaders.forEach { (k, v) ->
        if (k.lowercase() !in protectedHeaders) builder.header(k, v)
    }
    return PreparedVaultRequest(builder, signed, oauth2Token)
}

/** Query injection / signed query parameters replace same-name parameters instead of duplicating them. */
private fun effectiveVaultUrl(
    httpUrl: HttpUrl,
    queryParam: String?,
    secret: String,
    signed: CloudAkSigned?,
): HttpUrl = when {
    queryParam != null -> httpUrl.newBuilder()
        .removeAllQueryParameters(queryParam)
        .addQueryParameter(queryParam, secret)
        .build()
    signed != null && signed.queryParams.isNotEmpty() -> httpUrl.newBuilder().apply {
        signed.queryParams.keys.forEach { removeAllQueryParameters(it) }
        signed.queryParams.forEach { (k, v) -> addQueryParameter(k, v) }
    }.build()
    else -> httpUrl
}

/** Headers extra_headers must not override for this injection form. */
private fun protectedVaultHeaders(
    input: VaultRequestInput,
    signed: CloudAkSigned?,
    effectiveHeader: String,
): Set<String> = when {
    input.skipCredentialHeader -> input.typedHeaders.keys.map { it.lowercase() }.toSet()
    signed != null -> signed.headers.keys.map { it.lowercase() }.toSet()
    input.queryParam != null -> emptySet()
    else -> setOf(effectiveHeader.lowercase())
}

/**
 * 明文 http 守门：环回放行；私网首次需 insecure_http=true（之后记住该 host，重启清零）；
 * 公网拒绝 —— 凭证会裸发到互联网。返回拒绝文案，null 表示放行。
 */
private fun plainHttpRejection(url: String, insecureAcknowledged: Boolean): String? {
    if (!url.startsWith("http://")) return null
    val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()
    if (host.isNullOrBlank()) return "http:// URL must include a host"
    if (!VaultHttpInsecureAllow.isPrivateHost(host)) {
        return "Plain http:// is only allowed for loopback / private (LAN) hosts; " +
            "use https:// for public endpoints (host=$host)"
    }
    // 环回是本机：凭证不出主机，无需额外确认（与私网分开判）
    if (!VaultHttpInsecureAllow.isLoopbackHost(host) && !VaultHttpInsecureAllow.isAllowed(host)) {
        if (!insecureAcknowledged) {
            return "Plain http:// to private host $host exposes the credential header on the link. " +
                "Re-send with insecure_http=true to acknowledge (the approval prompt shows the target). " +
                "Once acknowledged this host stays allowed until the app process restarts."
        }
        VaultHttpInsecureAllow.allow(host)
    }
    return null
}

/** Metadata posture defaults for one credential; missing entry keeps legacy defaults. */
private suspend fun vaultHttpDefaultsFor(
    repository: CredentialVaultRepository,
    credName: String,
    o: JsonObject,
): VaultHttpDefaults {
    val meta = repository.getByName(credName)
        ?.let { CredentialMeta.decode(it.metaJson) }
        ?: emptyMap()
    return resolveVaultHttpDefaults(
        meta = meta,
        urlParam = o.optString("url"),
        schemeParam = o.optString("auth_scheme"),
        headerParam = o.optString("header_name"),
    )
}

/** Session authorization plus single-point credential resolution for HTTP use. */
private suspend fun resolveVaultHttpCredential(
    context: Context,
    repository: CredentialVaultRepository,
    credName: String,
    url: String,
): Pair<CredentialResolution.Granted?, String> {
    val sessionManager = VaultSessionManager(context)
    if (!sessionManager.hasActiveAuthorization(credName)) {
        return null to "Complete Vault authorization first (30 minutes or always valid), then call this tool"
    }
    val resolved = CredentialResolver(
        repository,
        isAuthorized = { name -> sessionManager.hasActiveAuthorization(name) },
        biometricGate = vaultBiometricGate(context),
    ).resolve(
        credName,
        CredentialPurpose.HTTP_HEADER,
        caller = "ai-tool",
        destination = CredentialDestination.Http(url),
        use = CredentialUse.HTTP_HEADER,
    )
    val granted = resolved as? CredentialResolution.Granted
    return granted to if (granted == null) resolved.message else ""
}

/**
 * Refresh-token grant resolution for vault_http_exec.
 * Returns the access token, or null when the credential is not a refresh
 * credential. Rotated refresh tokens are written back through the repository
 * (encrypted at rest, same metadata/type/group); a write-back failure is an
 * explicit error rather than silently keeping a possibly-revoked old token.
 */
private suspend fun resolveRefreshAccessToken(
    repository: CredentialVaultRepository,
    granted: CredentialResolution.Granted,
    credName: String,
    url: String,
): Result<String?> =
    // One refresh at a time per credential: concurrent exchanges would replay
    // the same old refresh token, and rotating providers may revoke the family.
    VaultOAuth2Tokens.withRefreshLock(granted.entry.name) {
        resolveRefreshAccessTokenLocked(repository, granted, credName, url)
    }

internal suspend fun resolveRefreshAccessTokenLocked(
    repository: CredentialVaultRepository,
    granted: CredentialResolution.Granted,
    credName: String,
    url: String,
    fetchRefreshToken: (OAuth2ClientConfig, OAuth2RefreshSecret, Long) -> OAuth2RefreshResult =
        { config, refreshSecret, now -> OAuth2TokenClient.fetchRefreshToken(config, refreshSecret, now) },
): Result<String?> {
    if (granted.entry.type != CredentialType.OAUTH2_REFRESH) return Result.success(null)
    // Re-read under the refresh lock: a predecessor may have rotated and
    // written back a newer token, and the entry may have been trashed or
    // deleted while waiting. The granted snapshot is never trusted here.
    val freshEntry = repository.getByName(granted.entry.name)
        ?: return Result.failure(OAuth2TokenException("Credential $credName no longer exists"))
    if (isVaultEntryTrashed(freshEntry.metaJson)) {
        return Result.failure(
            OAuth2TokenException("Credential $credName is in the recycle bin and cannot be used"),
        )
    }
    if (freshEntry.type != CredentialType.OAUTH2_REFRESH) {
        return Result.failure(OAuth2TokenException("Credential $credName changed type during refresh"))
    }
    val config = OAuth2ClientConfig.fromMeta(CredentialMeta.decode(freshEntry.metaJson))
        ?: return Result.failure(
            OAuth2TokenException(
                "OAuth2 refresh credential $credName is missing client_id/token_url metadata; " +
                    "set them in the credential editor (meta client_id, token_url, optional scope/api_base_url)",
            ),
        )
    OAuth2TokenClient.validateApiTarget(config, url)?.let {
        return Result.failure(OAuth2TokenException(it))
    }
    val currentSecret = repository.decryptValue(freshEntry)?.takeIf { it.isNotBlank() }
        ?: return Result.failure(
            OAuth2TokenException("OAuth2 refresh credential $credName has an empty or unreadable stored value"),
        )
    VaultOAuth2Tokens.cache.usable(credName, config, currentSecret)?.let { return Result.success(it) }
    val refreshSecret = OAuth2RefreshSecret.parse(currentSecret)
        ?: return Result.failure(
            OAuth2TokenException("OAuth2 refresh credential $credName has an empty or malformed stored value"),
        )
    val result = try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            fetchRefreshToken(config, refreshSecret, System.currentTimeMillis())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Result.failure(e)
    }
    val rotated = result.rotatedRefreshToken
    // The rotated refresh token is the new slot secret: cache under its digest.
    val effectiveSecret = if (rotated != null && rotated != refreshSecret.refreshToken) {
        val rotatedEncoded = OAuth2RefreshSecret.encode(refreshSecret.copy(refreshToken = rotated))
        val persisted = try {
            repository.updateRefreshTokenIfUnchanged(freshEntry, currentSecret, rotatedEncoded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(
                OAuth2TokenException(
                    "Refresh token rotated but write-back failed (${e.message}); re-save the credential before retrying",
                ),
            )
        }
        if (!persisted) {
            return Result.failure(
                OAuth2TokenException(
                    "Refresh token rotated but credential $credName was deleted or changed during refresh; " +
                        "the rotated token was not written back and must not be used",
                ),
            )
        }
        rotatedEncoded
    } else {
        // No rotation: still refuse if the row changed during the request,
        // so a deleted/trashed credential cannot mint a usable access token.
        if (repository.getByName(freshEntry.name) != freshEntry) {
            return Result.failure(
                OAuth2TokenException("Credential $credName was deleted or changed during refresh"),
            )
        }
        currentSecret
    }
    VaultOAuth2Tokens.cache.put(credName, config, result.cached, effectiveSecret)
    return Result.success(result.cached.accessToken)
}

private data class InjectPosture(
    val basicHeader: String?,
    val queryParam: String?,
    val contentType: String?,
    val typedHeaders: Map<String, String> = emptyMap(),
    val bodyOverride: String? = null,
    val mtls: VaultMtls.Material? = null,
    val skipCredentialHeader: Boolean = false,
)

/** Basic/query/content-type posture validation; errors are envelope-ready hints. */
private fun resolveInjectPosture(
    granted: CredentialResolution.Granted,
    credName: String,
    o: JsonObject,
    callerBody: String,
    url: String,
    method: String,
): Result<InjectPosture> {
    val meta = CredentialMeta.decode(granted.entry.metaJson)
    val secret = granted.value
    val type = CredentialBinding.effectiveType(granted.entry, secret)
    val queryParam = o.optString("query_param")?.trim()?.takeIf { it.isNotBlank() }
        ?: meta["query_param"]?.trim()?.takeIf { it.isNotBlank() }
    if (queryParam != null && type != CredentialType.API_KEY) {
        return Result.failure(
            IllegalArgumentException(
                "query_param injection only applies to api-key credentials; this credential uses its own injection posture",
            ),
        )
    }
    if (queryParam != null && !isValidHeaderName(queryParam)) {
        return Result.failure(IllegalArgumentException("query_param is not a valid parameter name"))
    }
    val contentType = o.optString("content_type")?.trim()?.takeIf { it.isNotBlank() }
    if (contentType != null && runCatching { contentType.toMediaType() }.isFailure) {
        return Result.failure(IllegalArgumentException("content_type is not a valid media type"))
    }
    val typed = runCatching {
        resolveTypedPosture(type, credName, meta, secret, callerBody, url, method, contentType)
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        return Result.failure(e)
    }
    if (typed != null) {
        // Typed forms keep their own injection; extra fields still render
        // into body placeholders when the caller selected them.
        val withFields = runCatching {
            applyFieldInjection(typed, granted, meta, o, callerBody)
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            return Result.failure(e)
        }
        return Result.success(withFields)
    }
    val basicHeader = if (type == CredentialType.BASIC_AUTH) {
        val username = meta["username"]?.trim()?.takeIf { it.isNotBlank() }
            ?: meta["account"]?.trim()?.takeIf { it.isNotBlank() }
            ?: return Result.failure(
                IllegalArgumentException(
                    "basic-auth credential $credName is missing metadata username/account; set it in the credential editor",
                ),
            )
        "Basic " + java.util.Base64.getEncoder()
            .encodeToString("$username:$secret".toByteArray(Charsets.UTF_8))
    } else {
        null
    }
    val classic = InjectPosture(basicHeader, queryParam, contentType)
    val withFields = runCatching {
        applyFieldInjection(classic, granted, meta, o, callerBody)
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        return Result.failure(e)
    }
    return Result.success(withFields)
}

/** Parse inject_fields: absent = placeholder-driven, "*" = all, else names. */
internal fun parseInjectSelection(spec: String?): Set<String>? {
    val text = spec?.trim().orEmpty()
    if (text.isEmpty() || text == "*") return null
    return text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/**
 * Selected field map for placeholder rendering. Without an explicit
 * selection only placeholder-named fields are used; unknown placeholder
 * names fail by name instead of rendering a partial body.
 */
internal fun selectedFieldMap(
    granted: CredentialResolution.Granted,
    spec: String?,
    placeholderNames: List<String>,
): Map<String, String> {
    val explicit = parseInjectSelection(spec)
    val selection = explicit ?: placeholderNames.toSet()
    if (selection.isEmpty()) return emptyMap()
    val blockExpired =
        CredentialMeta.decode(granted.entry.metaJson)["expiry_block"] == "true"
    return VaultMultiValue.selectForInjection(
        granted.fields, selection, System.currentTimeMillis(), blockExpired,
    ).associate { it.name to it.value }
}

/** Render {{field}} placeholders in extra header values. */
internal fun renderExtraHeaderFields(
    headers: Map<String, String>,
    granted: CredentialResolution.Granted,
    spec: String?,
): Map<String, String> {
    val placeholders = headers.values.flatMap { VaultMultiField.placeholderNames(it) }
    if (placeholders.isEmpty() && spec.isNullOrBlank()) return headers
    val fields = selectedFieldMap(granted, spec, placeholders)
    return headers.mapValues { (_, value) ->
        if (VaultMultiField.placeholderNames(value).isEmpty()) {
            value
        } else {
            VaultMultiField.renderTemplate(value, fields)
        }
    }
}

/**
 * Extra-field injection for non-multi types: metadata body/header
 * templates, or {{field}} placeholders in the caller body. The main value
 * is available as {{value}} inside templates only.
 */
private fun applyFieldInjection(
    posture: InjectPosture,
    granted: CredentialResolution.Granted,
    meta: Map<String, String>,
    o: JsonObject,
    callerBody: String,
): InjectPosture {
    val spec = o.optString("inject_fields")
    val bodyTemplate = meta["body_template"]?.trim()?.takeIf { it.isNotBlank() }
    val headerTemplate = meta["header_template"]?.trim()?.takeIf { it.isNotBlank() }
    val bodyPlaceholders = VaultMultiField.placeholderNames(callerBody)
    val nothingToInject = bodyTemplate == null && headerTemplate == null &&
        bodyPlaceholders.isEmpty() && spec.isNullOrBlank()
    if (nothingToInject) {
        return posture
    }
    val placeholderNames = bodyPlaceholders +
        VaultMultiField.placeholderNames(bodyTemplate.orEmpty()) +
        VaultMultiField.placeholderNames(headerTemplate.orEmpty())
    val fields = selectedFieldMap(
        granted, spec, placeholderNames.filter { it != "value" },
    ) + ("value" to granted.value)
    var result = posture
    if (headerTemplate != null) {
        val headerName = meta["header"]?.trim()?.takeIf { it.isNotBlank() }
            ?: throw VaultTypedException(
                "header_template needs metadata header naming the target header",
            )
        val rendered = VaultMultiField.renderTemplate(headerTemplate, fields)
        if (rendered.any { it == '\r' || it == '\n' }) {
            throw VaultTypedException("header value contains a line break; check the field values")
        }
        result = result.copy(typedHeaders = result.typedHeaders + (headerName to rendered))
    }
    val body = when {
        bodyTemplate != null -> VaultMultiField.renderTemplate(
            bodyTemplate, fields, jsonEscape = bodyTemplate.trimStart().startsWith("{"),
        )
        bodyPlaceholders.isNotEmpty() -> VaultMultiField.renderTemplate(
            callerBody, fields, jsonEscape = callerBody.trimStart().startsWith("{"),
        )
        else -> null
    }
    if (body != null) result = result.copy(bodyOverride = body)
    return result
}

/**
 * Injection posture for the typed forms (multi-fields / mTLS / cookie /
 * SAML). Returns null for the classic header/basic/query forms. Every
 * failure is explicit: no silent fallback to sending the raw value.
 */
private fun resolveTypedPosture(
    type: String,
    credName: String,
    meta: Map<String, String>,
    secret: String,
    callerBody: String,
    url: String,
    method: String,
    contentType: String?,
): InjectPosture? = when (type) {
    CredentialType.MULTI -> {
        val injection = VaultMultiField.buildInjection(meta, secret, callerBody)
        requireBodyMethod(method, injection.bodyOverride)
        InjectPosture(
            basicHeader = null,
            queryParam = null,
            contentType = contentType ?: if (injection.bodyOverride != null) {
                "application/json; charset=utf-8"
            } else {
                null
            },
            typedHeaders = injection.headers,
            bodyOverride = injection.bodyOverride,
            skipCredentialHeader = true,
        )
    }
    CredentialType.COOKIE -> {
        val expiry = parseExpiryMs(meta["expires_at"])
        if (expiry != null && System.currentTimeMillis() >= expiry) {
            throw VaultTypedException(
                "cookie-session credential $credName expired at " +
                    "${java.time.Instant.ofEpochMilli(expiry)}; the user must sign in again " +
                    "and update the cookie value (no automatic capture)",
            )
        }
        InjectPosture(
            basicHeader = null,
            queryParam = null,
            contentType = contentType,
            typedHeaders = mapOf("Cookie" to VaultCookieValue.normalize(secret)),
            skipCredentialHeader = true,
        )
    }
    CredentialType.MTLS -> {
        if (!url.startsWith("https://", ignoreCase = true)) {
            throw VaultTypedException(
                "mtls-client-cert credential $credName requires an https:// URL; " +
                    "the client certificate is presented during the TLS handshake",
            )
        }
        InjectPosture(
            basicHeader = null,
            queryParam = null,
            contentType = contentType,
            mtls = VaultMtls.load(secret),
            skipCredentialHeader = true,
        )
    }
    CredentialType.SAML -> {
        val formBody = VaultSamlValue.buildBody(meta, secret, callerBody, System.currentTimeMillis())
        requireBodyMethod(method, formBody)
        InjectPosture(
            basicHeader = null,
            queryParam = null,
            contentType = contentType ?: if (callerBody.trimStart().startsWith("{")) {
                "application/json; charset=utf-8"
            } else {
                "application/x-www-form-urlencoded"
            },
            bodyOverride = formBody,
            skipCredentialHeader = true,
        )
    }
    else -> null
}

private fun requireBodyMethod(method: String, bodyOverride: String?) {
    if (bodyOverride != null && method == "GET") {
        throw VaultTypedException(
            "this credential injects a request body; use POST (or another body-carrying method) instead of GET",
        )
    }
}
