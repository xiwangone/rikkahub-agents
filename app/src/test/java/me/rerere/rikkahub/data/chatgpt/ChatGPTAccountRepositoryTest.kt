package me.rerere.rikkahub.data.chatgpt

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.codex.CodexAccountState
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGPTAccountRepositoryTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeStore(
        var state: ChatGPTAccountState = ChatGPTAccountState(),
    ) : ChatGPTAccountStore {
        var writes = 0

        override fun read(): ChatGPTAccountState = state

        override fun write(state: ChatGPTAccountState): Boolean {
            writes++
            this.state = state
            return true
        }
    }

    private fun repository(
        store: FakeStore,
        client: OkHttpClient = OkHttpClient(),
        now: Long = 1_000_000L,
        sleeper: suspend (Long) -> Unit = {},
    ) = ChatGPTAccountRepository(
        store = store,
        client = client,
        json = json,
        nowMillis = { now },
        sleeper = sleeper,
    )

    private fun jsonResponse(
        chain: Interceptor.Chain,
        code: Int,
        body: String,
    ): Response = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun requestBody(chain: Interceptor.Chain): String {
        val buffer = Buffer()
        chain.request().body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun `bare registration persists immediately and is reused`() = runBlocking {
        val store = FakeStore()
        val repository = repository(store)

        val entry = repository.saveBareRegistration("oaiapp_abc123")
        assertEquals("oaiapp_abc123", entry.registration.clientId)
        assertNull(entry.registration.subject)
        assertNull(entry.credential)
        // Persisted before any token exchange happens.
        assertEquals(1, store.state.entries.size)
        assertEquals("oaiapp_abc123", store.state.entries[0].registration.clientId)

        // Saving again returns the same registration without duplicating it.
        val again = repository.saveBareRegistration("oaiapp_abc123")
        assertEquals(entry, again)
        assertEquals(1, store.state.entries.size)
    }

    @Test
    fun `login stores credential and plan not granted stores none`() = runBlocking {
        val store = FakeStore()
        val repository = repository(store)
        repository.saveBareRegistration("oaiapp_abc123")
        repository.saveLogin(
            clientId = "oaiapp_abc123",
            subject = "user-1",
            email = "user@example.com",
            accessToken = "access-1",
            refreshToken = "refresh-1",
            expiresInSeconds = 3600,
        )
        val session = repository.acquireSession()
        assertEquals("access-1", session.accessToken)
        assertTrue(store.state.entries[0].registration.planUsageGranted)

        repository.recordPlanNotGranted("oaiapp_abc123", "user-1", "user@example.com")
        val entry = store.state.entries[0]
        assertFalse(entry.registration.planUsageGranted)
        assertNull(entry.credential)
        assertEquals("user-1", entry.registration.subject)
    }

    @Test
    fun `acquire refreshes an expiring token and keeps old refresh when not rotated`() =
        runBlocking {
            val store = FakeStore(
                ChatGPTAccountState(
                    entries = listOf(
                        ChatGPTAccountEntry(
                            registration = ChatGPTRegistration(
                                clientId = "oaiapp_abc123",
                                subject = "user-1",
                                planUsageGranted = true,
                                lastUsedAt = 1,
                            ),
                            credential = ChatGPTCredential(
                                accessToken = "old-access",
                                refreshToken = "old-refresh",
                                expiresAt = 1_000_000L,
                            ),
                        ),
                    ),
                ),
            )
            var seenBody = ""
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    seenBody = requestBody(chain)
                    assertEquals(
                        "https://auth.openai.com/api/accounts/oauth/token",
                        chain.request().url.toString(),
                    )
                    jsonResponse(
                        chain,
                        200,
                        """{"access_token":"new-access","expires_in":7200}""",
                    )
                }
                .build()
            val repository = repository(store, client)
            val session = repository.acquireSession()
            assertEquals("new-access", session.accessToken)
            assertTrue(seenBody.contains("grant_type=refresh_token"))
            assertTrue(seenBody.contains("refresh_token=old-refresh"))
            assertTrue(seenBody.contains("client_id=oaiapp_abc123"))
            assertTrue(seenBody.contains("resource=https%3A%2F%2Fapi.openai.com%2Fv1"))
            // No rotated refresh token in the response: the old one stays.
            assertEquals(
                "old-refresh",
                store.state.entries[0].credential?.refreshToken,
            )
            assertEquals(
                1_000_000L + 7200_000L,
                store.state.entries[0].credential?.expiresAt,
            )
        }

    @Test
    fun `cancelling during refresh still persists the rotated token`() = runBlocking {
        val store = FakeStore(
            ChatGPTAccountState(
                entries = listOf(
                    ChatGPTAccountEntry(
                        registration = ChatGPTRegistration(
                            clientId = "oaiapp_abc123",
                            subject = "user-1",
                            planUsageGranted = true,
                        ),
                        credential = ChatGPTCredential(
                            accessToken = "old-access",
                            refreshToken = "old-refresh",
                            expiresAt = 0,
                        ),
                    ),
                ),
            ),
        )
        val requestEntered = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestEntered.countDown()
                // Hold the exchange open so the caller can cancel while
                // the rotated token is still in flight.
                releaseResponse.await(10, TimeUnit.SECONDS)
                jsonResponse(
                    chain,
                    200,
                    """{"access_token":"new-access","refresh_token":"rotated-refresh","expires_in":7200}""",
                )
            }
            .build()
        val repository = repository(store, client)
        val job = async(Dispatchers.Default) { repository.acquireSession() }
        assertTrue(requestEntered.await(10, TimeUnit.SECONDS))
        job.cancel()
        releaseResponse.countDown()
        job.join()
        assertTrue(job.isCancelled)
        // The rotated refresh token reached the store despite the
        // cancellation; losing it would force a fresh sign-in.
        assertEquals(
            "rotated-refresh",
            store.state.entries[0].credential?.refreshToken,
        )
        assertEquals(
            "new-access",
            store.state.entries[0].credential?.accessToken,
        )
    }

    @Test
    fun `refresh authentication failure clears credential but keeps registration`() =
        runBlocking {
            val store = FakeStore(
                ChatGPTAccountState(
                    entries = listOf(
                        ChatGPTAccountEntry(
                            registration = ChatGPTRegistration(
                                clientId = "oaiapp_abc123",
                                subject = "user-1",
                                planUsageGranted = true,
                            ),
                            credential = ChatGPTCredential(
                                accessToken = "old-access",
                                refreshToken = "dead-refresh",
                                expiresAt = 0,
                            ),
                        ),
                    ),
                ),
            )
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    jsonResponse(chain, 400, """{"error":"invalid_grant"}""")
                }
                .build()
            val repository = repository(store, client)
            val failure = runCatching { repository.acquireSession() }
            assertTrue(failure.isFailure)
            assertNull(store.state.entries[0].credential)
            assertEquals("user-1", store.state.entries[0].registration.subject)
        }

    @Test
    fun `logout clears credential first then revokes with io retries`() = runBlocking {
        val store = FakeStore(
            ChatGPTAccountState(
                entries = listOf(
                    ChatGPTAccountEntry(
                        registration = ChatGPTRegistration(
                            clientId = "oaiapp_abc123",
                            subject = "user-1",
                            planUsageGranted = true,
                        ),
                        credential = ChatGPTCredential(
                            accessToken = "access-1",
                            refreshToken = "refresh-1",
                            expiresAt = Long.MAX_VALUE,
                        ),
                    ),
                ),
            ),
        )
        var attempts = 0
        var credentialClearedBeforeRevoke = false
        val delays = mutableListOf<Long>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                attempts++
                credentialClearedBeforeRevoke =
                    store.state.entries[0].credential == null
                assertEquals(
                    "https://auth.openai.com/api/accounts/oauth/revoke",
                    chain.request().url.toString(),
                )
                val body = requestBody(chain)
                assertTrue(body.contains("token=refresh-1"))
                assertTrue(body.contains("client_id=oaiapp_abc123"))
                assertTrue(body.contains("token_type_hint=refresh_token"))
                if (attempts < 3) throw IOException("network down")
                jsonResponse(chain, 200, "{}")
            }
            .build()
        val repository = repository(store, client, sleeper = { delays += it })
        assertTrue(repository.logout("oaiapp_abc123"))
        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 2_000L), delays)
        assertTrue(credentialClearedBeforeRevoke)
        // Registration survives sign-out for the next login.
        assertEquals(1, store.state.entries.size)
        assertEquals("user-1", store.state.entries[0].registration.subject)
    }

    @Test
    fun `logout reports revocation failure after retries`() = runBlocking {
        val store = FakeStore(
            ChatGPTAccountState(
                entries = listOf(
                    ChatGPTAccountEntry(
                        registration = ChatGPTRegistration(clientId = "oaiapp_abc123"),
                        credential = ChatGPTCredential(
                            accessToken = "access-1",
                            refreshToken = "refresh-1",
                            expiresAt = Long.MAX_VALUE,
                        ),
                    ),
                ),
            ),
        )
        val client = OkHttpClient.Builder()
            .addInterceptor { throw IOException("network down") }
            .build()
        val repository = repository(store, client)
        assertFalse(repository.logout("oaiapp_abc123"))
        assertNull(store.state.entries[0].credential)
    }

    @Test
    fun `stored state with missing optional fields still decodes`() {
        // Registration-only entries and entries written before optional
        // fields existed must keep loading.
        val decoded = json.decodeFromString(
            ChatGPTAccountState.serializer(),
            """{"entries":[{"registration":{"clientId":"oaiapp_abc123"}}]}""",
        )
        assertEquals(1, decoded.entries.size)
        assertNull(decoded.entries[0].credential)
        assertFalse(decoded.entries[0].registration.planUsageGranted)

        val empty = json.decodeFromString(ChatGPTAccountState.serializer(), "{}")
        assertTrue(empty.entries.isEmpty())
    }

    @Test
    fun `legacy codex account state format is untouched`() {
        // The previous shared login stored accounts in the Codex pool; that
        // file format must keep decoding so Codex keeps working with them.
        val decoded = json.decodeFromString(
            CodexAccountState.serializer(),
            """
            {"accounts":[{"id":"a","name":"User","chatgptAccountId":"account-1",
             "accessToken":"access","refreshToken":"refresh","expiresAt":123}],
             "nextAccountIndex":0}
            """.trimIndent(),
        )
        assertEquals(1, decoded.accounts.size)
        assertEquals("account-1", decoded.accounts[0].chatgptAccountId)
    }

    @Test
    fun `forceRefresh reuses rotated token when failedAccessToken is stale`() = runBlocking {
        var httpCalls = 0
        val store = FakeStore(
            ChatGPTAccountState(
                entries = listOf(
                    ChatGPTAccountEntry(
                        registration = ChatGPTRegistration(
                            clientId = "oaiapp_abc123",
                            planUsageGranted = true,
                        ),
                        credential = ChatGPTCredential(
                            accessToken = "access-rotated",
                            refreshToken = "refresh-2",
                            expiresAt = 2_000_000L,
                        ),
                    ),
                ),
            ),
        )
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                httpCalls++
                jsonResponse(chain, 200, """{"access_token":"access-3","expires_in":3600}""")
            }
            .build()
        val repository = repository(store, client, now = 1_000_000L)
        val session = repository.forceRefresh("oaiapp_abc123", failedAccessToken = "access-old")
        assertEquals("access-rotated", session.accessToken)
        assertEquals(0, httpCalls)
    }
}
