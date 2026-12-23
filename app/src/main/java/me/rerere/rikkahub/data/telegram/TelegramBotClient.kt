package me.rerere.rikkahub.data.telegram

import me.rerere.common.android.SafeRequestLoggingInterceptor
import me.rerere.rikkahub.data.log.AppLog

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import me.rerere.common.http.CleartextGate
import me.rerere.common.http.addCleartextGate
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal Telegram Bot API client. Direct HTTPS calls per https://core.telegram.org/bots/api —
 * no third-party bot framework. Returns parsed JSON `result` on success, throws TelegramApiException
 * on Telegram-side errors. Long-poll-friendly: getUpdates uses a separate OkHttpClient with a
 * read-timeout long enough to honor the server-side timeout.
 */
/**
 * Telegram Bot API non-2xx envelope. `retryAfterSec` is set when the server returned
 * `parameters: { retry_after }` on a 429 — callers can honor flood-wait timing precisely
 * instead of guessing a backoff.
 */
class TelegramApiException(
    val errorCode: Int,
    val description: String,
    val retryAfterSec: Int? = null,
) : RuntimeException("Telegram API $errorCode: $description")

/**
 * 解析 Bot API 响应信封并返回 `result`。信封形状畸形（非 JSON、顶层非对象、
 * ok/error_code/description/parameters 类型错位）一律收敛为 [TelegramApiException]，
 * 不让裸转型异常绕过调用方按 errorCode/retryAfter 的分流。
 */
internal fun parseTelegramEnvelope(raw: String, method: String, json: Json): JsonElement {
    val obj = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
        ?: throw TelegramApiException(-1, "malformed response for $method")
    if (obj["ok"].telegramBooleanOrNull() != true) {
        val code = obj["error_code"].telegramIntOrNull() ?: -1
        val desc = obj["description"].telegramStringOrNull() ?: "unknown"
        val retryAfter = (obj["parameters"] as? JsonObject)?.get("retry_after")
            .telegramIntOrNull()
        throw TelegramApiException(code, desc, retryAfter)
    }
    return obj["result"]
        ?: throw TelegramApiException(-1, "Telegram API returned ok:true without result for $method")
}

/** 真字符串字段读取：数字/布尔/JsonNull/容器一律降级为缺失，不读作 "123"/"true"/"null"。 */
internal fun JsonElement?.telegramStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** 真数字字段读取：带引号的数字串是形状畸形，降级为缺失而非按数值采信。 */
internal fun JsonElement?.telegramLongOrNull(): Long? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

internal fun JsonElement?.telegramIntOrNull(): Int? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

