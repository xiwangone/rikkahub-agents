package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optString

/**
 * Credential usage postures: versioned preset templates for mainstream
 * services plus assistant-defined declarative postures for the long tail.
 *
 * A posture binds to a credential through metadata only (preset_id /
 * preset_version, or posture_* plus custom.posture_guide). The secret value
 * is never read or changed here. Names listing shows only a one-line
 * summary; the full guide loads on demand via vault_credential_posture so
 * eight service guides never flood the model context at once.
 */
internal data class VaultPreset(
    val id: String,
    val version: Int,
    val type: String,
    val group: String,
    val meta: Map<String, String>,
    val summary: String,
    val guide: String,
)

internal val VAULT_PRESETS: List<VaultPreset> = listOf(
    VaultPreset(
        id = "eos", version = 1, type = CredentialType.OAUTH2_CC, group = "ECS",
        meta = mapOf(
            "token_url" to "https://auth.eoscloud.io/oauth2/token",
            "api_base_url" to "https://compute.eoscloud.io",
            "endpoint" to "https://compute.eoscloud.io",
        ),
        summary = "eos cloud OAuth2 client-credentials; meta client_id, value=client_secret",
        guide = "Fill meta client_id; the credential value is the client_secret. " +
            "Call vault_http_exec with this credential and a relative url such as /v1/vms; " +
            "the tool exchanges a Bearer token in-process. Realm-scoped credentials only reach " +
            "their realm; capacity errors (409 createNotAvailable) mean the block is full, retry later. " +
            "Least privilege: realm scope with vm/network/volume manager roles, never organization admin.",
    ),
    VaultPreset(
        id = "volc", version = 1, type = CredentialType.CLOUD_AK, group = "ECS",
        meta = mapOf(
            "sign_profile" to "volc", "region" to "cn-beijing", "service" to "ecs",
            "endpoint" to "https://open.volcengineapi.com",
            "api_base_url" to "https://open.volcengineapi.com",
        ),
        summary = "Volcengine AK/SK signing; meta access_key_id/region/service, value=secret key",
        guide = "Fill meta access_key_id; the credential value is the secret key. " +
            "Call vault_http_exec with query params Action/Version (for example Action=DescribeInstances, " +
            "Version=2020-04-01) on https://open.volcengineapi.com; signing happens in-process. " +
            "Change meta service/region per product (ecs, vpc, rds). Least privilege: sub-account AK " +
            "scoped to the products actually used.",
    ),
    VaultPreset(
        id = "aliyun", version = 1, type = CredentialType.CLOUD_AK, group = "ECS",
        meta = mapOf(
            "sign_profile" to "aliyun-rpc", "region" to "cn-hangzhou", "service" to "ecs",
            "endpoint" to "https://ecs.cn-hangzhou.aliyuncs.com",
            "api_base_url" to "https://ecs.cn-hangzhou.aliyuncs.com",
        ),
        summary = "Alibaba Cloud RPC AK/SK signing; meta access_key_id/region, value=secret key",
        guide = "Fill meta access_key_id; the credential value is the AccessKey secret. " +
            "RPC style: pass Action/Version/RegionId as query params to the product endpoint " +
            "(ECS example Action=DescribeInstances, Version=2014-05-26); " +
            "only query parameters are signed, form bodies are not. Least privilege: RAM user AK " +
            "with product-scoped policies, never the root account AK.",
    ),
    VaultPreset(
        id = "tencent", version = 1, type = CredentialType.CLOUD_AK, group = "ECS",
        meta = mapOf(
            "sign_profile" to "tencent-tc3", "region" to "ap-guangzhou", "service" to "cvm",
            "endpoint" to "https://cvm.tencentcloudapi.com",
            "api_base_url" to "https://cvm.tencentcloudapi.com",
        ),
        summary = "Tencent Cloud TC3 signing; meta access_key_id/region/service, value=secret key",
        guide = "Fill meta access_key_id with the SecretId; the credential value is the SecretKey. " +
            "POST JSON bodies with X-TC-Action/X-TC-Version/X-TC-Region headers per product docs " +
            "(CVM example Action=DescribeInstances, Version=2017-03-12); " +
            "TC3 signing happens in-process. Change meta service/endpoint per product (cvm, vpc, cos). " +
            "Least privilege: CAM sub-account keys scoped per product.",
    ),
    VaultPreset(
        id = "huawei", version = 1, type = CredentialType.CLOUD_AK, group = "ECS",
        meta = mapOf(
            "sign_profile" to "huawei", "region" to "cn-north-4", "service" to "ecs",
            "endpoint" to "https://ecs.cn-north-4.myhuaweicloud.com",
            "api_base_url" to "https://ecs.cn-north-4.myhuaweicloud.com",
        ),
        summary = "Huawei Cloud AK/SK signing; meta access_key_id/region/project_id, value=secret key",
        guide = "Fill meta access_key_id and project_id; the credential value is the secret key. " +
            "Paths usually embed the project id, for example /v1/{project_id}/cloudservers. " +
            "Signing happens in-process. Least privilege: IAM user AK scoped to one project.",
    ),
    VaultPreset(
        id = "google", version = 1, type = CredentialType.OAUTH2_REFRESH, group = "Other",
        meta = mapOf(
            "token_url" to "https://oauth2.googleapis.com/token",
            "api_base_url" to "https://www.googleapis.com",
            "endpoint" to "https://www.googleapis.com",
        ),
        summary = "Google OAuth2 refresh-token; meta client_id/scope, value=refresh token",
        guide = "Fill meta client_id and scope; the credential value is the refresh token " +
            "(or JSON with refresh_token and client_secret for confidential clients). " +
            "Call vault_http_exec with relative urls under the product API base; access tokens " +
            "are exchanged and cached in-process, rotated refresh tokens are written back encrypted.",
    ),
    VaultPreset(
        id = "microsoft", version = 1, type = CredentialType.OAUTH2_REFRESH, group = "Other",
        meta = mapOf(
            "token_url" to "https://login.microsoftonline.com/common/oauth2/v2.0/token",
            "api_base_url" to "https://graph.microsoft.com",
            "endpoint" to "https://graph.microsoft.com",
        ),
        summary = "Microsoft OAuth2 refresh-token; meta client_id/scope, value=refresh token",
        guide = "Fill meta client_id and scope (include offline_access); the credential value is " +
            "the refresh token. Replace common in token_url with the tenant id for single-tenant apps. " +
            "Call vault_http_exec with relative urls such as /v1.0/me; token exchange and rotation " +
            "happen in-process.",
    ),
    VaultPreset(
        id = "netcup-legacy", version = 1, type = CredentialType.MULTI, group = "ECS",
        meta = mapOf(
            "endpoint" to "https://ccp.netcup.net/run/webservice/servers/endpoint.php?JSON",
            "api_base_url" to "https://ccp.netcup.net/run/webservice/servers/endpoint.php?JSON",
            "field_names" to "customernumber,apikey,apipassword",
            "body_template" to "{\"action\":\"{{action}}\",\"param\":{\"customernumber\":\"{{customernumber}}\"," +
                "\"apikey\":\"{{apikey}}\",\"apipassword\":\"{{apipassword}}\"}}",
        ),
        summary = "netcup Legacy multi-field; value JSON fields customernumber/apikey/apipassword",
        guide = "The credential value is a JSON object with customernumber, apikey and apipassword fields, " +
            "filled by the user in the vault UI. Call vault_http_exec POST with body as non-secret parameters " +
            "only, for example {\"action\":\"infoDomain\",\"param\":{\"domainname\":\"example.de\"}}; " +
            "the app merges the stored auth fields into param in-process. A login action returns a session id " +
            "for follow-up calls. Least privilege: a dedicated Legacy API key/password pair for this use.",
    ),
VaultPreset(
        id = "aws", version = 1, type = CredentialType.CLOUD_AK, group = "ECS",
        meta = mapOf(
            "sign_profile" to "aws-sigv4", "region" to "us-east-1", "service" to "ec2",
            "endpoint" to "https://ec2.amazonaws.com",
            "api_base_url" to "https://ec2.amazonaws.com",
        ),
        summary = "AWS SigV4 signing; meta access_key_id/region/service, value=secret access key",
        guide = "Fill meta access_key_id; the credential value is the secret access key. " +
            "Change meta service/region/endpoint per product (ec2, s3, sts); SigV4 signing happens " +
            "in-process. Session tokens are not carried; use long-lived IAM user keys scoped by policy.",
    ),
    VaultPreset(
        id = "azure", version = 1, type = CredentialType.OAUTH2_CC, group = "ECS",
        meta = mapOf(
            "token_url" to "https://login.microsoftonline.com/common/oauth2/v2.0/token",
            "scope" to "https://management.azure.com/.default",
            "api_base_url" to "https://management.azure.com",
            "endpoint" to "https://management.azure.com",
        ),
        summary = "Azure service principal; meta client_id/tenant in token_url, value=client secret",
        guide = "Replace common in token_url with the tenant id; fill meta client_id with the " +
            "application (client) id; the credential value is the client secret. Call ARM paths " +
            "such as /subscriptions/{id}/resourceGroups?api-version=2021-04-01; token exchange " +
            "happens in-process. Least privilege: RBAC role on one resource group.",
    ),
    VaultPreset(
        id = "gcp", version = 1, type = CredentialType.OAUTH2_JWT, group = "ECS",
        meta = mapOf(
            "token_url" to "https://oauth2.googleapis.com/token",
            "scope" to "https://www.googleapis.com/auth/cloud-platform",
            "api_base_url" to "https://www.googleapis.com",
            "endpoint" to "https://www.googleapis.com",
        ),
        summary = "GCP service account JWT bearer; value=service account JSON or PEM, meta client_email",
        guide = "Import the service account JSON file (type and client_email/project_id/private_key_id " +
            "metadata are extracted) or store the PEM private key as value with meta client_email. " +
            "Narrow meta scope per API (required, import defaults to cloud-platform); " +
            "set meta delegated_subject only for domain-wide delegation. " +
            "The app signs a JWT and exchanges a Bearer token in-process. " +
            "Change api_base_url/endpoint to the product host when calling non-googleapis endpoints.",
    ),
    VaultPreset(
        id = "oci", version = 1, type = CredentialType.CLOUD_AK, group = "ECS",
        meta = mapOf(
            "sign_profile" to "oci", "region" to "us-ashburn-1",
            "endpoint" to "https://iaas.us-ashburn-1.oraclecloud.com",
            "api_base_url" to "https://iaas.us-ashburn-1.oraclecloud.com",
        ),
        summary = "Oracle OCI API signing; meta tenancy_ocid/user_ocid/fingerprint, value=private key PEM",
        guide = "Fill meta tenancy_ocid, user_ocid and the API key fingerprint; the credential value " +
            "is the API signing private key in PKCS#8 PEM form. Change region/endpoint per service " +
            "(iaas, identity); HTTP signature signing happens in-process.",
    ),

    VaultPreset(
        id = "hetzner", version = 1, type = CredentialType.API_KEY, group = "ECS",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://api.hetzner.cloud/v1",
            "api_base_url" to "https://api.hetzner.cloud/v1",
        ),
        summary = "Hetzner Cloud API token Bearer injection; value=API token",
        guide = "The credential value is the Hetzner Cloud API token, injected as Authorization: Bearer. " +
            "Call relative paths such as /servers. Least privilege: read-only or scoped token where offered.",
    ),

    VaultPreset(
        id = "cloudflare", version = 1, type = CredentialType.API_KEY, group = "ECS",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://api.cloudflare.com/client/v4",
            "api_base_url" to "https://api.cloudflare.com/client/v4",
        ),
        summary = "Cloudflare API token Bearer injection; value=API token",
        guide = "The credential value is the Cloudflare API token, injected as Authorization: Bearer. " +
            "Call relative paths such as /user/tokens/verify. Least privilege: read-only or scoped token where offered.",
    ),

    VaultPreset(
        id = "vultr", version = 1, type = CredentialType.API_KEY, group = "ECS",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://api.vultr.com/v2",
            "api_base_url" to "https://api.vultr.com/v2",
        ),
        summary = "Vultr API token Bearer injection; value=API token",
        guide = "The credential value is the Vultr API token, injected as Authorization: Bearer. " +
            "Call relative paths such as /instances. Least privilege: read-only or scoped token where offered.",
    ),

    VaultPreset(
        id = "digitalocean", version = 1, type = CredentialType.API_KEY, group = "ECS",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://api.digitalocean.com/v2",
            "api_base_url" to "https://api.digitalocean.com/v2",
        ),
        summary = "DigitalOcean API token Bearer injection; value=API token",
        guide = "The credential value is the DigitalOcean API token, injected as Authorization: Bearer. " +
            "Call relative paths such as /droplets. Least privilege: read-only or scoped token where offered.",
    ),

    VaultPreset(
        id = "linode", version = 1, type = CredentialType.API_KEY, group = "ECS",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://api.linode.com/v4",
            "api_base_url" to "https://api.linode.com/v4",
        ),
        summary = "Linode/Akamai API token Bearer injection; value=API token",
        guide = "The credential value is the Linode/Akamai API token, injected as Authorization: Bearer. " +
            "Call relative paths such as /linode/instances. Least privilege: read-only or scoped token where offered.",
    ),

    VaultPreset(
        id = "contabo", version = 1, type = CredentialType.OAUTH2_CC, group = "ECS",
        meta = mapOf(
            "token_url" to "https://auth.contabo.com/auth/realms/contabo/protocol/openid-connect/token",
            "api_base_url" to "https://api.contabo.com",
            "endpoint" to "https://api.contabo.com",
        ),
        summary = "Contabo OAuth2 client-credentials; meta client_id, value=client secret",
        guide = "Fill meta client_id; the credential value is the client secret. Call paths such as " +
            "/v1/compute/instances; token exchange happens in-process.",
    ),

    VaultPreset(
        id = "ovh", version = 1, type = CredentialType.MULTI, group = "ECS",
        meta = mapOf(
            "endpoint" to "https://api.ovh.com/1.0",
            "api_base_url" to "https://api.ovh.com/1.0",
            "field_names" to "application_key,application_secret,consumer_key",
        ),
        summary = "OVHcloud multi-field; value JSON fields application_key/application_secret/consumer_key",
        guide = "OVH requests are SHA1-signed per request (application secret + consumer key + method + " +
            "url + body + timestamp) in X-Ovh-* headers; signing is not done in-process yet, so use the " +
            "stored fields from a workspace script with \$\$NAME.field references, or the OVH console. " +
            "Regional endpoints differ (api.ovh.com, ca.api.ovh.com, eu.api.ovh.com).",
    ),
    VaultPreset(
        id = "racknerd", version = 1, type = CredentialType.MULTI, group = "ECS",
        meta = mapOf(
            "field_names" to "api_key,api_hash",
        ),
        summary = "RackNerd/SolusVM multi-field; value JSON fields api_key/api_hash",
        guide = "SolusVM-style panel API: pass key/hash as query parameters to the panel endpoint " +
            "from a workspace script with \$\$NAME.field references; panel host varies per account, " +
            "set meta endpoint to your panel API base. No in-process injection posture.",
    ),
