package me.rerere.rikkahub.data.chatgpt

import java.math.BigInteger
import java.net.URLEncoder
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility

/**
 * Sign-in-with-ChatGPT protocol constants and pure helpers: authorize URL
 * assembly, PKCE, ID token verification, plan-scope判定, model list parsing
 * and Responses request body shaping. Network calls live in the OAuth
 * manager, repository and provider so this file stays unit-testable.
 */
internal object ChatGPTSiwc {
    const val ISSUER = "https://auth.openai.com"
    const val AUTHORIZE_URL = "$ISSUER/api/accounts/authorize"
    const val TOKEN_URL = "$ISSUER/api/accounts/oauth/token"
    const val REVOKE_URL = "$ISSUER/api/accounts/oauth/revoke"
    const val JWKS_URL = "$ISSUER/.well-known/jwks.json"
    const val API_BASE_URL = "https://api.openai.com/v1"
    const val RESOURCE = API_BASE_URL
    const val DYNAMIC_CLIENT_ID = "dynamic_agent_client"
    const val AGENT_NAME_HINT = "Yao"
    const val REDIRECT_URI = "http://127.0.0.1:1455/auth/callback"
    const val CALLBACK_PORT = 1455
    const val SCOPES =
        "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
    const val USAGE_SETTINGS_URL = "https://chatgpt.com/settings/usage"

    /** Clock skew tolerated when checking the ID token expiry. */
    const val EXP_TOLERANCE_SECONDS = 300L
}

internal fun chatGPTRandomUrlSafe(byteCount: Int): String {
    val bytes = ByteArray(byteCount)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** PKCE verifier from 32 random bytes; the challenge is its SHA-256 (S256). */
internal fun chatGPTPkceVerifier(): String = chatGPTRandomUrlSafe(32)

internal fun chatGPTPkceChallenge(verifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()),
    )

/**
 * Builds the authorize URL. A first registration uses the dynamic client id
 * placeholder plus an agent name hint and receives the issued client id on
 * the callback; a re-login uses the issued client id, hints the account
 * email, and forces consent when plan usage was not granted last time.
 */
internal fun buildChatGPTAuthorizeUrl(
    clientId: String,
    codeChallenge: String,
    state: String,
    nonce: String,
    agentHostId: String,
    firstRegistration: Boolean,
    loginHint: String?,
    planUsageGranted: Boolean,
): String {
    val params = mutableListOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to ChatGPTSiwc.REDIRECT_URI,
        "code_challenge" to codeChallenge,
        "code_challenge_method" to "S256",
        "state" to state,
        "scope" to ChatGPTSiwc.SCOPES,
        "resource" to ChatGPTSiwc.RESOURCE,
        "nonce" to nonce,
        "ext_agent_host_id" to "urn:uuid:$agentHostId",
    )
    if (firstRegistration) {
        params += "agent_name_hint" to ChatGPTSiwc.AGENT_NAME_HINT
    } else {
        loginHint?.takeIf { it.isNotBlank() }?.let { params += "login_hint" to it }
        if (!planUsageGranted) {
            params += "prompt" to "consent"
        }
    }
    val query = params.joinToString("&") { (name, value) ->
        "${encodeQuery(name)}=${encodeQuery(value)}"
    }
    return "${ChatGPTSiwc.AUTHORIZE_URL}?$query"
}

private fun encodeQuery(value: String): String =
    URLEncoder.encode(value, Charsets.UTF_8.name())

internal data class ChatGPTIdTokenClaims(
    val subject: String,
    val email: String?,
)

/**
 * Verifies an ID token against the issuer JWKS: RS256 only, RSA key selected
 * by kid, issuer and audience pinned, nonce matched, expiry checked with a
 * 300 second tolerance. Returns the subject and email claims.
 */