internal fun JsonElement?.telegramBooleanOrNull(): Boolean? =
    (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

/**
 * `result` 形状解包：与方法契约不符（对象方法回了布尔、数组方法回了对象等）
 * 统一收敛为 [TelegramApiException]，不让裸转型异常绕过调用方的错误分流。
 */
internal fun telegramResultObject(result: JsonElement, method: String): JsonObject =
    result as? JsonObject
        ?: throw TelegramApiException(-1, "malformed result for $method: expected object")

internal fun telegramResultArray(result: JsonElement, method: String): JsonArray =
    result as? JsonArray
        ?: throw TelegramApiException(-1, "malformed result for $method: expected array")

internal fun telegramResultBoolean(result: JsonElement, method: String): Boolean =
    result.telegramBooleanOrNull()
        ?: throw TelegramApiException(-1, "malformed result for $method: expected boolean")

/** 单条 update 非对象时跳过该条，不拖垮整批（其余 update 的 offset 照常推进）。 */
internal fun telegramUpdateObjects(updates: JsonArray): List<JsonObject> =
    updates.mapNotNull { it as? JsonObject }

/**
 * Resolves a [TelegramBotConfig]'s proxy fields to a [Proxy], scoped to TelegramBotClient's
 * own OkHttp clients only. Returns null when disabled, or when enabled with a blank host or a
 * port outside 1..65535 — callers must log that case and continue without a proxy rather than
 * crash the bot service. Authenticated SOCKS5 is intentionally unsupported (see
 * [TelegramBotConfig] doc); HTTP-proxy basic auth is applied separately via proxyAuthenticator.
 */
internal fun telegramProxyOrNull(cfg: TelegramBotConfig): Proxy? {
    if (!cfg.proxyEnabled) return null
    if (cfg.proxyHost.isBlank() || cfg.proxyPort !in 1..65535) return null
    val type = if (cfg.proxyType == "HTTP") Proxy.Type.HTTP else Proxy.Type.SOCKS
    return Proxy(type, InetSocketAddress.createUnresolved(cfg.proxyHost, cfg.proxyPort))
}

internal fun resolveTelegramProxyPassword(
    raw: String,
    resolve: (String) -> String? = { me.rerere.rikkahub.data.vault.VaultProviderKeyRefs.resolveOrNull(it) },
): String? = resolve(raw)

/** Official Bot API endpoint, used when no custom base URL is configured. */
internal const val TELEGRAM_OFFICIAL_API_BASE = "https://api.telegram.org"

/** Why a custom Bot API base URL was rejected. */
internal enum class TelegramApiBaseUrlError { INVALID, CLEARTEXT_PUBLIC }

/**
 * Validate and normalize a user-entered custom Bot API base URL.
 *
 * Blank input is valid and normalizes to "" (official endpoint). A non-blank
 * value must be an absolute http(s) URL with a host, no userinfo/query/fragment;
 * a path prefix is allowed for reverse-proxy mounts. Plain http is only accepted
 * for loopback/private/link-local hosts (same classification as [CleartextGate]):
 * the bot token travels in the URL path, so it must not cross the public
 * internet unencrypted. Returns the normalized URL (no trailing slash), or null
 * when [telegramApiBaseUrlError] reports a problem.
 */
internal fun normalizeTelegramApiBaseUrl(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (telegramApiBaseUrlError(trimmed) != null) return null
    return trimmed.trimEnd('/')
}

internal fun telegramApiBaseUrlError(raw: String): TelegramApiBaseUrlError? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.any { it.isWhitespace() }) return TelegramApiBaseUrlError.INVALID
    val uri = runCatching { URI(trimmed) }.getOrNull()
        ?: return TelegramApiBaseUrlError.INVALID
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return TelegramApiBaseUrlError.INVALID
    val host = uri.host ?: return TelegramApiBaseUrlError.INVALID
    if (uri.userInfo != null || uri.query != null || uri.fragment != null) {
        return TelegramApiBaseUrlError.INVALID
    }
    if (uri.port != -1 && uri.port !in 1..65535) return TelegramApiBaseUrlError.INVALID
    val path = uri.path.orEmpty()
    if (path.split('/').any { it == ".." || it == "." }) {
        return TelegramApiBaseUrlError.INVALID
    }
    if (scheme == "http" && !CleartextGate.isDirectCleartextHost(host)) {
        return TelegramApiBaseUrlError.CLEARTEXT_PUBLIC
    }
    return null
}

/**
 * Effective Bot API base for [raw] config value. Blank resolves to the official
 * endpoint; an invalid stored value throws instead of silently falling back, so
 * a misconfiguration is visible rather than quietly routing the token elsewhere.
 */
internal fun telegramEffectiveApiBase(raw: String): String {
    // The stored value is not echoed into the error: an invalid legacy
    // value can carry userinfo or a query string, and exception text
    // reaches logs and error surfaces.
    val normalized = normalizeTelegramApiBaseUrl(raw)
        ?: throw TelegramApiException(
            -1,
            "custom Telegram Bot API base URL is invalid; " +
                "check the Telegram settings (https, no credentials or query)",
        )
    return normalized.ifEmpty { TELEGRAM_OFFICIAL_API_BASE }
}

