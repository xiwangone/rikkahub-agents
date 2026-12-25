@file:Suppress("TooGenericExceptionCaught", "LongMethod") // MCP/OAuth 网络与协议边界：底层异常类型不可枚举，统一按失败处理

package me.rerere.oauth

import android.content.Context
import androidx.annotation.StringRes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

/** 错误页自动返回前的停留毫秒数：够读完失败原因，成功页仍快速返回。 */
internal const val OAUTH_ERROR_AUTO_RETURN_DELAY_MS = 8_000
internal const val OAUTH_SUCCESS_AUTO_RETURN_DELAY_MS = 600

/**
 * 拼到错误页正文后的失败原因后缀：`error` 与 `error_description` 去空白、
 * 各截断到 200 字符后以冒号连接；两者都空时返回空串。调用方统一转义，
 * 这里只做长度与空白规范化。
 */
internal fun oauthErrorDetailSuffix(error: String?, errorDescription: String?): String {
    val parts = listOfNotNull(error, errorDescription)
        .map { it.trim().take(200) }
        .filter { it.isNotEmpty() }
        .distinct()
    return if (parts.isEmpty()) "" else " (" + parts.joinToString(": ") + ")"
}

data class OAuthCallback(
    val code: String?,
    val state: String,
    val error: String?,
    val errorDescription: String?,
)

/**
 * 临时 OAuth loopback 回调服务器。
 *
 * 服务器只绑定 IPv4 回环地址；首个授权会话打开时启动，最后一个会话关闭时停止。
 * 同一实例可以承载多个并发授权，并通过 state 将回调路由到对应会话。
 * 广告给授权服务器的 redirect URI 使用 localhost；listener 仍仅绑定 127.0.0.1。
 */