VaultPreset(
        id = "gitlab", version = 1, type = CredentialType.API_KEY, group = "Git",
        meta = mapOf(
            "header" to "PRIVATE-TOKEN", "prefix" to "raw",
            "endpoint" to "https://gitlab.com/api/v4",
            "api_base_url" to "https://gitlab.com/api/v4",
        ),
        summary = "GitLab token header injection; value=personal/project access token",
        guide = "The credential value is a GitLab access token, injected as PRIVATE-TOKEN. " +
            "Call relative paths such as /user or /projects. Self-hosted: change endpoint host.",
    ),
    VaultPreset(
        id = "docker-registry", version = 1, type = CredentialType.BASIC_AUTH, group = "Other",
        meta = mapOf(
            "endpoint" to "https://registry-1.docker.io/v2",
            "api_base_url" to "https://registry-1.docker.io/v2",
        ),
        summary = "Docker registry basic auth; meta username, value=password or access token",
        guide = "Fill meta username; the credential value is the registry password or access token. " +
            "Works for Docker Hub and GHCR (ghcr.io) style registries; change endpoint per registry. " +
            "Token exchange via the registry auth realm is not done in-process.",
    ),
    VaultPreset(
        id = "npm", version = 1, type = CredentialType.API_KEY, group = "Other",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://registry.npmjs.org",
            "api_base_url" to "https://registry.npmjs.org",
        ),
        summary = "npm registry token Bearer injection; value=npm access token",
        guide = "The credential value is an npm access token, injected as Authorization: Bearer. " +
            "Call relative paths such as /-/whoami. Granular tokens scoped per package preferred.",
    ),
    VaultPreset(
        id = "pypi", version = 1, type = CredentialType.BASIC_AUTH, group = "Other",
        meta = mapOf(
            "username" to "__token__",
            "endpoint" to "https://upload.pypi.org/legacy",
            "api_base_url" to "https://upload.pypi.org/legacy",
        ),
        summary = "PyPI upload basic auth; username __token__, value=API token",
        guide = "Username is __token__; the credential value is the PyPI API token. " +
            "Project-scoped tokens preferred over account-wide tokens.",
    ),
    VaultPreset(
        id = "database", version = 1, type = CredentialType.MULTI, group = "Other",
        meta = mapOf(
            "field_names" to "host,port,database,username,password",
        ),
        summary = "Database connection multi-field; value JSON fields host/port/database/username/password",
        guide = "Connection parts are stored as named fields; use 2088580NAME.field references in a " +
            "workspace script to build the connection string in-process. No direct DB driver posture.",
    ),
    VaultPreset(
        id = "webhook-signing", version = 1, type = CredentialType.CLOUD_AK, group = "Other",
        meta = mapOf(
            "sign_profile" to "generic-hmac",
        ),
        summary = "Webhook HMAC signing; meta access_key_id, value=signing secret",
        guide = "Generic HMAC-SHA256 over method/path/timestamp/body hash, sent as " +
            "X-Api-Key/X-Timestamp/X-Signature. Provider-specific schemes (Stripe/GitHub style " +
            "header formats) differ; verify against the receiver docs.",
    ),
    VaultPreset(
        id = "jwt-static", version = 1, type = CredentialType.API_KEY, group = "Other",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
        ),
        summary = "Static JWT Bearer injection; value=JWT, set meta endpoint/api_base_url",
        guide = "The credential value is a pre-issued JWT, injected as Authorization: Bearer. " +
            "Set meta endpoint to the API base and expires_at to the token expiry for reminders.",
    ),
    VaultPreset(
        id = "github", version = 1, type = CredentialType.API_KEY, group = "Git",
        meta = mapOf(
            "header" to "Authorization", "prefix" to "Bearer",
            "endpoint" to "https://api.github.com",
            "api_base_url" to "https://api.github.com",
        ),
        summary = "GitHub token header injection; value=personal access token",
        guide = "The credential value is a personal access token, injected as Authorization: Bearer. " +
            "Call vault_http_exec with relative urls such as /user or /repos/{owner}/{repo}; " +
            "add Accept: application/vnd.github+json and X-GitHub-Api-Version via extra_headers when needed. " +
            "Least privilege: fine-grained token scoped to the repositories actually used.",
    ),
)

