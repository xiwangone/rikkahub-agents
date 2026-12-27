package me.rerere.rikkahub.data.chatgpt

import java.net.URLDecoder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ModelAbility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatGPTSiwcTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun queryParams(url: String): Map<String, String> =
        url.substringAfter('?').split('&').associate { pair ->
            val (name, value) = pair.split('=', limit = 2)
            URLDecoder.decode(name, Charsets.UTF_8.name()) to
                URLDecoder.decode(value, Charsets.UTF_8.name())
        }

    @Test
    fun `first registration authorize url carries dynamic client and hint`() {
        val url = buildChatGPTAuthorizeUrl(
            clientId = ChatGPTSiwc.DYNAMIC_CLIENT_ID,
            codeChallenge = "challenge",
            state = "state-1",
            nonce = "nonce-1",
            agentHostId = "123e4567-e89b-12d3-a456-426614174000",
            firstRegistration = true,
            loginHint = null,
            planUsageGranted = false,
        )
        assertTrue(url.startsWith("https://auth.openai.com/api/accounts/authorize?"))
        val params = queryParams(url)
        assertEquals("code", params["response_type"])
        assertEquals("dynamic_agent_client", params["client_id"])
        assertEquals("http://127.0.0.1:1455/auth/callback", params["redirect_uri"])
        assertEquals("challenge", params["code_challenge"])
        assertEquals("S256", params["code_challenge_method"])
        assertEquals("state-1", params["state"])
        assertEquals(
            "openid profile email offline_access resource.invoke " +
                "chatgpt.tokens.use.direct",
            params["scope"],
        )
        assertEquals("https://api.openai.com/v1", params["resource"])
        assertEquals("nonce-1", params["nonce"])
        assertEquals(
            "urn:uuid:123e4567-e89b-12d3-a456-426614174000",
            params["ext_agent_host_id"],
        )
        assertEquals("Yao", params["agent_name_hint"])
        assertNull(params["login_hint"])
        assertNull(params["prompt"])
    }

    @Test
    fun `relogin authorize url hints account and forces consent when not granted`() {
        val url = buildChatGPTAuthorizeUrl(
            clientId = "oaiapp_abc123",
            codeChallenge = "challenge",
            state = "state-2",
            nonce = "nonce-2",
            agentHostId = "123e4567-e89b-12d3-a456-426614174000",
            firstRegistration = false,
            loginHint = "user@example.com",
            planUsageGranted = false,
        )
        val params = queryParams(url)
        assertEquals("oaiapp_abc123", params["client_id"])
        assertEquals("user@example.com", params["login_hint"])
        assertEquals("consent", params["prompt"])
        assertNull(params["agent_name_hint"])

        val granted = queryParams(
            buildChatGPTAuthorizeUrl(
                clientId = "oaiapp_abc123",
                codeChallenge = "challenge",
                state = "state-3",
                nonce = "nonce-3",
                agentHostId = "123e4567-e89b-12d3-a456-426614174000",
                firstRegistration = false,
                loginHint = "user@example.com",
                planUsageGranted = true,
            ),
        )
        assertNull(granted["prompt"])
    }

    @Test
    fun `pkce verifier is 32 random bytes and challenge is its sha256`() {
        val verifier = chatGPTPkceVerifier()
        assertEquals(32, Base64.getUrlDecoder().decode(verifier).size)
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(verifier.encodeToByteArray()),
        )
        assertEquals(expected, chatGPTPkceChallenge(verifier))
        assertEquals(16, Base64.getUrlDecoder().decode(chatGPTRandomUrlSafe(16)).size)
    }

    // --- ID token verification with a self-signed RSA fixture ---

    private fun rsaKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun unsignedBytes(value: java.math.BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 1 && bytes[0].toInt() == 0) {
            bytes.copyOfRange(1, bytes.size)
        } else {
            bytes
        }
    }

    private fun jwks(keyPair: KeyPair, kid: String = "key-1"): JsonObject {
        val publicKey = keyPair.public as RSAPublicKey
        return buildJsonObject {
            put(
                "keys",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("kty", "RSA")
                            put("kid", kid)
                            put("n", base64Url(unsignedBytes(publicKey.modulus)))
                            put("e", base64Url(unsignedBytes(publicKey.publicExponent)))
                        },
                    ),
                ),
            )
        }
    }

    private fun idToken(
        keyPair: KeyPair,
        claims: JsonObject,
        alg: String = "RS256",
        kid: String = "key-1",
    ): String {
        val header = buildJsonObject {
            put("alg", alg)
            put("kid", kid)
            put("typ", "JWT")
        }
        val signingInput = base64Url(json.encodeToString(header).encodeToByteArray()) +
            "." + base64Url(json.encodeToString(claims).encodeToByteArray())
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(signingInput.encodeToByteArray())
        return signingInput + "." + base64Url(signer.sign())
    }

    private fun claims(
        nonce: String = "nonce-1",
        aud: String = "oaiapp_abc123",
        iss: String = "https://auth.openai.com",
        exp: Long = 2_000_000_000L,
    ): JsonObject = buildJsonObject {
        put("iss", iss)
        put("aud", aud)
        put("sub", "user-1")
        put("email", "user@example.com")
        put("nonce", nonce)
        put("exp", exp)
    }

    @Test
    fun `id token verifies against jwks and returns subject and email`() {
        val keyPair = rsaKeyPair()
        val verified = verifyChatGPTIdToken(
            idToken = idToken(keyPair, claims()),
            jwks = jwks(keyPair),
            clientId = "oaiapp_abc123",
            expectedNonce = "nonce-1",
            json = json,
            nowSeconds = 1_900_000_000L,
        )
        assertEquals("user-1", verified.subject)
        assertEquals("user@example.com", verified.email)
    }

    @Test
    fun `id token rejects wrong nonce audience issuer algorithm and expiry`() {
        val keyPair = rsaKeyPair()
        val keys = jwks(keyPair)
        fun verify(token: String, now: Long = 1_900_000_000L) = verifyChatGPTIdToken(
            idToken = token,
            jwks = keys,
            clientId = "oaiapp_abc123",
            expectedNonce = "nonce-1",
            json = json,
            nowSeconds = now,
        )
        assertThrows(IllegalArgumentException::class.java) {
            verify(idToken(keyPair, claims(nonce = "other")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            verify(idToken(keyPair, claims(aud = "oaiapp_other")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            verify(idToken(keyPair, claims(iss = "https://example.com")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            verify(idToken(keyPair, claims(), alg = "none"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            verify(idToken(keyPair, claims(), kid = "unknown"))
        }
        // Expired beyond the 300 second tolerance.
        assertThrows(IllegalArgumentException::class.java) {
            verify(idToken(keyPair, claims(exp = 1_900_000_000L)), now = 1_900_001_000L)
        }
        // Inside the tolerance it still verifies.
        verify(idToken(keyPair, claims(exp = 1_900_000_000L)), now = 1_900_000_200L)
    }

    @Test
    fun `id token rejects a tampered payload`() {
        val keyPair = rsaKeyPair()
        val token = idToken(keyPair, claims())
        val parts = token.split('.')
        val tamperedPayload = base64Url(
            json.encodeToString(claims().toMutableMap().apply {
                put("sub", kotlinx.serialization.json.JsonPrimitive("attacker"))
            }.let { JsonObject(it) }).encodeToByteArray(),
        )
        assertThrows(Exception::class.java) {
            verifyChatGPTIdToken(
                idToken = "${parts[0]}.$tamperedPayload.${parts[2]}",
                jwks = jwks(keyPair),
                clientId = "oaiapp_abc123",
                expectedNonce = "nonce-1",
                json = json,
                nowSeconds = 1_900_000_000L,
            )
        }
    }

    @Test
    fun `plan usage follows response scope then access token scope claim`() {
        val accessWithScope = listOf(
            "{}",
            """{"scope":"openid chatgpt.tokens.use.direct"}""",
            "signature",
        ).joinToString(".") { base64Url(it.encodeToByteArray()) }
        val accessWithoutScope = listOf(
            "{}",
            """{"scope":"openid profile"}""",
            "signature",
        ).joinToString(".") { base64Url(it.encodeToByteArray()) }

        assertTrue(
            chatGPTPlanUsageGranted(
                "openid chatgpt.tokens.use.direct",
                accessWithoutScope,
                json,
            ),
        )
        assertFalse(
            chatGPTPlanUsageGranted("openid profile", accessWithScope, json),
        )
        assertTrue(chatGPTPlanUsageGranted(null, accessWithScope, json))
        assertFalse(chatGPTPlanUsageGranted(null, accessWithoutScope, json))
        assertFalse(chatGPTPlanUsageGranted(null, "not-a-jwt", json))
    }

    @Test
    fun `models parse keeps listed entries with tool ability and context`() {
        val payload = json.parseToJsonElement(
            """
            {"models":[
              {"slug":"gpt-x","display_name":"GPT X","visibility":"list",
               "input_modalities":["text","image"],
               "supported_reasoning_levels":[{"effort":"low"}],
               "context_window":272000},
              {"slug":"hidden","visibility":"hide","input_modalities":["text"]},
              {"slug":"plain","visibility":"list","input_modalities":[]},
              {"visibility":"list"}
            ]}
            """.trimIndent(),
        ).jsonObject
        val models = parseChatGPTModels(payload)
        assertEquals(listOf("gpt-x", "plain"), models.map { it.modelId })
        assertEquals("GPT X", models[0].displayName)
        assertEquals(
            listOf(Modality.TEXT, Modality.IMAGE),
            models[0].inputModalities,
        )
        assertTrue(ModelAbility.TOOL in models[0].abilities)
        assertTrue(ModelAbility.REASONING in models[0].abilities)
        assertEquals(272000, models[0].contextLength)
        assertEquals(listOf(Modality.TEXT), models[1].inputModalities)
        assertEquals(listOf(ModelAbility.TOOL), models[1].abilities)
        assertNull(models[1].contextLength)
    }

    @Test
    fun `models parse drops invalid and blank entries`() {
        val payload = json.parseToJsonElement(
            """
            {"models":[
              {"slug":"","visibility":"list"},
              {"slug":42,"visibility":"list"},
              {"slug":"no-visibility"},
              {"slug":"bad-modalities","visibility":"list",
               "input_modalities":"text","context_window":"wide"},
              "not-an-object",
              null
            ]}
            """.trimIndent(),
        ).jsonObject
        val models = parseChatGPTModels(payload)
        // Only the entry with a valid slug and list visibility survives;
        // malformed modalities and context fall back to text-only defaults.
        assertEquals(listOf("bad-modalities"), models.map { it.modelId })
        assertEquals(listOf(Modality.TEXT), models[0].inputModalities)
        assertNull(models[0].contextLength)
        assertTrue(
            parseChatGPTModels(
                json.parseToJsonElement("{\"models\":\"nope\"}").jsonObject,
            ).isEmpty(),
        )
        assertTrue(parseChatGPTModels(buildJsonObject {}).isEmpty())
    }

    @Test
    fun `request body moves function tools and system into input head`() {
        val body = json.parseToJsonElement(
            """
            {"model":"gpt-x","stream":false,"store":true,
             "temperature":0.7,"top_p":0.9,"max_output_tokens":100,
             "instructions":"Be helpful.",
             "input":[{"role":"user","content":"hi"}],
             "tools":[
               {"type":"function","name":"search_files","strict":true,
                "parameters":{"type":"object"}},
               {"type":"web_search"},
               {"type":"image_generation","model":"gpt-image-2"}
             ],
             "reasoning":{"effort":"max","summary":"auto"}}
            """.trimIndent(),
        ).jsonObject
        val transformed = transformChatGPTRequestBody(body, "session-1")

        assertEquals(true, transformed["stream"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(false, transformed["store"]?.jsonPrimitive?.content?.toBoolean())
        assertNull(transformed["temperature"])
        assertNull(transformed["top_p"])
        assertNull(transformed["max_output_tokens"])
        assertNull(transformed["instructions"])
        assertEquals(
            "session-1",
            transformed["prompt_cache_key"]?.jsonPrimitive?.content,
        )
        assertEquals(
            listOf("reasoning.encrypted_content"),
            transformed["include"]?.jsonArray?.map { it.jsonPrimitive.content },
        )
        assertEquals(
            "xhigh",
            transformed["reasoning"]?.jsonObject?.get("effort")
                ?.jsonPrimitive?.content,
        )

        val topTools = transformed["tools"]?.jsonArray
            ?.map { it.jsonObject["type"]?.jsonPrimitive?.content }
        assertEquals(listOf("web_search"), topTools)

        val input = transformed["input"]?.jsonArray?.map { it.jsonObject }
            ?: error("input missing")
        assertEquals(3, input.size)
        assertEquals("additional_tools", input[0]["type"]?.jsonPrimitive?.content)
        assertEquals("developer", input[0]["role"]?.jsonPrimitive?.content)
        val functionTools = input[0]["tools"]?.jsonArray?.map { it.jsonObject }
            ?: error("additional tools missing")
        assertEquals(1, functionTools.size)
        assertEquals("search_files", functionTools[0]["name"]?.jsonPrimitive?.content)
        assertEquals(
            false,
            functionTools[0]["strict"]?.jsonPrimitive?.content?.toBoolean(),
        )
        assertEquals("developer", input[1]["role"]?.jsonPrimitive?.content)
        assertEquals("Be helpful.", input[1]["content"]?.jsonPrimitive?.content)
        assertEquals("user", input[2]["role"]?.jsonPrimitive?.content)
    }

    @Test
    fun `request body without tools or system stays minimal`() {
        val body = json.parseToJsonElement(
            """{"model":"gpt-x","input":[{"role":"user","content":"hi"}],
                "tools":[{"type":"image_generation"}]}""",
        ).jsonObject
        val transformed = transformChatGPTRequestBody(body, null)
        assertNull(transformed["tools"])
        assertNull(transformed["prompt_cache_key"])
        assertEquals(1, transformed["input"]?.jsonArray?.size)
        assertEquals(
            listOf("reasoning.encrypted_content"),
            transformed["include"]?.jsonArray?.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `registrations sort by recent use and duplicate emails get suffix`() {
        val older = ChatGPTAccountEntry(
            ChatGPTRegistration(
                clientId = "oaiapp_111111",
                email = "user@example.com",
                lastUsedAt = 100,
            ),
        )
        val newer = ChatGPTAccountEntry(
            ChatGPTRegistration(
                clientId = "oaiapp_222222",
                email = "user@example.com",
                lastUsedAt = 200,
            ),
        )
        val entries = listOf(older, newer)
        assertEquals(listOf(newer, older), sortedChatGPTEntries(entries))
        assertEquals("user@example.com · 222222", chatGPTRegistrationLabel(newer, entries))
        assertEquals(
            "user@example.com",
            chatGPTRegistrationLabel(newer, listOf(newer)),
        )
        assertEquals(
            "ChatGPT",
            chatGPTRegistrationLabel(
                ChatGPTAccountEntry(ChatGPTRegistration(clientId = "oaiapp_x")),
                entries,
            ),
        )
    }
}