internal fun verifyChatGPTIdToken(
    idToken: String,
    jwks: JsonObject,
    clientId: String,
    expectedNonce: String,
    json: Json,
    nowSeconds: Long = System.currentTimeMillis() / 1000,
): ChatGPTIdTokenClaims {
    val parts = idToken.split('.')
    require(parts.size == 3) { "Invalid ID token" }
    val header = decodeJwtJson(parts[0], json)
    require(header["alg"].stringOrNull() == "RS256") { "Unexpected ID token algorithm" }
    val kid = header["kid"].stringOrNull()?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("Missing ID token key id")
    val key = (jwks["keys"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.firstOrNull { it["kid"].stringOrNull() == kid && it["kty"].stringOrNull() == "RSA" }
        ?: throw IllegalArgumentException("ID token signing key not found")
    val modulus = key["n"].stringOrNull()?.let { BigInteger(1, base64UrlDecode(it)) }
        ?: throw IllegalArgumentException("Invalid ID token signing key")
    val exponent = key["e"].stringOrNull()?.let { BigInteger(1, base64UrlDecode(it)) }
        ?: throw IllegalArgumentException("Invalid ID token signing key")
    val publicKey = KeyFactory.getInstance("RSA")
        .generatePublic(RSAPublicKeySpec(modulus, exponent))
    val verifier = Signature.getInstance("SHA256withRSA")
    verifier.initVerify(publicKey)
    verifier.update("${parts[0]}.${parts[1]}".encodeToByteArray())
    require(verifier.verify(base64UrlDecode(parts[2]))) { "ID token signature mismatch" }

    val claims = decodeJwtJson(parts[1], json)
    require(claims["iss"].stringOrNull() == ChatGPTSiwc.ISSUER) { "ID token issuer mismatch" }
    val audiences = when (val aud = claims["aud"]) {
        is JsonArray -> aud.mapNotNull { it.stringOrNull() }
        else -> listOfNotNull(aud.stringOrNull())
    }
    require(clientId in audiences) { "ID token audience mismatch" }
    require(claims["nonce"].stringOrNull() == expectedNonce) { "ID token nonce mismatch" }
    val expiresAt = (claims["exp"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        ?: throw IllegalArgumentException("Missing ID token expiry")
    require(nowSeconds <= expiresAt + ChatGPTSiwc.EXP_TOLERANCE_SECONDS) {
        "ID token expired"
    }
    val subject = claims["sub"].stringOrNull()?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("Missing ID token subject")
    return ChatGPTIdTokenClaims(
        subject = subject,
        email = claims["email"].stringOrNull()?.takeIf { it.isNotBlank() },
    )
}

private fun decodeJwtJson(segment: String, json: Json): JsonObject =
    runCatching {
        json.parseToJsonElement(base64UrlDecode(segment).decodeToString())
    }.getOrNull() as? JsonObject
        ?: throw IllegalArgumentException("Invalid ID token")

private fun base64UrlDecode(value: String): ByteArray =
    Base64.getUrlDecoder().decode(value)

/**
 * Plan usage is granted only when the token response scope contains the
 * direct-use scope. When the response carries no scope field, the access
 * token's own scope claim is consulted instead.
 */
internal fun chatGPTPlanUsageGranted(
    scopeField: String?,
    accessToken: String,
    json: Json,
): Boolean {
    if (scopeField != null) {
        return ChatGPTSiwc.PLAN_SCOPE in scopeField.split(Regex("\\s+"))
    }
    val parts = accessToken.split('.')
    if (parts.size != 3) return false
    val claims = runCatching {
        json.parseToJsonElement(base64UrlDecode(parts[1]).decodeToString())
    }.getOrNull() as? JsonObject ?: return false
    val scopes = when (val scope = claims["scope"]) {
        is JsonArray -> scope.mapNotNull { it.stringOrNull() }
        else -> scope.stringOrNull()?.split(Regex("\\s+")).orEmpty()
    }
    return ChatGPTSiwc.PLAN_SCOPE in scopes
}

/** Parses GET /v1/models: only visibility=list entries become models. */
internal fun parseChatGPTModels(payload: JsonObject): List<Model> {
    val models = payload["models"] as? JsonArray ?: return emptyList()
    return models.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        if (item["visibility"].stringOrNull() != "list") return@mapNotNull null
        val slug = item["slug"].stringOrNull()?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        val modalities = (item["input_modalities"] as? JsonArray)
            ?.mapNotNull { modality ->
                when (modality.stringOrNull()) {
                    "text" -> Modality.TEXT
                    "image" -> Modality.IMAGE
                    else -> null
                }
            }
            ?.distinct()
            ?.ifEmpty { listOf(Modality.TEXT) }
            ?: listOf(Modality.TEXT)
        val reasoningLevels = item["supported_reasoning_levels"] as? JsonArray
        Model(
            modelId = slug,
            displayName = item["display_name"].stringOrNull()?.takeIf { it.isNotBlank() }
                ?: slug,
            inputModalities = modalities,
            abilities = buildList {
                add(ModelAbility.TOOL)
                if (!reasoningLevels.isNullOrEmpty()) {
                    add(ModelAbility.REASONING)
                }
            },
            contextLength = (item["context_window"] as? JsonPrimitive)
                ?.contentOrNull?.toIntOrNull(),
        )
    }
}

/**
 * Shapes a Responses request body for the ChatGPT plan endpoint:
 * function tools move into an `additional_tools` input item at the head,
 * the system text becomes a developer message right after it, only
 * web_search stays as a top-level tool, sampling limits are dropped, and
 * the request is pinned to streaming with encrypted reasoning included.
 */
internal fun transformChatGPTRequestBody(
    body: JsonObject,
    sessionId: String?,
): JsonObject {
    val content = body.toMutableMap()
    listOf(
        "temperature",
        "top_p",
        "max_output_tokens",
        "frequency_penalty",
        "presence_penalty",
    ).forEach(content::remove)
    val instructions = content.remove("instructions").stringOrNull()
        ?.takeIf { it.isNotBlank() }

    val tools = (content["tools"] as? JsonArray).orEmpty()
        .mapNotNull { it as? JsonObject }
    val functionTools = tools.filter { it["type"].stringOrNull() == "function" }
        .map { tool ->
            JsonObject(tool.toMutableMap().apply {
                put("strict", JsonPrimitive(false))
            })
        }
    val webSearchTools = tools.filter { it["type"].stringOrNull() == "web_search" }
    if (webSearchTools.isEmpty()) {
        content.remove("tools")
    } else {
        content["tools"] = JsonArray(webSearchTools)
    }

    val input = (content["input"] as? JsonArray).orEmpty()
    content["input"] = buildJsonArray {
        if (functionTools.isNotEmpty()) {
            add(
                buildJsonObject {
                    put("type", "additional_tools")
                    put("role", "developer")
                    put("tools", JsonArray(functionTools))
                },
            )
        }
        if (instructions != null) {
            add(
                buildJsonObject {
                    put("role", "developer")
                    put("content", instructions)
                },
            )
        }
        input.forEach { add(it) }
    }

    val reasoning = content["reasoning"] as? JsonObject
    if (reasoning != null) {
        val effort = reasoning["effort"].stringOrNull()
        content["reasoning"] = JsonObject(
            reasoning.toMutableMap().apply {
                when (effort) {
                    // The plan endpoint tops out at xhigh; auto/none are not
                    // accepted effort values there.
                    "max" -> put("effort", JsonPrimitive("xhigh"))
                    "auto", "none" -> remove("effort")
                }
            },
        )
    }

    content["stream"] = JsonPrimitive(true)
    content["store"] = JsonPrimitive(false)
    content["include"] = buildJsonArray { add(JsonPrimitive("reasoning.encrypted_content")) }
    val cacheKey = sessionId?.takeIf { it.isNotBlank() }
    if (cacheKey != null) {
        content["prompt_cache_key"] = JsonPrimitive(cacheKey)
    } else {
        content.remove("prompt_cache_key")
    }
    return JsonObject(content)
}

private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()

/** String field guard: null, numbers, booleans and containers read as null. */
internal fun JsonElement?.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content
