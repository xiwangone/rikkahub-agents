package me.rerere.rikkahub.data.vault

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.Request

/** OAuth2 JWT bearer (service account) grant, split from OAuth2TokenClient. */
internal object VaultJwtBearer {
    /** Parsed service-account secret: JSON form or bare PEM plus meta client_email. */
    data class JwtSecret(val clientEmail: String, val privateKeyPem: String, val privateKeyId: String)

    fun parseJwtSecret(value: String, metaClientEmail: String): JwtSecret? {
        val trimmed = value.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { Json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return null
            fun str(k: String) = (obj[k] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val email = str("client_email").ifBlank { metaClientEmail.trim() }
            val key = str("private_key")
            if (email.isEmpty() || key.isEmpty()) return null
            return JwtSecret(email, key, str("private_key_id"))
        }
        if (trimmed.contains("PRIVATE KEY-----") && metaClientEmail.isNotBlank()) {
            return JwtSecret(metaClientEmail.trim(), trimmed, "")
        }
        return null
    }

    private fun b64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /**
     * RS256 JWT assertion (RFC 7523): iss=client_email, aud=token_url, 1h expiry.
     * `sub` is the domain-wide-delegation claim: only sent when [delegatedSubject]
     * is explicitly configured, never defaulted to the service account itself.
     * Scope is required by Google's token endpoint; blank is rejected here
     * instead of signing an assertion that can only fail remotely.
     */
    fun buildJwtAssertion(
        secret: JwtSecret,
        tokenUrl: String,
        scope: String,
        nowSec: Long,
        delegatedSubject: String = "",
    ): String {
        require(scope.isNotBlank()) {
            "JWT bearer scope is required: set meta scope (e.g. https://www.googleapis.com/auth/cloud-platform)"
        }
        // header/claims 走 JSON 序列化转义：邮箱、kid、scope 含引号或
        // 反斜杠时手拼字符串会拼坏 JSON，签出的 assertion 无法解析。
        val header = buildJsonObject {
            put("alg", "RS256")
            put("typ", "JWT")
            if (secret.privateKeyId.isNotBlank()) put("kid", secret.privateKeyId)
        }
        val claims = buildJsonObject {
            put("iss", secret.clientEmail)
            if (delegatedSubject.isNotBlank()) put("sub", delegatedSubject.trim())
            put("aud", tokenUrl)
            put("iat", JsonPrimitive(nowSec))
            put("exp", JsonPrimitive(nowSec + 3600))
            put("scope", scope.trim())
        }
        val signingInput = b64Url(header.toString().toByteArray(Charsets.UTF_8)) + "." +
            b64Url(claims.toString().toByteArray(Charsets.UTF_8))
        val pemBody = secret.privateKeyPem.lineSequence()
            .filterNot { it.contains("-----") }
            .joinToString("") { it.trim() }
        val der = Base64.getDecoder().decode(pemBody)
        val privateKey = java.security.KeyFactory.getInstance("RSA")
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(der))
        val signer = java.security.Signature.getInstance("SHA256withRSA")
        signer.initSign(privateKey)
        signer.update(signingInput.toByteArray(Charsets.UTF_8))
        return signingInput + "." + b64Url(signer.sign())
    }

    fun buildJwtBearerRequest(config: OAuth2ClientConfig, assertion: String): Request {
        val form = FormBody.Builder()
            .add("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer")
            .add("assertion", assertion)
        return Request.Builder().url(config.tokenUrl)
            .header("Accept", "application/json").post(form.build()).build()
    }

    fun fetchJwtToken(
        config: OAuth2ClientConfig,
        secret: JwtSecret,
        nowMs: Long,
    ): OAuth2CachedToken {
        OAuth2TokenClient.validateTokenUrl(config.tokenUrl)?.let { throw OAuth2TokenException(it) }
        if (config.scope.isBlank()) {
            throw OAuth2TokenException(
                "JWT bearer scope is required: set meta scope " +
                    "(e.g. https://www.googleapis.com/auth/cloud-platform)",
            )
        }
        val assertion = runCatching {
            buildJwtAssertion(secret, config.tokenUrl, config.scope, nowMs / 1000, config.delegatedSubject)
        }.getOrElse { throw OAuth2TokenException("JWT assertion signing failed: check private key PEM") }
        OAuth2TokenClient.tokenHttpClient.newCall(buildJwtBearerRequest(config, assertion)).execute().use { resp ->
            val body = readTokenResponseBody(resp)
            if (!resp.isSuccessful) {
                val code = OAuth2TokenClient.parseErrorCode(body)
                throw OAuth2TokenException(
                    "OAuth2 JWT bearer request failed: HTTP " + resp.code +
                        if (code != null) " ($code)" else "",
                )
            }
            return OAuth2TokenClient.parseTokenResponse(body, nowMs)
                ?: throw OAuth2TokenException("OAuth2 JWT response did not contain a usable access_token")
        }
    }
}