internal fun vaultPresetById(id: String): VaultPreset? =
    VAULT_PRESETS.firstOrNull { it.id == id.trim().lowercase() }

/** Identity fields a preset refresh must never overwrite with template values. */
private val PRESET_PRESERVE_KEYS = setOf("client_id", "access_key_id", "account", "username", "project_id", "value_fp", "trashed_at", "client_email", "private_key_id", "tenant_id", "tenancy_ocid", "user_ocid", "fingerprint")

/**
 * Merge a preset template into existing metadata. Template keys win for
 * posture fields; identity fields already filled by the user are preserved.
 * The secret value is not part of metadata and is never touched.
 */
internal fun applyPresetMeta(existing: Map<String, String>, preset: VaultPreset): Map<String, String> {
    val merged = existing.toMutableMap()
    preset.meta.forEach { (k, v) ->
        if (k in PRESET_PRESERVE_KEYS && !existing[k].isNullOrBlank()) return@forEach
        merged[k] = v
    }
    merged["preset_id"] = preset.id
    merged["preset_version"] = preset.version.toString()
    return merged
}

/**
 * Fill-only preset application for the editor: choosing a preset brings in
 * endpoint, templates, field names and the rest of its metadata, but any
 * value the user already filled stays untouched. The user only fills the
 * secret value (and identity fields such as client_id).
 */