/**
 * Log-safe form of an effective API base: scheme, host and effective
 * port only. A reverse-proxy mount can carry an access key in its
 * path prefix, so the path never reaches the app log.
 */
internal fun telegramApiBaseForLog(base: String): String {
    val uri = runCatching { URI(base) }.getOrNull() ?: return "unparseable"
    val scheme = uri.scheme?.lowercase() ?: return "unparseable"
    val host = uri.host ?: return "unparseable"
    val port = when {
        uri.port != -1 -> uri.port
        scheme == "https" -> 443
        else -> 80
    }
    val displayHost = if (host.contains(':')) "[$host]" else host
    return "$scheme://$displayHost:$port"
}

internal fun telegramBotApiUrl(rawBase: String, token: String): String =
    telegramEffectiveApiBase(rawBase) + "/bot" + token

internal fun telegramFileApiUrl(rawBase: String, token: String, filePath: String): String =
    telegramEffectiveApiBase(rawBase) + "/file/bot" + token + "/" + filePath.trimStart('/')

/** Replace [token] occurrences in [text] with a redaction marker. */
internal fun redactTelegramToken(text: String, token: String): String =
    if (token.isNotBlank() && text.contains(token)) {
        text.replace(token, "***REDACTED***")
    } else {
        text
    }


class TelegramBotClient(
    private val tokenProvider: () -> String,
    private val configProvider: () -> TelegramBotConfig,
) {
    private val tag = "TelegramBotClient"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    // Resolved once at construction, not per-request like tokenProvider: OkHttp bakes the
    // proxy into the client at build time, so changing it requires restarting the bot (see
    // SettingTelegramPage, which locks the proxy fields while the bot is running).
    private val proxyConfig: TelegramBotConfig =
        runCatching { configProvider() }.getOrDefault(TelegramBotConfig())
    // The API base URL is read per request (like the token), not snapshotted:
    // this client is a process-wide singleton, so a snapshot would silently
    // ignore an endpoint change until process death.
    @Volatile
    private var lastLoggedApiBase: String? = null

    private fun apiBaseUrl(): String {
        val cfg = runCatching { configProvider() }.getOrDefault(TelegramBotConfig())
        val base = telegramEffectiveApiBase(cfg.apiBaseUrl)
        if (base != lastLoggedApiBase) {
            lastLoggedApiBase = base
            AppLog.i(tag, "Telegram Bot API base: " + telegramApiBaseForLog(base))
        }
        return base
    }

    private val resolvedProxy: Proxy? = telegramProxyOrNull(proxyConfig).also { resolved ->
        if (proxyConfig.proxyEnabled && resolved == null) {
            AppLog.w(tag, "Telegram proxy enabled but host/port invalid; continuing without a proxy")
        }
    }

    private fun OkHttpClient.Builder.applyTelegramProxy(): OkHttpClient.Builder = apply {
        val p = resolvedProxy ?: return@apply
        proxy(p)
        if (proxyConfig.proxyType == "HTTP" && proxyConfig.proxyUsername.isNotBlank()) {
            val password = resolveTelegramProxyPassword(proxyConfig.proxyPassword)
            if (password == null) {
                // 引用未命中：不发代理鉴权并明示，不把 $$字面量当密码。
                AppLog.w(
                    tag,
                    "Telegram proxy password credential reference unresolved: " +
                        proxyConfig.proxyPassword.trim(),
                )
                return@apply
            }
            val credential = Credentials.basic(
                proxyConfig.proxyUsername,
                password,
            )
            proxyAuthenticator { _, response ->
                response.request.newBuilder()
                    .header("Proxy-Authorization", credential)
                    .build()
            }
        }
    }

    private val shortClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // End-to-end cap. readTimeout only catches gaps BETWEEN bytes; downloadFile streams
        // Telegram-hosted files up to the 50 MB cap, so a path that trickles bytes just under
        // the 30s readTimeout window could stay alive far longer than intended. 10 min is
        // generous enough for a large file on slow mobile data yet bounds the worst case so a
        // stuck call can never wedge the request forever.
        .callTimeout(10, TimeUnit.MINUTES)
        .applyTelegramProxy()
        // 最小请求日志：只记 host + 状态码 + 耗时。Bot token 在 URL path 里，
        // maskUrl 只掩 query，完整拦截器会把 token 记进日志。
        .addCleartextGate()
        .addInterceptor(SafeRequestLoggingInterceptor())
        .build()
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }

    private val pollClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)   // server-side max 50s + headroom
        // End-to-end cap on the whole call. readTimeout only catches gaps BETWEEN bytes;
        // a hostile/buggy network path can keep the connection alive with periodic single
        // bytes below the readTimeout window and the long-poll never returns. callTimeout
        // is enforced regardless of byte arrival pattern, so the poll-loop can never sit
        // silently for more than ~2 minutes — the catch in pollLoop bumps the backoff and
        // retries. Without this the bot looks dead from the user's POV until the OS
        // eventually evicts the socket.
        .callTimeout(120, TimeUnit.SECONDS)
        .applyTelegramProxy()
        // 最小请求日志：只记 host + 状态码 + 耗时（同 shortClient，token 在 path 里）。
        .addCleartextGate()
        .addInterceptor(SafeRequestLoggingInterceptor())
        .build()
        .also { me.rerere.rikkahub.utils.NetworkChangeMonitor.register(it) }

    /**
     * 取可用 bot token：未配置或 `$$引用` 未命中（上层解析给空串）时抛配置错误，
     * 不发出请求——更不把引用字面量拼进 URL。
     */
    private fun requireToken(): String {
        val token = tokenProvider()
        if (token.isBlank()) {
            throw TelegramApiException(
                -1,
                "Telegram bot token is not configured or its credential reference is unresolved",
            )
        }
        return token
    }

    private fun base() = apiBaseUrl() + "/bot" + requireToken()

    /**
     * Replace the live bot token in any string with "***REDACTED***". Used at the boundary
     * of every network call so the token can't escape into a stack trace, IOException
     * message, or crash report. OkHttp generally doesn't include the request URL in its
     * IOException messages, but better safe than sorry — a wrong logging interceptor or a
     * future OkHttp change could otherwise expose the token.
     */
    private fun redactToken(s: String?): String {
        if (s.isNullOrEmpty()) return s.orEmpty()
        val token = try { tokenProvider() } catch (t: Throwable) {
            AppLog.w(tag, "tokenProvider failed while redacting token", t)
            ""
        }
        return redactTelegramToken(s, token)
    }

    /** Like [redactToken] but produces a fresh IOException so the (immutable) message is scrubbed. */
    private fun redactException(e: IOException): IOException {
        val msg = e.message
        val token = try { tokenProvider() } catch (t: Throwable) {
            AppLog.w(tag, "tokenProvider failed while redacting exception", t)
            ""
        }
        if (token.isBlank() || msg == null || !msg.contains(token)) return e
        return IOException(redactToken(msg), e.cause)
    }

    /** Verify the token by calling getMe. Returns the bot info JSON. */
    suspend fun getMe(): JsonObject =
        telegramResultObject(call(shortClient, "getMe", buildJsonObject {}), "getMe")

    /**
     * Long-poll for new updates. Suspends up to ~50s on the server side. Returns the array
     * of updates (possibly empty) and the recommended next offset.
     */
    suspend fun getUpdates(offset: Long, timeoutSec: Int = 30): JsonArray {
        val body = buildJsonObject {
            put("offset", offset)
            put("timeout", timeoutSec)
            // We handle: inbound messages, inline-keyboard taps, and bot-membership
            // transitions (so we can detect when the user blocks the bot or removes
            // it from a group — the only signal the Bot API gives us before subsequent
            // sendMessage calls start failing). Everything else is dropped by the poll
            // loop's offset bump.
            put("allowed_updates", buildJsonArray {
                add("message")
                add("callback_query")
                add("my_chat_member")
            })
        }
        return telegramResultArray(call(pollClient, "getUpdates", body), "getUpdates")
    }

    suspend fun sendMessage(
        chatId: Long,
        text: String,
        parseMode: String? = null,
        replyToMessageId: Long? = null,
        replyMarkup: JsonObject? = null,
    ): JsonObject = call(shortClient, "sendMessage", buildJsonObject {
        put("chat_id", chatId)
        put("text", text)
        if (parseMode != null) put("parse_mode", parseMode)
        // Bot API 7.0 replaced `reply_to_message_id` with the `reply_parameters` object,
        // which carries the same `message_id` plus optional cross-chat / fallback fields.
        // The legacy field is still accepted by the server, but the documented shape is
        // `reply_parameters` and that is what we now send.
        if (replyToMessageId != null) {
            put("reply_parameters", buildJsonObject {
                put("message_id", replyToMessageId)
            })
        }
        // reply_markup carries the inline keyboard JSON used for tool-approval prompts.
        // Format: {"inline_keyboard": [[{"text": "...", "callback_data": "..."}, ...]]}.
        // Telegram caps callback_data at 64 bytes per button.
        if (replyMarkup != null) put("reply_markup", replyMarkup)
    }).let { telegramResultObject(it, "sendMessage") }

    /**
     * Acknowledge a callback_query (inline-keyboard tap). Telegram REQUIRES this within
     * ~15s of the callback or the user sees a perpetual loading spinner on the button.
     * The optional [text] shows as a small toast over the chat for ~5s.
     */
    suspend fun answerCallbackQuery(
        callbackQueryId: String,
        text: String? = null,
        showAlert: Boolean = false,
    ): Boolean = try {
        call(shortClient, "answerCallbackQuery", buildJsonObject {
            put("callback_query_id", callbackQueryId)
            if (text != null) put("text", text)
            put("show_alert", showAlert)
        }).let { telegramResultBoolean(it, "answerCallbackQuery") }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false  // best-effort; the flow doesn't depend on the ack
    }

    /** Show the "typing..." indicator in the user's Telegram chat. Auto-clears after ~5s on
     *  Telegram's side, so callers should re-send periodically while doing long work.
     *  Telegram returns a bare Bool for this method — calling .jsonObject on a JsonPrimitive
     *  throws, which is why earlier revisions silently swallowed every typing-indicator call. */
    suspend fun sendChatAction(chatId: Long, action: String = "typing"): Boolean =
        call(shortClient, "sendChatAction", buildJsonObject {
            put("chat_id", chatId)
            put("action", action)
        }).let { telegramResultBoolean(it, "sendChatAction") }

    suspend fun sendPhoto(chatId: Long, file: File, caption: String? = null): JsonObject =
        callMultipart(shortClient, "sendPhoto", chatId, "photo", file, "image/jpeg", caption)

    suspend fun sendDocument(chatId: Long, file: File, caption: String? = null): JsonObject =
        callMultipart(shortClient, "sendDocument", chatId, "document", file, "application/octet-stream", caption)

    /** Telegram returns Bool for setMyCommands / deleteMyCommands. Calling .jsonObject on a
     *  JsonPrimitive throws — that bug surfaced as "issues setting /commands". */
    suspend fun setMyCommands(commands: List<Pair<String, String>>): Boolean =
        call(shortClient, "setMyCommands", buildJsonObject {
            put("commands", buildJsonArray {
                commands.forEach { (cmd, desc) ->
                    addJsonObject {
                        put("command", cmd)
                        put("description", desc)
                    }
                }
            })
        }).let { telegramResultBoolean(it, "setMyCommands") }

    suspend fun getMyCommands(): JsonArray =
        telegramResultArray(call(shortClient, "getMyCommands", buildJsonObject {}), "getMyCommands")

    suspend fun deleteMyCommands(): Boolean =
        telegramResultBoolean(call(shortClient, "deleteMyCommands", buildJsonObject {}), "deleteMyCommands")

    /**
     * Edit the text of a previously sent bot message in place. Returns the message object on
     * success. Treats Telegram's "message is not modified" error as a benign no-op — that
     * happens during streaming when the latest chunk equals the previously rendered text.
     * Returns null on rate-limit / "message_too_long" / network failure so the caller can
     * fall back to deleting + resending as chunks.
     */
    suspend fun editMessageText(
        chatId: Long,
        messageId: Long,
        text: String,
        parseMode: String? = null,
        replyMarkup: JsonObject? = null,
    ): JsonObject? = try {
        call(shortClient, "editMessageText", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
            put("text", text)
            if (parseMode != null) put("parse_mode", parseMode)
            if (replyMarkup != null) put("reply_markup", replyMarkup)
        }).let { telegramResultObject(it, "editMessageText") }
    } catch (e: TelegramApiException) {
        // Soft failures the streaming consumer should treat as "skip this edit":
        //   * "message is not modified" — the rendered text equals the previous chunk;
        //     happens constantly during streaming and is the whole reason this method
        //     returns null instead of throwing.
        //   * "message_too_long" / "MESSAGE_TOO_LONG" — chunk overflow; caller falls
        //     back to deleting + re-sending as multiple shorter messages.
        // Anything else (403 bot was blocked / kicked, 401 token revoked, 5xx from server)
        // is genuinely fatal: re-throw so the streaming pipeline tears down cleanly
        // instead of silently looping on every chunk.
        val desc = e.description.lowercase()
        val soft = e.errorCode == 400 && (
            desc.contains("not modified") || desc.contains("message_too_long") ||
                desc.contains("message is too long")
        )
        if (soft) null else throw e
    }

    suspend fun deleteMessage(chatId: Long, messageId: Long): Boolean = try {
        call(shortClient, "deleteMessage", buildJsonObject {
            put("chat_id", chatId)
            put("message_id", messageId)
        }).let { telegramResultBoolean(it, "deleteMessage") }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    /** Resolve a file_id to a downloadable file_path (Telegram returns it under .result.file_path). */
    suspend fun getFile(fileId: String): JsonObject =
        telegramResultObject(
            call(shortClient, "getFile", buildJsonObject { put("file_id", fileId) }),
            "getFile",
        )

    /** Download a Telegram-hosted file by its relative file_path (returned from getFile). */
    suspend fun downloadFile(filePath: String, dest: File): Unit = withContext(Dispatchers.IO) {
        val url = apiBaseUrl() + "/file/bot" + requireToken() + "/" + filePath.trimStart('/')
        val req = Request.Builder().url(url).get().build()
        try {
            shortClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("downloadFile $filePath -> HTTP ${resp.code}")
                }
                val body = resp.body
                body.byteStream().use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                }
            }
        } catch (e: IOException) {
            throw redactException(e)
        }
    }

    /* ------------ low-level dispatch ------------ */

    private suspend fun call(client: OkHttpClient, method: String, body: JsonObject): kotlinx.serialization.json.JsonElement {
        val req = Request.Builder()
            .url("${base()}/$method")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val raw = client.newCall(req).awaitString()
        return parseTelegramEnvelope(raw, method, json)
    }

    private suspend fun callMultipart(
        client: OkHttpClient,
        method: String,
        chatId: Long,
        fieldName: String,
        file: File,
        mime: String,
        caption: String?,
    ): JsonObject {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId.toString())
            .also { if (caption != null) it.addFormDataPart("caption", caption) }
            .addFormDataPart(fieldName, file.name, file.asRequestBody(mime.toMediaType()))
            .build()
        val req = Request.Builder()
            .url("${base()}/$method")
            .post(multipart)
            .build()
        val raw = client.newCall(req).awaitString()
        return telegramResultObject(parseTelegramEnvelope(raw, method, json), method)
    }

    private suspend fun Call.awaitString(): String = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Redact the token from any IOException OkHttp surfaces. OkHttp doesn't
                    // typically include the URL in its messages, but a SocketTimeoutException
                    // chain or a debug interceptor could, and the URL contains the bot token.
                    if (cont.isActive) cont.resumeWithException(redactException(e))
                }
                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (cont.isActive) {
                            try {
                                cont.resume(r.body.string())
                            } catch (e: IOException) {
                                cont.resumeWithException(redactException(e))
                            }
                        }
                    }
                }
            })
            // cancel-guard-ok: 取消由 suspendCancellableCoroutine 的 cont.isActive 处理
            cont.invokeOnCancellation { try { cancel() } catch (_: Throwable) {} }
        }
    }
}