class OAuthLoopbackCallbackServer(
    private val port: Int = 0,
    callbackPath: String = "/oauth/callback",
) {
    private class CallbackRegistration {
        val result = CompletableDeferred<OAuthCallback>()
        val claimed = AtomicBoolean(false)
    }

    private val callbackPath = callbackPath.requireValidCallbackPath()
    private val lifecycleMutex = Mutex()
    private val callbacks = ConcurrentHashMap<String, CallbackRegistration>()

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var redirectUri: String? = null
    @Volatile
    private var localizedContext: Context? = null

    init {
        require(port in 0..65535) { "非法的 OAuth 回调端口: $port" }
    }

    suspend fun openSession(expectedState: String): OAuthLoopbackCallbackSession {
        return openSession(expectedState, foregroundServiceContext = null)
    }

    /**
     * 打开由前台服务保活的授权会话。
     *
     * 应在应用仍处于用户可见状态时调用；返回时前台服务已经成功启动，可以安全打开浏览器。
     */
    suspend fun openSession(
        context: Context,
        expectedState: String,
    ): OAuthLoopbackCallbackSession {
        return openSession(expectedState, context.applicationContext)
    }

    private suspend fun openSession(
        expectedState: String,
        foregroundServiceContext: Context?,
    ): OAuthLoopbackCallbackSession {
        require(expectedState.isNotBlank()) { "OAuth state 不能为空" }
        val registration = CallbackRegistration()
        return lifecycleMutex.withLock {
            foregroundServiceContext?.let { localizedContext = it }
            check(callbacks.putIfAbsent(expectedState, registration) == null) {
                "OAuth state 已存在待处理的授权会话"
            }
            try {
                val uri = ensureStarted()
                if (foregroundServiceContext != null) {
                    check(
                        OAuthCallbackForegroundService.acquire(
                            context = foregroundServiceContext,
                            sessionId = expectedState,
                        )
                    ) { "无法启动 OAuth 回调前台服务" }
                }
                OAuthLoopbackCallbackSession(
                    redirectUri = uri,
                    expectedState = expectedState,
                    callback = registration.result,
                    foregroundServiceContext = foregroundServiceContext,
                    owner = this,
                )
            } catch (e: Exception) {
                callbacks.remove(expectedState, registration)
                foregroundServiceContext?.let {
                    OAuthCallbackForegroundService.release(it, expectedState)
                }
                stopServerIfIdle()
                throw e
            }
        }
    }

    private suspend fun ensureStarted(): String {
        redirectUri?.let { return it }

        val newServer = embeddedServer(CIO, host = LOOPBACK_HOST, port = port) {
            routing {
                get(callbackPath) {
                    handleCallback(call)
                }
            }
        }
        try {
            newServer.startSuspend(wait = false)
            val resolvedPort = newServer.engine.resolvedConnectors().single().port
            return "http://$REDIRECT_HOST:$resolvedPort$callbackPath".also {
                server = newServer
                redirectUri = it
            }
        } catch (e: Exception) {
            runCatching { newServer.stop(gracePeriodMillis = 0, timeoutMillis = 1_000) }
            throw e
        }
    }

    private suspend fun handleCallback(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val state = call.request.queryParameters["state"]
        val registration = state?.let(callbacks::get)
        if (state.isNullOrBlank() || registration == null) {
            call.respondText(
                text = invalidCallbackHtml(),
                contentType = ContentType.Text.Html,
                status = HttpStatusCode.BadRequest,
            )
            return
        }

        val code = call.request.queryParameters["code"]
        val error = call.request.queryParameters["error"]
        if (code.isNullOrBlank() && error.isNullOrBlank()) {
            call.respondText(
                text = invalidCallbackHtml(),
                contentType = ContentType.Text.Html,
                status = HttpStatusCode.BadRequest,
            )
            return
        }

        val result = OAuthCallback(
            code = code,
            state = state,
            error = error,
            errorDescription = call.request.queryParameters["error_description"],
        )
        val responseHtml = if (error == null) {
            successHtml()
        } else {
            errorHtml(error, result.errorDescription)
        }
        if (!registration.claimed.compareAndSet(false, true)) {
            call.respondText(
                text = callbackAlreadyHandledHtml(),
                contentType = ContentType.Text.Html,
                status = HttpStatusCode.Conflict,
            )
            return
        }

        // 先把页面写给浏览器、再完成回调：反过来应用侧收到结果后可能立刻
        // 关闭会话并停掉服务器，页面还没刷出浏览器就只剩空白。respondText
        // 抛错时 finally 仍完成回调，应用侧不会一直等。
        try {
            call.respondText(
                text = responseHtml,
                contentType = ContentType.Text.Html,
                status = HttpStatusCode.OK,
            )
        } finally {
            registration.result.complete(result)
        }
    }

    internal suspend fun closeSession(
        expectedState: String,
        callback: CompletableDeferred<OAuthCallback>,
        foregroundServiceContext: Context?,
    ) {
        lifecycleMutex.withLock {
            callbacks[expectedState]
                ?.takeIf { it.result === callback }
                ?.let { callbacks.remove(expectedState, it) }
            callback.cancel()
            foregroundServiceContext?.let {
                OAuthCallbackForegroundService.release(it, expectedState)
            }
            stopServerIfIdle()
        }
    }

    private suspend fun stopServerIfIdle() {
        if (callbacks.isEmpty()) {
            server?.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 1_000)
            server = null
            redirectUri = null
            localizedContext = null
        }
    }

    private fun String.requireValidCallbackPath(): String {
        require(startsWith('/') && !startsWith("//")) {
            "OAuth callbackPath 必须是以单个 / 开头的绝对路径"
        }
        require('?' !in this && '#' !in this) {
            "OAuth callbackPath 不能包含 query 或 fragment"
        }
        return this
    }

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val REDIRECT_HOST = "localhost"
        const val RETURN_DEEP_LINK = "rikkahub://open"
    }

    private fun successHtml() = callbackPage(
        tone = "success",
        symbol = "&#10003;",
        title = localizedString(R.string.oauth_callback_success_title, "Authorization complete"),
        message = localizedString(
            R.string.oauth_callback_success_message,
            "The account has been connected successfully.",
        ),
        hint = localizedString(
            R.string.oauth_callback_success_hint,
            "Returning to Yao. If it does not open automatically, tap the button below.",
        ),
    )

    private fun errorHtml(error: String, errorDescription: String?) = callbackPage(
        tone = "error",
        symbol = "&#10005;",
        title = localizedString(R.string.oauth_callback_error_title, "Authorization failed"),
        // 失败原因直接写在页面上（error 与 error_description，截断后转义）：
        // 只写一句泛称时用户无从判断是拒绝、过期还是配置问题。
        message = localizedString(
            R.string.oauth_callback_error_message,
            "The authorization provider did not approve this request.",
        ) + oauthErrorDetailSuffix(error, errorDescription),
        hint = localizedString(
            R.string.oauth_callback_error_hint,
            "Returning to Yao. If it does not open automatically, tap the button below and try again.",
        ),
    )

    private fun invalidCallbackHtml() = callbackPage(
        tone = "warning",
        symbol = "!",
        title = localizedString(
            R.string.oauth_callback_invalid_title,
            "Invalid authorization callback",
        ),
        message = localizedString(
            R.string.oauth_callback_invalid_message,
            "The authorization callback is missing information or has expired.",
        ),
        hint = localizedString(
            R.string.oauth_callback_invalid_hint,
            "Return to Yao and start the authorization again.",
        ),
    )

    private fun callbackAlreadyHandledHtml() = callbackPage(
        tone = "info",
        symbol = "i",
        title = localizedString(
            R.string.oauth_callback_handled_title,
            "Authorization already handled",
        ),
        message = localizedString(
            R.string.oauth_callback_handled_message,
            "This authorization callback has already been handled.",
        ),
        hint = localizedString(
            R.string.oauth_callback_handled_hint,
            "Returning to Yao. If it does not open automatically, tap the button below.",
        ),
    )

    private fun localizedString(@StringRes resourceId: Int, fallback: String): String =
        localizedContext?.getString(resourceId) ?: fallback

    private fun callbackPage(
        tone: String,
        symbol: String,
        title: String,
        message: String,
        hint: String,
    ): String {
        val safeTitle = title.escapeHtml()
        val safeMessage = message.escapeHtml()
        val safeHint = hint.escapeHtml()
        val returnLabel = localizedString(
            R.string.oauth_callback_return_button,
            "Return to Yao",
        ).escapeHtml()
        // 成功、失败与已处理都是终态：自动深链回 App（无路径的 open 入口只把
        // 既有任务带到前台，不改导航栈，用户回到发起授权的页面）。失败页
        // 停留更久，先让用户读完失败原因再跳走，按钮可随时手动返回。
        // 无效回调不自动跳转，避免过期或伪造回调把用户从浏览器拽走，只给按钮。
        val autoReturn = tone != "warning"
        val autoReturnDelayMs = if (tone == "error") {
            OAUTH_ERROR_AUTO_RETURN_DELAY_MS
        } else {
            OAUTH_SUCCESS_AUTO_RETURN_DELAY_MS
        }
        val autoReturnDelaySeconds = (autoReturnDelayMs + 999) / 1000
        val languageTag = localizedContext
            ?.resources
            ?.configuration
            ?.locales
            ?.get(0)
            ?.toLanguageTag()
            ?.escapeHtml()
            ?: "en"
        return """
            <!doctype html>
            <html lang="$languageTag">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
              <meta name="color-scheme" content="light dark">
              <title>$safeTitle · Yao</title>
              ${if (autoReturn) "<meta http-equiv=\"refresh\" content=\"$autoReturnDelaySeconds; url=$RETURN_DEEP_LINK\">" else ""}
              <link rel="icon" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 108 108'%3E%3Crect width='108' height='108' rx='24' fill='%231E40AF'/%3E%3Cpath d='M54 21 L78 45 L54 69 L30 45 Z' fill='none' stroke='%2393D5FF' stroke-width='6.8' stroke-linejoin='round'/%3E%3Cpath d='M54 39 L78 63 L54 87 L30 63 Z' fill='none' stroke='%23FFFFFF' stroke-width='6.8' stroke-linejoin='round'/%3E%3Ccircle cx='54' cy='54' r='6' fill='%2338BDF8'/%3E%3C/svg%3E">
              <style>
                :root {
                  color-scheme: light dark;
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                  --page: #eef2f7;
                  --card: #ffffff;
                  --text: #17233b;
                  --muted: #5b6b82;
                  --border: #dbe3ee;
                  --shadow: 0 24px 60px rgba(23, 37, 84, .14), 0 4px 16px rgba(23, 37, 84, .08);
                }
                @media (prefers-color-scheme: dark) {
                  :root {
                    --page: #0b1220;
                    --card: #141e30;
                    --text: #e8eef8;
                    --muted: #9fb0c7;
                    --border: #263650;
                    --shadow: 0 24px 60px rgba(0, 0, 0, .45), 0 4px 16px rgba(0, 0, 0, .35);
                  }
                }
                * { box-sizing: border-box; }
                body {
                  --accent: #2563eb;
                  --accent-soft: rgba(37, 99, 235, .12);
                  min-height: 100vh;
                  min-height: 100svh;
                  margin: 0;
                  display: grid;
                  place-items: center;
                  padding: max(24px, env(safe-area-inset-top)) max(20px, env(safe-area-inset-right))
                    max(24px, env(safe-area-inset-bottom)) max(20px, env(safe-area-inset-left));
                  color: var(--text);
                  background:
                    radial-gradient(560px 360px at 50% -80px, var(--accent-soft), transparent 70%),
                    var(--page);
                }
                body.success { --accent: #15803d; --accent-soft: rgba(21, 128, 61, .12); }
                body.error { --accent: #dc2626; --accent-soft: rgba(220, 38, 38, .12); }
                body.warning { --accent: #b45309; --accent-soft: rgba(180, 83, 9, .14); }
                main {
                  width: min(100%, 440px);
                  padding: 36px 32px 32px;
                  background: var(--card);
                  border: 1px solid var(--border);
                  border-radius: 28px;
                  box-shadow: var(--shadow);
                  text-align: center;
                }
                .brand {
                  display: flex;
                  align-items: center;
                  justify-content: center;
                  gap: 12px;
                  margin: 0 0 30px;
                }
                .brand svg {
                  width: 52px;
                  height: 52px;
                  border-radius: 14px;
                  box-shadow: 0 8px 20px rgba(30, 64, 175, .35);
                }
                .brand-name {
                  font-size: 26px;
                  font-weight: 700;
                  letter-spacing: -.01em;
                }
                .icon {
                  width: 64px;
                  height: 64px;
                  margin: 0 auto 20px;
                  display: grid;
                  place-items: center;
                  color: var(--accent);
                  background: var(--accent-soft);
                  border-radius: 50%;
                  font-size: 30px;
                  font-weight: 700;
                  line-height: 1;
                }
                h1 {
                  margin: 0;
                  font-size: clamp(24px, 6.4vw, 30px);
                  font-weight: 700;
                  line-height: 1.25;
                  letter-spacing: -.015em;
                }
                .message {
                  margin: 14px 0 0;
                  color: var(--muted);
                  font-size: 16px;
                  line-height: 1.6;
                  overflow-wrap: anywhere;
                }
                .hint {
                  margin: 22px 0 0;
                  padding-top: 20px;
                  color: var(--muted);
                  border-top: 1px solid var(--border);
                  font-size: 15px;
                  line-height: 1.55;
                }
                .return {
                  display: block;
                  margin: 24px 0 0;
                  padding: 14px 28px;
                  color: #ffffff;
                  background: var(--accent);
                  border-radius: 999px;
                  font-size: 16px;
                  font-weight: 600;
                  text-decoration: none;
                }
                .return:active { opacity: .85; }
                @media (max-width: 420px) {
                  main { padding: 30px 22px 26px; border-radius: 24px; }
                }
              </style>
            </head>
            <body class="$tone">
              <main role="status" aria-live="polite">
                <p class="brand">
                  <svg viewBox="0 0 108 108" role="img" aria-label="Yao">
                    <defs>
                      <linearGradient id="yao-bg" x1="0" y1="0" x2="108" y2="108" gradientUnits="userSpaceOnUse">
                        <stop offset="0" stop-color="#2563EB"/>
                        <stop offset=".55" stop-color="#1E40AF"/>
                        <stop offset="1" stop-color="#172554"/>
                      </linearGradient>
                    </defs>
                    <rect width="108" height="108" rx="24" fill="url(#yao-bg)"/>
                    <path d="M54 21 L78 45 L54 69 L30 45 Z" fill="none" stroke="#93D5FF" stroke-width="6.8" stroke-linejoin="round"/>
                    <path d="M54 39 L78 63 L54 87 L30 63 Z" fill="none" stroke="#FFFFFF" stroke-width="6.8" stroke-linejoin="round"/>
                    <circle cx="54" cy="54" r="6" fill="#38BDF8"/>
                    <circle cx="54" cy="54" r="2.8" fill="#E0F2FE"/>
                  </svg>
                  <span class="brand-name">Yao</span>
                </p>
                <div class="icon" aria-hidden="true">$symbol</div>
                <h1>$safeTitle</h1>
                <p class="message">$safeMessage</p>
                <p class="hint">$safeHint</p>
                <a class="return" href="$RETURN_DEEP_LINK">$returnLabel</a>
              </main>
              ${if (autoReturn) autoReturnScript(autoReturnDelayMs) else ""}
            </body>
            </html>
        """.trimIndent()
    }

    private fun autoReturnScript(delayMs: Int): String = """
        <script>
          setTimeout(function () { window.location.replace("$RETURN_DEEP_LINK"); }, $delayMs);
        </script>
    """.trimIndent()

    private fun String.escapeHtml(): String = this
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}

class OAuthLoopbackCallbackSession internal constructor(
    val redirectUri: String,
    private val expectedState: String,
    private val callback: CompletableDeferred<OAuthCallback>,
    private val foregroundServiceContext: Context?,
    private val owner: OAuthLoopbackCallbackServer,
) {
    private val closed = AtomicBoolean(false)

    suspend fun awaitCallback(timeout: Duration): OAuthCallback? =
        withTimeoutOrNull(timeout) { callback.await() }

    suspend fun close() {
        if (closed.compareAndSet(false, true)) {
            owner.closeSession(expectedState, callback, foregroundServiceContext)
        }
    }
}