internal fun applyPresetMetaFillOnly(
    existing: Map<String, String>,
    preset: VaultPreset,
): Map<String, String> {
    val merged = existing.toMutableMap()
    preset.meta.forEach { (k, v) ->
        if (merged[k].isNullOrBlank()) merged[k] = v
    }
    merged["preset_id"] = preset.id
    merged["preset_version"] = preset.version.toString()
    return merged
}

/**
 * Field box names a preset adds, in preset order: names already present in
 * the editor are kept where they are, missing ones append in order.
 */
internal fun presetFieldNamesToAdd(
    existingNames: List<String>,
    preset: VaultPreset,
): List<String> {
    val wanted = preset.meta["field_names"].orEmpty()
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val present = existingNames.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    return wanted.filter { it !in present }
}

/** True when the bound preset has a newer template version than the credential records. */
internal fun presetUpdateAvailable(meta: Map<String, String>): VaultPreset? {
    val preset = meta["preset_id"]?.let { vaultPresetById(it) } ?: return null
    val recorded = meta["preset_version"]?.toIntOrNull() ?: 0
    return if (recorded < preset.version) preset else null
}

/** One-line posture summary for names listing; full guide stays on demand. */
internal fun vaultPostureSummary(meta: Map<String, String>): String {
    val presetId = meta["preset_id"]?.takeIf { it.isNotBlank() }
    if (presetId != null) {
        val version = meta["preset_version"]?.takeIf { it.isNotBlank() } ?: "0"
        val update = if (presetUpdateAvailable(meta) != null) " preset_update_available" else ""
        return " preset=$presetId@v$version$update"
    }
    val custom = meta["posture_name"]?.takeIf { it.isNotBlank() }
    if (custom != null) return " posture=custom:$custom"
    return ""
}