/** Convenience: pull msg id, chat id, sender id, text, and any inbound photo file IDs. */
data class TelegramIncomingMessage(
    val updateId: Long,
    val messageId: Long,
    val chatId: Long,
    val senderId: Long?,
    val text: String,
    val photoFileIds: List<String> = emptyList(),
    /** Non-photo attachments. Populated separately so callers can choose whether to
     *  download them (we currently always do; future surfaces might prefer a metadata-only
     *  prompt instead). */
    val attachments: List<TelegramAttachment> = emptyList(),
)

/** Kind of a non-photo inbound Telegram attachment. */
enum class AttachmentKind { DOCUMENT, AUDIO, VIDEO, VOICE, VIDEO_NOTE }

/** Metadata for a single inbound non-photo attachment. */
data class TelegramAttachment(
    val fileId: String,
    val kind: AttachmentKind,
    val originalFileName: String?,      // null for voice/video_note (Telegram auto-names them)
    val mimeType: String?,
    val sizeBytes: Long?,
    val durationSec: Int?,              // audio / video / voice / video_note only
)

/**
 * Subset of `my_chat_member` we care about: the chat the transition happened in and
 * the new status of the bot account. Everything else (the `from` actor, the old
 * status, the dates) is dropped — the bot only needs to know whether it still has
 * access to this chat.
 */
