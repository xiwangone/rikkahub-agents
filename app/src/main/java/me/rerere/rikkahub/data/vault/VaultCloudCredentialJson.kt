package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Cloud credential JSON recognition (GCP/AWS/Azure), split from VaultFileCredential. */
internal object VaultCloudCredentialJson {
    fun parse(fileName: String, bytes: ByteArray, text: String): VaultFileCredential.ParseOutcome? {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{")) return null
        val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return VaultFileCredential.ParseOutcome.Rejected(VaultFileCredential.RejectCode.MALFORMED, "json parse")
        fun str(key: String): String? = obj[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        parseGcp(fileName, bytes, trimmed, ::str)?.let { return it }
        return parseAwsAzure(fileName, bytes, ::str)
    }

    private fun parseAwsAzure(fileName: String, bytes: ByteArray, str: (String) -> String?): VaultFileCredential.ParseOutcome? {
        val awsKey = listOf("access_key_id", "aws_access_key_id", "AccessKeyId")
            .firstNotNullOfOrNull { str(it)?.takeIf { v -> v.isNotBlank() } }
        val isAwsStyle = awsKey != null &&
            listOf("secret_access_key", "aws_secret_access_key", "SecretAccessKey")
                .any { !str(it).isNullOrBlank() }
        if (isAwsStyle) {
            val meta = buildMap {
                put("cloud_provider", "aws")
                put("access_key_id", awsKey)
                put("sign_profile", "aws-sigv4")
                str("region")?.let { put("region", it) }
            }
            return VaultFileCredential.ParseOutcome.Ok(
                VaultFileCredential.ParsedFile(fileName, VaultFileCredential.Kind.CLOUD_CREDENTIALS, bytes, extraMeta = meta),
            )
        }
        val isAzureStyle = !str("tenantId").isNullOrBlank() &&
            (!str("clientSecret").isNullOrBlank() || !str("clientId").isNullOrBlank())
        if (isAzureStyle) {
            val meta = buildMap {
                put("cloud_provider", "azure")
                str("tenantId")?.let { put("tenant_id", it) }
                str("clientId")?.let { put("client_id", it) }
                str("subscriptionId")?.let { put("custom.subscription_id", it) }
            }
            return VaultFileCredential.ParseOutcome.Ok(
                VaultFileCredential.ParsedFile(fileName, VaultFileCredential.Kind.CLOUD_CREDENTIALS, bytes, extraMeta = meta),
            )
        }
        return null
    }

    private fun parseGcp(
        fileName: String, bytes: ByteArray, trimmed: String, str: (String) -> String?,
    ): VaultFileCredential.ParseOutcome? {
        val type = str("type")
        // GCP service account: import as oauth2-jwt-bearer, whole JSON stays encrypted value.
        if (type == "service_account" && !str("private_key").isNullOrBlank() &&
            !str("client_email").isNullOrBlank()
        ) {
            val meta = buildMap {
                put("cloud_provider", "gcp")
                str("client_email")?.let { put("client_email", it) }
                str("project_id")?.let { put("project_id", it) }
                str("private_key_id")?.let { put("private_key_id", it) }
                put("token_url", str("token_uri") ?: "https://oauth2.googleapis.com/token")
                // Service-account JSON carries no scope; without one the JWT
                // exchange is rejected. Default to cloud-platform (same as the
                // gcp preset); narrowing stays a meta edit.
                put("scope", "https://www.googleapis.com/auth/cloud-platform")
                put("api_base_url", "https://www.googleapis.com")
                put("endpoint", "https://www.googleapis.com")
            }
            return VaultFileCredential.ParseOutcome.Ok(
                VaultFileCredential.ParsedFile(fileName, VaultFileCredential.Kind.CLOUD_CREDENTIALS, bytes, extraMeta = meta,
                    suggestedType = CredentialType.OAUTH2_JWT, suggestedValue = trimmed),
            )
        }
        // GCP authorized_user (gcloud ADC): import as oauth2-refresh-token.
        if (type == "authorized_user" && !str("refresh_token").isNullOrBlank() &&
            !str("client_id").isNullOrBlank()
        ) {
            val meta = buildMap {
                put("cloud_provider", "gcp")
                str("client_id")?.let { put("client_id", it) }
                str("quota_project_id")?.let { put("project_id", it) }
                put("token_url", "https://oauth2.googleapis.com/token")
                put("api_base_url", "https://www.googleapis.com")
                put("endpoint", "https://www.googleapis.com")
            }
            val value = buildJsonObject {
                put("refresh_token", JsonPrimitive(str("refresh_token").orEmpty()))
                str("client_secret")?.let { put("client_secret", JsonPrimitive(it)) }
            }
            return VaultFileCredential.ParseOutcome.Ok(
                VaultFileCredential.ParsedFile(fileName, VaultFileCredential.Kind.CLOUD_CREDENTIALS, bytes, extraMeta = meta,
                    suggestedType = CredentialType.OAUTH2_REFRESH, suggestedValue = value.toString()),
            )
        }
        // GCP external_account / impersonated_service_account: recognized and
        // stored as cloud credentials; token exchange needs the external IdP /
        // impersonation chain, so no in-process posture is claimed.
        if (type == "external_account" || type == "impersonated_service_account") {
            val meta = buildMap {
                put("cloud_provider", "gcp")
                str("service_account_impersonation_url")?.let { put("endpoint", it) }
                str("audience")?.let { put("custom.audience", it) }
            }
            return VaultFileCredential.ParseOutcome.Ok(
                VaultFileCredential.ParsedFile(fileName, VaultFileCredential.Kind.CLOUD_CREDENTIALS, bytes, extraMeta = meta),
            )
        }
        return null
    }
}