internal val CUSTOM_POSTURE_MODES = setOf(
    "header", "query", "basic", "oauth2", "oauth2-refresh", "aksk-sign",
    "multi-template", "cookie", "mtls", "saml-form", "ssh-certificate",
)

/** Validate a declarative custom posture; returns an error hint or null. No code, no domain rebinding. */
internal fun validateCustomPosture(mode: String, endpoint: String, guide: String): String? = when {
    mode !in CUSTOM_POSTURE_MODES -> "mode must be one of ${CUSTOM_POSTURE_MODES.joinToString("/")}"
    endpoint.isNotBlank() && !endpoint.startsWith("https://") && !endpoint.startsWith("http://") ->
        "endpoint must start with https:// (http only for loopback/private targets)"
    guide.length > 4000 -> "guide too long (max 4000 chars); keep posture notes concise"
    else -> null
}

/** Declarative posture export: metadata only, never the secret value. */
internal fun exportPostureJson(name: String, type: String, meta: Map<String, String>): String {
    val keys = listOf(
        "preset_id", "preset_version", "posture_name", "posture_mode", "posture_version",
        "endpoint", "api_base_url", "header", "prefix", "query_param",
        "sign_profile", "region", "service", "token_url", "scope",
        "field_names", "body_template", "header_template", "mtls_format",
        "saml_field", "relay_state", "saml_audience",
    )
    return buildJsonObject {
        put("name", name)
        put("type", type)
        keys.forEach { k -> meta[k]?.takeIf { it.isNotBlank() }?.let { put(k, it) } }
        meta["custom.posture_guide"]?.takeIf { it.isNotBlank() }?.let { put("guide", it) }
    }.toString()
}