data class TelegramMyChatMember(
    val updateId: Long,
    val chatId: Long,
    val newStatus: String,
)

/** Returns the parsed my_chat_member transition if [update] is one, else null. */
fun parseMyChatMember(update: JsonObject): TelegramMyChatMember? {
    val updateId = update["update_id"].telegramLongOrNull() ?: return null
    val mcm = (update["my_chat_member"] as? JsonObject) ?: return null
    val chatId = (mcm["chat"] as? JsonObject)?.get("id").telegramLongOrNull() ?: return null
    val newStatus = (mcm["new_chat_member"] as? JsonObject)?.get("status")
        .telegramStringOrNull() ?: return null
    return TelegramMyChatMember(updateId, chatId, newStatus)
}

/** Inline-keyboard button tap. We use these for tool-approval prompts only. */
data class TelegramCallbackQuery(
    val updateId: Long,
    val callbackQueryId: String,
    val chatId: Long,
    val messageId: Long,
    val senderId: Long?,
    val data: String,
)

/** Returns the parsed callback_query if [update] is one, else null. */
fun parseCallbackQuery(update: JsonObject): TelegramCallbackQuery? {
    val updateId = update["update_id"].telegramLongOrNull() ?: return null
    val cq = (update["callback_query"] as? JsonObject) ?: return null
    val cqId = cq["id"].telegramStringOrNull() ?: return null
    val msg = (cq["message"] as? JsonObject) ?: return null
    val messageId = msg["message_id"].telegramLongOrNull() ?: return null
    val chatId = (msg["chat"] as? JsonObject)?.get("id").telegramLongOrNull() ?: return null
    val senderId = (cq["from"] as? JsonObject)?.get("id").telegramLongOrNull()
    val data = cq["data"].telegramStringOrNull() ?: ""
    return TelegramCallbackQuery(updateId, cqId, chatId, messageId, senderId, data)
}

