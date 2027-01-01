package me.rerere.rikkahub.data.chatgpt

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.common.http.await
import me.rerere.rikkahub.data.log.AppLog
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Owns ChatGPT registrations and credentials. All state changes and token
 * refreshes are serialized on one mutex: refresh tokens rotate, so two
 * concurrent refreshes for the same registration would invalidate each
 * other.
 */
class ChatGPTAccountRepository internal constructor(
    private val store: ChatGPTAccountStore,
    private val client: OkHttpClient,
    private val json: Json,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    private val mutex = Mutex()
    private var state = store.read()
    private val _entries = MutableStateFlow(sortedChatGPTEntries(state.entries))
    val entries: StateFlow<List<ChatGPTAccountEntry>> = _entries.asStateFlow()

    /**
     * Persists a freshly issued client id before the token exchange, so a
     * failed or interrupted exchange never leads to registering a second
     * client for the same sign-in. An existing registration is returned
     * unchanged.
     */
    suspend fun saveBareRegistration(clientId: String): ChatGPTAccountEntry =
        mutex.withLock {
            state.entries.firstOrNull { it.registration.clientId == clientId }
                ?: ChatGPTAccountEntry(
                    registration = ChatGPTRegistration(
                        clientId = clientId,
                        lastUsedAt = nowMillis(),
                    ),
                ).also { entry ->
                    updateState(state.copy(entries = state.entries + entry))
                }
        }

    /** Records a completed sign-in: identity, granted plan usage, credential. */
    suspend fun saveLogin(
        clientId: String,
        subject: String,
        email: String?,
        accessToken: String,
        refreshToken: String,
        expiresInSeconds: Long,
    ): ChatGPTAccountEntry = mutex.withLock {
        val entry = ChatGPTAccountEntry(
            registration = ChatGPTRegistration(
                clientId = clientId,
                subject = subject,
                email = email,
                planUsageGranted = true,
                lastUsedAt = nowMillis(),
            ),
            credential = ChatGPTCredential(
                accessToken = accessToken,
                refreshToken = refreshToken,
                expiresAt = nowMillis() + expiresInSeconds * 1000,
            ),
        )
        updateState(
            state.copy(
                entries = state.entries.filterNot {
                    it.registration.clientId == clientId
                } + entry,
            ),
        )
        entry
    }

    /**
     * Records that plan usage was not granted: identity is kept so the next
     * sign-in can hint the account and force consent, but no credential is
     * stored.
     */
    suspend fun recordPlanNotGranted(
        clientId: String,
        subject: String,
        email: String?,
    ): ChatGPTAccountEntry = mutex.withLock {
        val entry = ChatGPTAccountEntry(
            registration = ChatGPTRegistration(
                clientId = clientId,
                subject = subject,
                email = email,
                planUsageGranted = false,
                lastUsedAt = nowMillis(),
            ),
            credential = null,
        )
        updateState(
            state.copy(
                entries = state.entries.filterNot {
                    it.registration.clientId == clientId
                } + entry,
            ),
        )
        entry
    }

    /**
     * Returns a usable session for the most recently used registration that
     * holds a credential, refreshing first when the access token is about
     * to expire.
     */
    suspend fun acquireSession(): ChatGPTSession = mutex.withLock {
        val entry = sortedChatGPTEntries(state.entries)
            .firstOrNull { it.credential != null && it.registration.planUsageGranted }
            ?: error("No ChatGPT account is signed in")
        ensureFreshLocked(entry, force = false)
    }

    /** Forces a refresh, used to retry once after a 401 response. */
    suspend fun forceRefresh(
        clientId: String,
        failedAccessToken: String? = null,
    ): ChatGPTSession = mutex.withLock {
        val entry = state.entries.firstOrNull {
            it.registration.clientId == clientId && it.credential != null
        } ?: error("No ChatGPT account is signed in")
        val currentToken = entry.credential?.accessToken
        // Another concurrent 401 caller already rotated the token while we
        // waited on the mutex: reuse the fresh token instead of refreshing twice.
        if (failedAccessToken != null && currentToken != null && currentToken != failedAccessToken) {
            return@withLock ChatGPTSession(entry.registration.clientId, currentToken)
        }
        ensureFreshLocked(entry, force = true)
    }

    /**
     * Signs out one registration: the local credential is cleared first and
     * the registration kept, then the refresh token is revoked. Returns
     * false when revocation ultimately failed so the UI can tell the user
     * to disconnect manually in ChatGPT settings.
     */
    suspend fun logout(clientId: String): Boolean {
        val credential = mutex.withLock {
            val entry = state.entries.firstOrNull {
                it.registration.clientId == clientId
            } ?: return@withLock null
            updateState(
                state.copy(
                    entries = state.entries.map {
                        if (it.registration.clientId == clientId) {
                            it.copy(credential = null)
                        } else {
                            it
                        }
                    },
                ),
            )
            entry.credential
        } ?: return true
        return revokeRefreshToken(credential.refreshToken, clientId)
    }

    /**
     * Revokes a refresh token. Transport failures retry up to three
     * attempts with 1s then 2s between them; an HTTP error answer is final.
     */
    suspend fun revokeRefreshToken(refreshToken: String, clientId: String): Boolean {
        var lastFailure: IOException? = null
        for (attempt in 1..REVOKE_ATTEMPTS) {
            try {
                val outcome = executeReadingBody(
                    Request.Builder()
                        .url(ChatGPTSiwc.REVOKE_URL)
                        .post(
                            FormBody.Builder()
                                .add("token", refreshToken)
                                .add("client_id", clientId)
                                .add("token_type_hint", "refresh_token")
                                .build(),
                        )
                        .build(),
                )
                return outcome.isSuccessful
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                lastFailure = error
                if (attempt < REVOKE_ATTEMPTS) {
                    sleeper(if (attempt == 1) 1_000L else 2_000L)
                }
            }
        }
        AppLog.w(TAG, "ChatGPT token revocation failed: ${lastFailure?.message}")
        return false
    }

    private suspend fun ensureFreshLocked(
        entry: ChatGPTAccountEntry,
        force: Boolean,
    ): ChatGPTSession {
        val credential = entry.credential
            ?: error("No ChatGPT account is signed in")
        if (!force && credential.expiresAt > nowMillis() + REFRESH_MARGIN_MS) {
            return ChatGPTSession(entry.registration.clientId, credential.accessToken)
        }
        // Refresh tokens rotate: once the request is sent, cancelling
        // before the rotated token is persisted would lose it forever.
        // The exchange, parse and persist therefore run to completion
        // even if the caller goes away; cancellation is honoured again
        // only after the new credential is stored.
        val session = withContext(NonCancellable) {
            val outcome = executeReadingBody(
                Request.Builder()
                    .url(ChatGPTSiwc.TOKEN_URL)
                    .post(
                        FormBody.Builder()
                            .add("grant_type", "refresh_token")
                            .add("refresh_token", credential.refreshToken)
                            .add("client_id", entry.registration.clientId)
                            .add("resource", ChatGPTSiwc.RESOURCE)
                            .build(),
                    )
                    .build(),
            )
            if (!outcome.isSuccessful) {
                if (isChatGPTRefreshAuthenticationFailure(outcome.code, outcome.body, json)) {
                    // The refresh token is dead: drop the credential but keep
                    // the registration so re-login reuses the issued client id.
                    updateState(
                        state.copy(
                            entries = state.entries.map {
                                if (it.registration.clientId == entry.registration.clientId) {
                                    it.copy(credential = null)
                                } else {
                                    it
                                }
                            },
                        ),
                    )
                }
                error("ChatGPT token refresh failed: ${outcome.code}")
            }
            val token = json.parseToJsonElement(outcome.body) as? JsonObject
                ?: error("ChatGPT token refresh failed: invalid response")
            val updated = entry.copy(
                credential = ChatGPTCredential(
                    accessToken = token["access_token"].stringOrNull()
                        ?: error("Missing refreshed access token"),
                    // A missing rotated refresh token means the old one stays valid.
                    refreshToken = token["refresh_token"].stringOrNull()
                        ?: credential.refreshToken,
                    expiresAt = nowMillis() + (
                        token["expires_in"]?.jsonPrimitive?.contentOrNull
                            ?.toLongOrNull() ?: DEFAULT_EXPIRES_IN_SECONDS
                        ) * 1000,
                ),
            )
            updateState(
                state.copy(
                    entries = state.entries.map {
                        if (it.registration.clientId == entry.registration.clientId) {
                            updated
                        } else {
                            it
                        }
                    },
                ),
            )
            ChatGPTSession(
                entry.registration.clientId,
                updated.credential?.accessToken
                    ?: error("Missing refreshed access token"),
            )
        }
        currentCoroutineContext().ensureActive()
        return session
    }

    /** Status and body of one HTTP exchange, read fully on IO. */
    private data class HttpOutcome(val code: Int, val body: String) {
        val isSuccessful: Boolean get() = code in 200..299
    }

    /**
     * Runs [request] and reads the whole body on [Dispatchers.IO], so
     * callers on the main thread never touch the network stream. Only
     * the status code and body text cross back.
     */
    private suspend fun executeReadingBody(request: Request): HttpOutcome =
        withContext(Dispatchers.IO) {
            client.newCall(request).await().use { response ->
                HttpOutcome(response.code, response.body.string())
            }
        }

    private fun updateState(newState: ChatGPTAccountState) {
        state = newState
        if (!store.write(newState)) {
            AppLog.w(
                TAG,
                "failed to persist ChatGPT account state; " +
                    "will require re-login after restart",
            )
        }
        _entries.value = sortedChatGPTEntries(newState.entries)
    }

    private companion object {
        const val TAG = "ChatGPTAccountRepository"
        const val REFRESH_MARGIN_MS = 30_000L
        const val DEFAULT_EXPIRES_IN_SECONDS = 3600L
        const val REVOKE_ATTEMPTS = 3
    }
}

internal fun isChatGPTRefreshAuthenticationFailure(
    statusCode: Int,
    responseBody: String,
    json: Json,
): Boolean {
    if (statusCode == 401) return true
    if (statusCode != 400) return false
    val errorCode = runCatching {
        (json.parseToJsonElement(responseBody) as? JsonObject)
            ?.get("error").stringOrNull()
    }.getOrNull()
    return errorCode == "invalid_grant" || errorCode == "invalid_token"
}