private fun text(s: String): List<UIMessagePart> = listOf(UIMessagePart.Text(s))

private fun presetListText(): String = buildString {
    append("Preset postures (${VAULT_PRESETS.size}, summary only; get_preset loads the full guide):\n")
    VAULT_PRESETS.forEach { append("  ${it.id}@v${it.version} <${it.type}> ${it.summary}\n") }
}

private fun presetGuideText(preset: VaultPreset): String = buildString {
    append("Preset ${preset.id}@v${preset.version} type=${preset.type} group=${preset.group}\n")
    append("Template meta: ${preset.meta.entries.joinToString(", ") { (k, v) -> "$k=$v" }}\n")
    append("Guide: ${preset.guide}\n")
    append("Bind with vault_credential_posture action=apply_preset name=<CREDENTIAL> preset_id=${preset.id}; ")
    append("the user fills the secret value in the vault UI, values are never set by tools.")
}

private suspend fun applyPreset(
    repository: CredentialVaultRepository,
    name: String,
    preset: VaultPreset,
): String {
    val entry = repository.getByName(name)
    val existingMeta = entry?.let { CredentialMeta.decode(it.metaJson) } ?: emptyMap()
    val merged = applyPresetMeta(existingMeta, preset)
    repository.save(
        name = name,
        value = "",
        description = entry?.description?.takeIf { it.isNotBlank() } ?: preset.summary,
        group = entry?.grp?.takeIf { it.isNotBlank() && it != "Other" } ?: preset.group,
        publicKey = entry?.publicKey ?: "",
        type = preset.type,
        metaJson = CredentialMeta.encode(merged),
    )
    repository.logAccess(name, "ai-tool", "posture_apply_preset")
    val state = if (entry == null) "created placeholder" else "updated metadata (value untouched)"
    return "Preset ${preset.id}@v${preset.version} bound to $name: $state. " +
        "Fill identity meta (client_id/access_key_id) and the secret value in the vault UI if missing."
}