fun parseIncoming(update: JsonObject): TelegramIncomingMessage? {
    val updateId = update["update_id"].telegramLongOrNull() ?: return null
    val msg = (update["message"] as? JsonObject) ?: return null
    val messageId = msg["message_id"].telegramLongOrNull() ?: return null
    val chatId = (msg["chat"] as? JsonObject)?.get("id").telegramLongOrNull() ?: return null
    val senderId = (msg["from"] as? JsonObject)?.get("id").telegramLongOrNull()

    // Telegram sends photo as an array of PhotoSize entries, ordered smallest -> largest.
    // Take the last entry (highest resolution) from a single inbound photo. Multi-photo
    // messages arrive as separate "media group" updates, so this single-array shape is enough.
    val photoFileIds = ((msg["photo"] as? JsonArray)?.lastOrNull() as? JsonObject)
        ?.get("file_id").telegramStringOrNull()?.let { listOf(it) }
        ?: emptyList()

    // Extract non-photo attachments (document, audio, video, voice, video_note).
    val attachments = buildList {
        (msg["document"] as? JsonObject)?.let { doc ->
            val fileId = doc["file_id"].telegramStringOrNull() ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.DOCUMENT,
                originalFileName = doc["file_name"].telegramStringOrNull(),
                mimeType = doc["mime_type"].telegramStringOrNull(),
                sizeBytes = doc["file_size"].telegramLongOrNull(),
                durationSec = null,
            ))
        }
        (msg["audio"] as? JsonObject)?.let { audio ->
            val fileId = audio["file_id"].telegramStringOrNull() ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.AUDIO,
                originalFileName = audio["file_name"].telegramStringOrNull(),
                mimeType = audio["mime_type"].telegramStringOrNull(),
                sizeBytes = audio["file_size"].telegramLongOrNull(),
                durationSec = audio["duration"].telegramIntOrNull(),
            ))
        }
        (msg["video"] as? JsonObject)?.let { video ->
            val fileId = video["file_id"].telegramStringOrNull() ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VIDEO,
                originalFileName = video["file_name"].telegramStringOrNull(),
                mimeType = video["mime_type"].telegramStringOrNull(),
                sizeBytes = video["file_size"].telegramLongOrNull(),
                durationSec = video["duration"].telegramIntOrNull(),
            ))
        }
        (msg["voice"] as? JsonObject)?.let { voice ->
            val fileId = voice["file_id"].telegramStringOrNull() ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VOICE,
                originalFileName = null,  // Telegram does not provide a user-visible name
                mimeType = voice["mime_type"].telegramStringOrNull(),
                sizeBytes = voice["file_size"].telegramLongOrNull(),
                durationSec = voice["duration"].telegramIntOrNull(),
            ))
        }
        (msg["video_note"] as? JsonObject)?.let { vn ->
            val fileId = vn["file_id"].telegramStringOrNull() ?: return@let
            add(TelegramAttachment(
                fileId = fileId,
                kind = AttachmentKind.VIDEO_NOTE,
                originalFileName = null,
                mimeType = "video/mp4",
                sizeBytes = vn["file_size"].telegramLongOrNull(),
                durationSec = vn["duration"].telegramIntOrNull(),
            ))
        }
    }

    // Captions ride alongside photos/documents/etc. Plain-text messages use the "text" field.
    val caption = msg["caption"].telegramStringOrNull()
    val plain = msg["text"].telegramStringOrNull()
    val text = caption ?: plain ?: ""

    // Drop the update only if there is nothing actionable: no text, no photos, no attachments.
    if (text.isEmpty() && photoFileIds.isEmpty() && attachments.isEmpty()) return null

    return TelegramIncomingMessage(updateId, messageId, chatId, senderId, text, photoFileIds, attachments)
}
