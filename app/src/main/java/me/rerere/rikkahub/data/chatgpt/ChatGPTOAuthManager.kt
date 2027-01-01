// l10n-allow: OAuth callback page is a fixed HTML template rendered by the browser, not app UI
package me.rerere.rikkahub.data.chatgpt

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.ktor.http.ContentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.oauth.OAuthCallbackPortLock
import me.rerere.rikkahub.utils.isBindAvailable
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Browser sign-in for the ChatGPT provider. A first registration starts
 * with a dynamic client id placeholder and receives the issued client id
 * on the loopback callback; that id is persisted before the token exchange
 * so an interrupted exchange never registers a second client. Re-login
 * reuses the issued id from the stored registration.
 *
 * The callback binds 127.0.0.1:1455, the same port the Codex flow uses;
 * [OAuthCallbackPortLock] keeps the two callback servers mutually
 * exclusive and a busy port is reported instead of fought over.
 */
class ChatGPTOAuthManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val client: OkHttpClient,
    private val repository: ChatGPTAccountRepository,
    private val json: Json,
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? =
        null
    private val sessions = ConcurrentHashMap<String, ChatGPTSessionState>()

    // Last page that started a sign-in, so a callback with an unknown state
    // still reports its error to a page instead of failing silently.
    @Volatile
    private var lastProviderId: Uuid? = null
    private val _status = MutableStateFlow<ChatGPTOAuthStatus>(ChatGPTOAuthStatus.Idle)
    val status: StateFlow<ChatGPTOAuthStatus> = _status.asStateFlow()

    /**
     * Starts sign-in. With [registrationClientId] null this registers a new
     * client ("use a different account"); otherwise it re-logs in that
     * stored registration.
     */
    fun startLogin(providerId: Uuid, registrationClientId: String? = null) {
        lastProviderId = providerId
        val state = chatGPTRandomUrlSafe(16)
        try {
            val now = System.currentTimeMillis()
            sessions.entries.removeIf { now - it.value.createdAt > ORPHAN_SESSION_TTL_MS }
            if (sessions.isEmpty() && server != null) {
                stopCallbackServer()
            }
            val registration = registrationClientId?.let { clientId ->
                repository.entries.value.firstOrNull {
                    it.registration.clientId == clientId
                }?.registration
                    ?: error("ChatGPT registration not found")
            }
            val verifier = chatGPTPkceVerifier()
            val nonce = chatGPTRandomUrlSafe(16)
            ensureCallbackServer()
            sessions[state] = ChatGPTSessionState(
                verifier = verifier,
                nonce = nonce,
                expectedClientId = registration?.clientId,
                providerId = providerId,
                createdAt = now,
            )
            _status.value = ChatGPTOAuthStatus.Waiting(providerId)
            val authUrl = buildChatGPTAuthorizeUrl(
                clientId = registration?.clientId ?: ChatGPTSiwc.DYNAMIC_CLIENT_ID,
                codeChallenge = chatGPTPkceChallenge(verifier),
                state = state,
                nonce = nonce,
                agentHostId = agentHostId(),
                firstRegistration = registration == null,
                loginHint = registration?.email,
                planUsageGranted = registration?.planUsageGranted ?: false,
            )
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        } catch (error: IllegalStateException) {
            reportStartFailure(error, state, providerId)
        } catch (error: IllegalArgumentException) {
            reportStartFailure(error, state, providerId)
        } catch (error: java.io.IOException) {
            reportStartFailure(error, state, providerId)
        } catch (error: android.content.ActivityNotFoundException) {
            reportStartFailure(error, state, providerId)
        }
    }

    private fun reportStartFailure(
        error: Exception,
        state: String,
        providerId: Uuid,
    ) {
        sessions.remove(state)
        stopCallbackServerIfIdle()
        _status.value = ChatGPTOAuthStatus.Error(
            message = if (error.message == CALLBACK_PORT_UNAVAILABLE) {
                context.getString(R.string.chatgpt_oauth_ports_unavailable)
            } else {
                error.message ?: "Unable to open the ChatGPT sign-in page"
            },
            providerId = providerId,
        )
    }

    fun consumeResult() {
        _status.value = ChatGPTOAuthStatus.Idle
    }

    @Synchronized
    private fun stopCallbackServer() {
        val current = server
        server = null
        sessions.clear()
        if (current != null) {
            // Stop the embedded server off the caller thread (startLogin runs on UI thread)
            // and release the port lock only after the socket finishes closing.
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { current.stop(100, 500) }
                OAuthCallbackPortLock.release(LOCK_OWNER)
            }
        } else {
            OAuthCallbackPortLock.release(LOCK_OWNER)
        }
    }

    private fun stopCallbackServerIfIdle() {
        if (sessions.isEmpty()) stopCallbackServer()
    }

    @Synchronized
    private fun ensureCallbackServer() {
        if (server != null) return
        if (!OAuthCallbackPortLock.tryAcquire(LOCK_OWNER)) {
            throw IllegalStateException(CALLBACK_PORT_UNAVAILABLE)
        }
        try {
            if (!isBindAvailable(ChatGPTSiwc.CALLBACK_PORT)) {
                throw IllegalStateException(CALLBACK_PORT_UNAVAILABLE)
            }
            server = embeddedServer(
                CIO,
                host = "127.0.0.1",
                port = ChatGPTSiwc.CALLBACK_PORT,
            ) {
                routing {
                    get("/auth/callback") {
                        val query = call.request.queryParameters
                        val session = query["state"]?.let(sessions::remove)
                        val code = query["code"]
                        val error = query["error"]
                        when {
                            session == null -> {
                                if (sessions.isEmpty()) {
                                    _status.value = ChatGPTOAuthStatus.Error(
                                        "OAuth state mismatch",
                                        lastProviderId,
                                    )
                                }
                                call.respondText(
                                    callbackPage(false, lastProviderId),
                                    ContentType.Text.Html,
                                )
                                stopCallbackServerIfIdle()
                            }

                            !error.isNullOrBlank() -> {
                                _status.value = ChatGPTOAuthStatus.Error(
                                    error,
                                    session.providerId,
                                )
                                call.respondText(
                                    callbackPage(false, session.providerId),
                                    ContentType.Text.Html,
                                )
                                stopCallbackServerIfIdle()
                            }

                            code.isNullOrBlank() -> {
                                _status.value = ChatGPTOAuthStatus.Error(
                                    "Missing authorization code",
                                    session.providerId,
                                )
                                call.respondText(
                                    callbackPage(false, session.providerId),
                                    ContentType.Text.Html,
                                )
                                stopCallbackServerIfIdle()
                            }

                            else -> {
                                val callbackClientId = query["client_id"]
                                call.respondText(
                                    callbackPage(true, session.providerId),
                                    ContentType.Text.Html,
                                )
                                scope.launch {
                                    try {
                                        completeLogin(code, callbackClientId, session)
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (failure: java.io.IOException) {
                                        reportLoginFailure(failure, session)
                                    } catch (failure: IllegalArgumentException) {
                                        reportLoginFailure(failure, session)
                                    } catch (failure: IllegalStateException) {
                                        reportLoginFailure(failure, session)
                                    } catch (failure: java.security.GeneralSecurityException) {
                                        reportLoginFailure(failure, session)
                                    } finally {
                                        stopCallbackServerIfIdle()
                                    }
                                }
                            }
                        }
                    }
                }
            }.start(wait = false)
        } catch (error: IllegalStateException) {
            server = null
            OAuthCallbackPortLock.release(LOCK_OWNER)
            throw error
        } catch (error: java.io.IOException) {
            server = null
            OAuthCallbackPortLock.release(LOCK_OWNER)
            throw error
        } catch (error: IllegalArgumentException) {
            server = null
            OAuthCallbackPortLock.release(LOCK_OWNER)
            throw error
        }
    }

    private fun reportLoginFailure(
        failure: Exception,
        session: ChatGPTSessionState,
    ) {
        AppLog.e(
            TAG,
            "ChatGPT sign-in failed: " +
                "${failure::class.java.name}: ${failure.message}",
            failure,
        )
        _status.value = ChatGPTOAuthStatus.Error(
            failure.message ?: "ChatGPT sign-in failed",
            session.providerId,
        )
    }

    private suspend fun completeLogin(
        code: String,
        callbackClientId: String?,
        session: ChatGPTSessionState,
    ) {
        val clientId = resolveClientId(callbackClientId, session.expectedClientId)
        // Persist the issued client id before exchanging the code: if the
        // exchange fails or the process dies, the next sign-in reuses this
        // registration instead of registering another client.
        val existing = repository.saveBareRegistration(clientId)
        val token = exchangeCode(code, clientId, session.verifier)
        val accessToken = token["access_token"].stringOrNull()
            ?: error("Missing access token")
        val refreshToken = token["refresh_token"].stringOrNull()
            ?: error("Missing refresh token")
        val idToken = token["id_token"].stringOrNull()
            ?: error("Missing ID token")
        val claims = verifyChatGPTIdToken(
            idToken = idToken,
            jwks = fetchJwks(),
            clientId = clientId,
            expectedNonce = session.nonce,
            json = json,
        )
        // A re-login must land on the same account; a bare registration has
        // no subject yet and adopts the one from this sign-in.
        val expectedSubject = existing.registration.subject
        if (expectedSubject != null && expectedSubject != claims.subject) {
            error("Signed-in account does not match the selected registration")
        }
        if (!chatGPTPlanUsageGranted(token["scope"].stringOrNull(), accessToken, json)) {
            repository.recordPlanNotGranted(clientId, claims.subject, claims.email)
            repository.revokeRefreshToken(refreshToken, clientId)
            _status.value = ChatGPTOAuthStatus.Error(
                context.getString(R.string.chatgpt_plan_not_granted),
                session.providerId,
            )
            return
        }
        repository.saveLogin(
            clientId = clientId,
            subject = claims.subject,
            email = claims.email,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresInSeconds = token["expires_in"]?.jsonPrimitive?.contentOrNull
                ?.toLongOrNull() ?: DEFAULT_EXPIRES_IN_SECONDS,
        )
        _status.value = ChatGPTOAuthStatus.Success(clientId, session.providerId)
    }

    private fun resolveClientId(
        callbackClientId: String?,
        expectedClientId: String?,
    ): String {
        val issued = callbackClientId?.takeIf { it.isNotBlank() }
        if (expectedClientId != null) {
            // Re-login: the callback may repeat the client id, and when it
            // does it must be the registered one.
            if (issued != null && issued != expectedClientId) {
                error("Callback client id does not match the registration")
            }
            return expectedClientId
        }
        // First registration: the callback must carry the issued client id,
        // never the dynamic placeholder.
        if (issued == null || issued == ChatGPTSiwc.DYNAMIC_CLIENT_ID) {
            error("Missing issued client id in sign-in callback")
        }
        return issued
    }

    private suspend fun exchangeCode(
        code: String,
        clientId: String,
        verifier: String,
    ): JsonObject {
        val response = client.newCall(
            Request.Builder()
                .url(ChatGPTSiwc.TOKEN_URL)
                .post(
                    FormBody.Builder()
                        .add("grant_type", "authorization_code")
                        .add("code", code)
                        .add("redirect_uri", ChatGPTSiwc.REDIRECT_URI)
                        .add("client_id", clientId)
                        .add("code_verifier", verifier)
                        .add("resource", ChatGPTSiwc.RESOURCE)
                        .build(),
                )
                .build(),
        ).await()
        val body = response.body.string()
        if (!response.isSuccessful) {
            error("Token exchange failed: ${response.code}")
        }
        return json.parseToJsonElement(body) as? JsonObject
            ?: error("Token exchange failed: invalid response")
    }

    private suspend fun fetchJwks(): JsonObject {
        val response = client.newCall(
            Request.Builder().url(ChatGPTSiwc.JWKS_URL).get().build(),
        ).await()
        val body = response.body.string()
        if (!response.isSuccessful) {
            error("Failed to fetch signing keys: ${response.code}")
        }
        return json.parseToJsonElement(body) as? JsonObject
            ?: error("Failed to fetch signing keys: invalid response")
    }

    /**
     * Stable per-install host id sent as ext_agent_host_id. It identifies
     * this installation to the authorization server, not the user, and is
     * kept in the no-backup directory next to the credential file.
     */
    private fun agentHostId(): String {
        val file = File(context.noBackupFilesDir, AGENT_HOST_ID_FILE)
        val existing = runCatching { file.readText().trim() }.getOrNull()
            ?.takeIf { runCatching { UUID.fromString(it) }.isSuccess }
        if (existing != null) return existing
        val created = UUID.randomUUID().toString()
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(created)
        }.onFailure {
            AppLog.w(TAG, "failed to persist agent host id: ${it.message}")
        }
        return created
    }

    private fun callbackPage(success: Boolean, providerId: Uuid?): String {
        val status = if (success) "success" else "error"
        val deepLink = "rikkahub://chatgpt/oauth" +
            "?status=${URLEncoder.encode(status, Charsets.UTF_8.name())}" +
            (providerId?.let { "&provider=$it" } ?: "")
        return """
            <!doctype html>
            <html>
              <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="refresh" content="0; url=$deepLink">
                <title>Yao ChatGPT OAuth</title>
              </head>
              <body>
                <p>${if (success) "Returning to Yao..." else "Sign-in failed."}</p>
                <p><a href="$deepLink">Return to Yao</a></p>
                <script>
                  window.location.replace("$deepLink");
                  setTimeout(function () { window.location.href = "$deepLink"; }, 500);
                </script>
              </body>
            </html>
        """.trimIndent()
    }

    private companion object {
        const val TAG = "ChatGPTOAuthManager"
        const val LOCK_OWNER = "chatgpt"
        const val CALLBACK_PORT_UNAVAILABLE = "OAuth callback port is unavailable"
        const val AGENT_HOST_ID_FILE = "chatgpt_agent_host_id"
        const val ORPHAN_SESSION_TTL_MS = 10 * 60 * 1000L
        const val DEFAULT_EXPIRES_IN_SECONDS = 3600L
    }
}

private data class ChatGPTSessionState(
    val verifier: String,
    val nonce: String,
    val expectedClientId: String?,
    val providerId: Uuid,
    val createdAt: Long,
)

sealed interface ChatGPTOAuthStatus {
    data object Idle : ChatGPTOAuthStatus

    data class Waiting(val providerId: Uuid) : ChatGPTOAuthStatus

    data class Success(
        val clientId: String,
        val providerId: Uuid,
    ) : ChatGPTOAuthStatus

    data class Error(
        val message: String,
        val providerId: Uuid?,
    ) : ChatGPTOAuthStatus
}