private suspend fun defineCustom(
    repository: CredentialVaultRepository,
    o: JsonObject,
    name: String,
): String {
    val mode = o.optString("mode")?.trim()?.lowercase().orEmpty()
    val endpoint = o.optString("endpoint")?.trim().orEmpty()
    val guide = o.optString("guide")?.trim().orEmpty()
    validateCustomPosture(mode, endpoint, guide)?.let {
        return vaultErrorEnvelope("bad_posture", "parameters", it)
    }
    val entry = repository.getByName(name)
        ?: return vaultErrorEnvelope("not_found", "lookup", "credential does not exist: $name")
    val meta = CredentialMeta.decode(entry.metaJson).toMutableMap()
    meta["posture_name"] = o.optString("posture_name")?.trim()?.takeIf { it.isNotBlank() } ?: "custom"
    meta["posture_mode"] = mode
    meta["posture_version"] = "1"
    listOf("endpoint", "header", "query_param", "sign_profile", "region", "service").forEach { k ->
        o.optString(k)?.trim()?.takeIf { it.isNotBlank() }?.let { meta[k] = it }
    }
    if (endpoint.isNotBlank()) meta["api_base_url"] = endpoint
    if (guide.isNotBlank()) meta["custom.posture_guide"] = guide
    repository.save(entry.name, "", entry.description, entry.grp, entry.publicKey, entry.type, CredentialMeta.encode(meta))
    repository.logAccess(name, "ai-tool", "posture_define_custom")
    return "Custom posture '${meta["posture_name"]}' (mode=$mode) bound to $name. " +
        "Declarative only: no code runs and the credential domain binding is unchanged."
}

private suspend fun importPosture(
    repository: CredentialVaultRepository,
    o: JsonObject,
    name: String,
): String {
    val raw = o.optString("posture_json")?.trim().orEmpty()
    val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: return vaultErrorEnvelope("bad_posture_json", "parameters", "posture_json must be a JSON object from export_posture")
    val entry = repository.getByName(name)
        ?: return vaultErrorEnvelope("not_found", "lookup", "credential does not exist: $name")
    val meta = CredentialMeta.decode(entry.metaJson).toMutableMap()
    val allowed = setOf(
        "preset_id", "preset_version", "posture_name", "posture_mode", "posture_version",
        "endpoint", "api_base_url", "header", "prefix", "query_param",
        "sign_profile", "region", "service", "token_url", "scope",
        "field_names", "body_template", "header_template", "mtls_format",
        "saml_field", "relay_state", "saml_audience",
    )
    obj.forEach { (k, v) ->
        val s = (v as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
        when {
            k in allowed -> meta[k] = s
            k == "guide" -> meta["custom.posture_guide"] = s.take(4000)
        }
    }
    repository.save(entry.name, "", entry.description, entry.grp, entry.publicKey, entry.type, CredentialMeta.encode(meta))
    repository.logAccess(name, "ai-tool", "posture_import")
    return "Posture imported onto $name (metadata only, value untouched)."
}

private suspend fun postureForCredential(repository: CredentialVaultRepository, name: String): String {
    val entry = repository.getByName(name)
        ?: return vaultErrorEnvelope("not_found", "lookup", "credential does not exist: $name")
    val meta = CredentialMeta.decode(entry.metaJson)
    val preset = meta["preset_id"]?.let { vaultPresetById(it) }
    return buildString {
        append("$name <${entry.type}>${vaultPostureSummary(meta)}\n")
        if (preset != null) append(presetGuideText(preset)).append("\n")
        meta["custom.posture_guide"]?.takeIf { it.isNotBlank() }?.let { append("Custom guide: $it\n") }
        if (preset == null && meta["posture_name"].isNullOrBlank()) {
            append("No posture bound. list_presets shows templates; apply_preset or define_custom binds one.")
        }
    }.trimEnd()
}

/**
 * Preset + custom declarative postures. Read actions are approval-free;
 * binding/importing a posture is a metadata mutation (session approval).
 */
fun vaultCredentialPostureTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_credential_posture",
    description =
        "Credential usage postures so a fresh conversation never re-guesses how a secret is used. " +
            "action=list_presets: one-line summaries of built-in templates (eos/volc/aliyun/tencent/huawei/" +
            "aws/azure/gcp/oci/google/microsoft/netcup-legacy/github/hetzner/cloudflare/vultr/" +
            "digitalocean/linode/contabo/ovh/racknerd/gitlab/docker-registry/npm/pypi/database/webhook-signing/jwt-static). action=get_preset preset_id=...: full template + guide (load on demand). " +
            "action=apply_preset name=... preset_id=...: bind template metadata to a credential " +
            "(creates a placeholder if missing; secret value is filled by the user, never by tools). " +
            "action=define_custom name=... mode=header/query/basic/oauth2/oauth2-refresh/aksk-sign/multi-template/cookie/mtls/saml-form/ssh-certificate " +
            "endpoint/header/query_param/sign_profile/region/service/guide: declarative long-tail posture, " +
            "no code execution, domain binding unchanged. action=get name=...: full posture for one credential. " +
            "action=export name=... / action=import name=... posture_json=...: share posture metadata (never values).",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                listOf(
                    "action" to "list_presets / get_preset / apply_preset / define_custom / get / export / import",
                    "name" to "Credential name (UPPER_SNAKE_CASE)",
                    "preset_id" to "Preset id from list_presets",
                    "posture_name" to "Custom posture label",
                    "mode" to "header / query / basic / oauth2 / oauth2-refresh / aksk-sign / multi-template / cookie / mtls / saml-form / ssh-certificate",
                    "endpoint" to "API base endpoint",
                    "header" to "Injection header name",
                    "query_param" to "Query parameter name for query mode",
                    "sign_profile" to "AK/SK signing profile",
                    "region" to "Cloud region",
                    "service" to "Cloud service code",
                    "guide" to "Usage notes for the assistant (max 4000 chars, no secrets)",
                    "posture_json" to "Exported posture JSON for import",
                ).forEach { (k, d) -> put(k, buildJsonObject { put("type", "string"); put("description", d) }) }
            },
            required = listOf("action"),
        )
    },
    needsApproval = { params ->
        val action = params.jsonObjectOrNull?.optString("action") ?: "list_presets"
        vaultApprovalTier("posture_$action", external = false) != VaultApprovalTier.USE
    },
    execute = { params ->
        text(dispatchPosture(context, repository, params.jsonObjectOrNull ?: JsonObject(emptyMap())))
    },
)

private suspend fun dispatchPosture(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    o: JsonObject,
): String {
    val action = o.optString("action")?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: "list_presets"
    if (action == "list_presets") return presetListText()
    if (action == "get_preset") return presetGuideOrError(o)
    val name = o.optString("name")?.trim()?.takeIf { it.isNotBlank() }
        ?: return vaultErrorEnvelope("missing_name", "parameters", "name is required for action=$action")
    if (action in setOf("apply_preset", "define_custom", "import") &&
        !VaultSessionManager(context).hasUnrestrictedAuthorization()
    ) {
        return vaultErrorEnvelope("vault_locked", "authorization", "complete Vault authorization first, then retry")
    }
    return when (action) {
        "apply_preset" -> vaultPresetById(o.optString("preset_id").orEmpty())
            ?.let { applyPreset(repository, name, it) }
            ?: unknownPresetError()
        "define_custom" -> defineCustom(repository, o, name)
        "import" -> importPosture(repository, o, name)
        "get" -> postureForCredential(repository, name)
        "export" -> repository.getByName(name)
            ?.let { exportPostureJson(it.name, it.type, CredentialMeta.decode(it.metaJson)) }
            ?: vaultErrorEnvelope("not_found", "lookup", "credential does not exist: $name")
        else -> vaultErrorEnvelope(
            "bad_action", "parameters",
            "action must be list_presets/get_preset/apply_preset/define_custom/get/export/import",
        )
    }
}

private fun unknownPresetError(): String = vaultErrorEnvelope(
    "unknown_preset", "lookup",
    "preset_id must be one of ${VAULT_PRESETS.joinToString("/") { it.id }}",
)

private fun presetGuideOrError(o: JsonObject): String =
    vaultPresetById(o.optString("preset_id").orEmpty())?.let { presetGuideText(it) } ?: unknownPresetError()
