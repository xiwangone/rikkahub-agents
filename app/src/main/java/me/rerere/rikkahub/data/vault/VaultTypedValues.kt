package me.rerere.rikkahub.data.vault

import java.net.URLEncoder
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Typed credential values that carry more than one secret field.
 *
 * Storage stays in the existing encrypted value column (no schema change):
 * each form is a JSON object behind a versioned prefix, or a plain text form
 * a user can paste in the editor (cookie header, SAML assertion, PEM bundle).
 * Non-sensitive posture (templates, field names, expiry) lives in metadata;
 * field values never enter metadata, tool output, or logs.
 */

/** Typed-value parse/validation failure; the message is envelope-ready and value-free. */
internal class VaultTypedException(message: String) : IllegalArgumentException(message)

internal object VaultMultiField {
    const val VALUE_PREFIX = "vault-multi:v1:"
    private const val MAX_FIELDS = 32
    private val FIELD_NAME = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
    // Android ICU 要求右花括号也必须转义：未转义的 `}}` 在真机 Pattern.compile 时抛 PatternSyntaxException
    // （类静态初始化失败 → ExceptionInInitializerError，JVM 单测不暴露，只有 Android 上崩）。
    private val PLACEHOLDER = Regex("""\{\{\s*([A-Za-z][A-Za-z0-9_-]*)\s*\}\}""")

    fun encodeFields(fields: Map<String, String>): String =
        VALUE_PREFIX + buildJsonObject { fields.forEach { (k, v) -> put(k, v) } }.toString()

    fun isMultiValue(value: String): Boolean = value.trimStart().startsWith(VALUE_PREFIX)

    /**
     * Parse the encrypted multi-field value. Accepts the prefixed form and a
     * bare JSON object (editor paste / import). Nested values are rejected:
     * every field is one scalar secret or identifier.
     */
    fun parseFields(value: String): Map<String, String> {
        val raw = value.trim().removePrefix(VALUE_PREFIX).trim()
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: throw VaultTypedException(
                "multi-fields credential value must be a JSON object of field values, " +
                    "for example {\"customernumber\":\"...\",\"apikey\":\"...\",\"apipassword\":\"...\"}",
            )
        if (obj.isEmpty()) throw VaultTypedException("multi-fields credential has no fields filled in")
        if (obj.size > MAX_FIELDS) {
            throw VaultTypedException("multi-fields credential has more than $MAX_FIELDS fields")
        }
        return obj.entries.associate { (name, element) ->
            if (!FIELD_NAME.matches(name)) {
                throw VaultTypedException("multi-fields field name is invalid: $name")
            }
            val fieldValue = (element as? JsonPrimitive)?.contentOrNull
                ?: throw VaultTypedException("multi-fields field $name must be a plain string value")
            name to fieldValue
        }
    }

    fun placeholderNames(template: String): List<String> =
        PLACEHOLDER.findAll(template).map { it.groupValues[1] }.distinct().toList()

    /**
     * Render `{{field}}` placeholders. Credential fields win over caller
     * parameters, so a caller cannot shadow a stored field. Missing names are
     * listed (names only) instead of rendering a partial secret-bearing body.
     */
    fun renderTemplate(
        template: String,
        fields: Map<String, String>,
        params: Map<String, String> = emptyMap(),
        jsonEscape: Boolean = false,
    ): String {
        val missing = placeholderNames(template).filter { name ->
            fields[name].isNullOrBlank() && params[name].isNullOrBlank()
        }
        if (missing.isNotEmpty()) {
            throw VaultTypedException(
                "missing credential field(s): ${missing.joinToString(", ")}; " +
                    "fill them in the credential editor (field values stay in the vault)",
            )
        }
        return PLACEHOLDER.replace(template) { match ->
            val name = match.groupValues[1]
            val resolved = fields[name]?.takeIf { it.isNotBlank() } ?: params.getValue(name)
            if (jsonEscape) jsonEscape(resolved) else resolved
        }
    }

    private fun jsonEscape(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    /** Deep-merge [overlay] over [base]; overlay leaves win (credential template is authoritative). */
    fun deepMergeJson(base: JsonObject, overlay: JsonObject): JsonObject = buildJsonObject {
        base.forEach { (key, value) ->
            val over = overlay[key]
            if (value is JsonObject && over is JsonObject) put(key, deepMergeJson(value, over))
            else if (over == null) put(key, value)
        }
        overlay.forEach { (key, value) ->
            if (base[key] !is JsonObject || value !is JsonObject) put(key, value)
        }
    }

    data class Injection(val headers: Map<String, String>, val bodyOverride: String?)

    /**
     * Build the header/body injection for one call.
     *
     * Body posture, in order: metadata `body_template` (caller body, when
     * present, must be a JSON object supplying non-secret parameters and
     * extra object members, deep-merged under the rendered template);
     * otherwise `{{field}}` placeholders in the caller body. Header posture:
     * metadata `header_template` rendered into metadata `header`.
     */
    fun buildInjection(meta: Map<String, String>, value: String, callerBody: String): Injection {
        val fields = parseFields(value)
        val headers = buildHeader(meta, fields)
        val bodyTemplate = meta["body_template"]?.trim()?.takeIf { it.isNotBlank() }
        val body = when {
            bodyTemplate != null -> renderBodyTemplate(bodyTemplate, fields, callerBody)
            callerBody.isNotBlank() && placeholderNames(callerBody).isNotEmpty() ->
                renderTemplate(callerBody, fields, jsonEscape = callerBody.trimStart().startsWith("{"))
            headers.isNotEmpty() -> null
            else -> throw VaultTypedException(
                "multi-fields credential needs metadata body_template/header_template, " +
                    "or {{field}} placeholders in the request body",
            )
        }
        return Injection(headers, body)
    }

    private fun buildHeader(meta: Map<String, String>, fields: Map<String, String>): Map<String, String> {
        val template = meta["header_template"]?.trim()?.takeIf { it.isNotBlank() } ?: return emptyMap()
        val headerName = meta["header"]?.trim()?.takeIf { it.isNotBlank() }
            ?: throw VaultTypedException(
                "multi-fields header_template needs metadata header naming the target header",
            )
        val rendered = renderTemplate(template, fields)
        if (rendered.any { it == '\r' || it == '\n' }) {
            throw VaultTypedException("multi-fields header value contains a line break; check the field values")
        }
        return mapOf(headerName to rendered)
    }

    private fun renderBodyTemplate(
        template: String,
        fields: Map<String, String>,
        callerBody: String,
    ): String {
        val callerObject = if (callerBody.isBlank()) {
            null
        } else {
            runCatching { Json.parseToJsonElement(callerBody) as? JsonObject }.getOrNull()
                ?: throw VaultTypedException(
                    "with a body_template credential, body must be a JSON object of non-secret " +
                        "parameters (for example {\"action\":\"infoDomain\"}) or be omitted",
                )
        }
        val params = callerObject?.entries
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()
        val rendered = renderTemplate(template, fields, params, jsonEscape = true)
        val renderedObject = runCatching { Json.parseToJsonElement(rendered) as? JsonObject }.getOrNull()
        if (template.trimStart().startsWith("{") && renderedObject == null) {
            throw VaultTypedException("body_template did not render to valid JSON; check the template syntax")
        }
        if (callerObject == null || renderedObject == null) return rendered
        return deepMergeJson(callerObject, renderedObject).toString()
    }
}

/** Cookie/session header value: pasted `name=value; name2=value2`, injected as one Cookie header. */
internal object VaultCookieValue {
    private val COOKIE_NAME = Regex("[!#$%&'*+\\-.^_`|~0-9A-Za-z]+")

    fun normalize(value: String): String {
        var raw = value.trim()
        if (raw.startsWith("Cookie:", ignoreCase = true)) raw = raw.substringAfter(':').trim()
        if (raw.isBlank()) throw VaultTypedException("cookie-session credential value is empty")
        if (raw.any { it == '\r' || it == '\n' || it.code < 0x20 }) {
            throw VaultTypedException("cookie value contains control characters; paste a single Cookie header line")
        }
        val pairs = raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (pairs.isEmpty()) throw VaultTypedException("cookie-session credential value is empty")
        pairs.forEach { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0 || !COOKIE_NAME.matches(pair.substring(0, eq).trim())) {
                throw VaultTypedException("cookie value must be name=value pairs separated by ';'")
            }
        }
        return pairs.joinToString("; ")
    }

    fun cookieNames(value: String): List<String> = runCatching {
        normalize(value).split(';').map { it.substringBefore('=').trim() }
    }.getOrDefault(emptyList())

    fun pairValues(value: String): List<String> = runCatching {
        normalize(value).split(';').map { it.substringAfter('=', "").trim() }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
}

/** SAML assertion value: raw XML or its base64 form, injected as a form field. */
internal object VaultSamlValue {
    data class Info(
        val audience: String?,
        val nameId: String?,
        val issuer: String?,
        val notOnOrAfterMs: Long?,
    )

    private fun decodeXml(value: String): String? {
        val raw = value.trim()
        if (raw.startsWith("<")) return raw
        val compact = raw.filterNot { it.isWhitespace() }
        val decoded = runCatching { Base64.getDecoder().decode(compact) }.getOrNull() ?: return null
        val text = runCatching { String(decoded, Charsets.UTF_8) }.getOrNull() ?: return null
        return text.trimStart().takeIf { it.startsWith("<") }
    }

    private fun elementText(xml: String, localName: String): String? =
        Regex("""<(?:[A-Za-z0-9_-]+:)?$localName(?:\s[^>]*)?>([^<]+)</""")
            .find(xml)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }

    /** Identity/expiry facts from the assertion text; tolerant, no XML parser on untrusted input. */
    fun parseInfo(value: String): Info {
        val xml = decodeXml(value) ?: return Info(null, null, null, null)
        val expiry = Regex("""NotOnOrAfter="([^"]+)"""").findAll(xml)
            .mapNotNull { parseExpiryMs(it.groupValues[1]) }
            .minOrNull()
        return Info(
            audience = elementText(xml, "Audience"),
            nameId = elementText(xml, "NameID"),
            issuer = elementText(xml, "Issuer"),
            notOnOrAfterMs = expiry,
        )
    }

    /** Base64 form expected by a SAMLResponse form field. */
    fun responseFieldValue(value: String): String {
        val raw = value.trim()
        if (raw.startsWith("<")) {
            return Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
        }
        val compact = raw.filterNot { it.isWhitespace() }
        if (compact.isBlank() || runCatching { Base64.getDecoder().decode(compact) }.isFailure) {
            throw VaultTypedException("saml-assertion value must be assertion XML or its base64 form")
        }
        return compact
    }

    /**
     * Form body for one call. A caller body containing `{{saml_response}}`
     * is rendered in place; an empty caller body becomes the standard
     * `SAMLResponse=...` form (plus metadata relay_state when set).
     */
    fun buildBody(meta: Map<String, String>, value: String, callerBody: String, nowMs: Long): String {
        val info = parseInfo(value)
        val expiry = info.notOnOrAfterMs ?: parseExpiryMs(meta["saml_not_after"])
        if (expiry != null && nowMs >= expiry) {
            throw VaultTypedException(
                "SAML assertion expired at ${java.time.Instant.ofEpochMilli(expiry)}; " +
                    "obtain a fresh assertion and update the credential value",
            )
        }
        val fieldValue = responseFieldValue(value)
        if (callerBody.contains("{{saml_response}}")) {
            return callerBody.replace(
                "{{saml_response}}",
                if (callerBody.trimStart().startsWith("{")) fieldValue else urlEncode(fieldValue),
            )
        }
        if (callerBody.isNotBlank()) {
            throw VaultTypedException(
                "saml-assertion injection builds the form body itself; omit body or put " +
                    "{{saml_response}} where the assertion belongs",
            )
        }
        val field = meta["saml_field"]?.trim()?.takeIf { it.isNotBlank() } ?: "SAMLResponse"
        val relay = meta["relay_state"]?.trim()?.takeIf { it.isNotBlank() }
        return buildString {
            append(field).append('=').append(urlEncode(fieldValue))
            if (relay != null) append("&RelayState=").append(urlEncode(relay))
        }
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
}

/** OpenSSH certificate paired with its private key, stored as one encrypted value. */
internal object VaultSshCertValue {
    const val VALUE_PREFIX = "vault-ssh-cert:v1:"

    data class Pairing(val privateKey: String, val certificate: String, val passphrase: String?)

    fun encode(privateKey: String, certificate: String, passphrase: String? = null): String =
        VALUE_PREFIX + buildJsonObject {
            put("private_key", privateKey)
            put("certificate", certificate)
            passphrase?.takeIf { it.isNotBlank() }?.let { put("passphrase", it) }
        }.toString()

    fun isCertValue(value: String): Boolean = value.trimStart().startsWith(VALUE_PREFIX)

    fun looksLikeCertificateLine(text: String): Boolean =
        text.lineSequence().any { line ->
            val first = line.trim().substringBefore(' ')
            first.endsWith("-cert-v01@openssh.com")
        }

    /**
     * Accepted shapes: prefixed/bare JSON pairing; a value holding both the
     * private-key block and the certificate line; or the private key as the
     * value with the certificate line in the public-key column.
     */
    fun parse(value: String, publicKey: String): Pairing {
        val raw = value.trim()
        val jsonText = raw.removePrefix(VALUE_PREFIX).trim()
        if (jsonText.startsWith("{")) {
            val obj = runCatching { Json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
            if (obj != null) {
                fun field(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
                    (obj[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                }
                val key = field("private_key", "privateKey")
                val cert = field("certificate", "cert")
                if (key != null && cert != null) {
                    return Pairing(key, cert.trim(), field("passphrase"))
                }
                throw VaultTypedException(
                    "ssh-certificate value JSON must carry private_key and certificate fields",
                )
            }
        }
        val certLine = raw.lineSequence().map { it.trim() }
            .firstOrNull { it.substringBefore(' ').endsWith("-cert-v01@openssh.com") }
        if (certLine != null && raw.contains("PRIVATE KEY-----")) {
            val key = raw.lineSequence().filterNot { it.trim() == certLine }.joinToString("\n").trim()
            return Pairing(key, certLine, null)
        }
        if (raw.contains("PRIVATE KEY-----") && looksLikeCertificateLine(publicKey)) {
            val cert = publicKey.lineSequence().map { it.trim() }
                .first { it.substringBefore(' ').endsWith("-cert-v01@openssh.com") }
            return Pairing(raw, cert, null)
        }
        throw VaultTypedException(
            "ssh-certificate credential needs its private key and the -cert.pub line together: " +
                "store {\"private_key\":\"...\",\"certificate\":\"...-cert-v01@openssh.com ...\"} as the value, " +
                "or put the certificate line in the public-key field",
        )
    }
}

/** Parse an expiry fact: epoch ms, ISO instant, or ISO date (start of day, local zone). */
internal fun parseExpiryMs(raw: String?): Long? {
    val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    text.toLongOrNull()?.let { return it }
    runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()?.let { return it }
    return runCatching {
        java.time.LocalDate.parse(text)
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
}

/**
 * Individual secret parts inside a typed value, for output masking. The whole
 * value is already a masking rule; parts catch an echoed single field.
 */
internal fun typedSecretParts(type: String, value: String): List<String> =
    VaultMultiValue.secretParts(value) + typedMainSecretParts(type, VaultMultiValue.mainOf(value) ?: value)

private fun typedMainSecretParts(type: String, value: String): List<String> = when (CredentialType.normalize(type)) {
    CredentialType.MULTI -> runCatching { VaultMultiField.parseFields(value).values.toList() }
        .getOrDefault(emptyList())
    CredentialType.COOKIE -> VaultCookieValue.pairValues(value)
    CredentialType.SAML -> listOfNotNull(
        value.trim().takeIf { it.isNotBlank() },
        runCatching { VaultSamlValue.responseFieldValue(value) }.getOrNull(),
    )
    CredentialType.SSH_CERT -> runCatching { VaultSshCertValue.parse(value, "").privateKey }
        .getOrNull()?.let { listOf(it) }.orEmpty()
    CredentialType.MTLS -> mtlsSecretParts(value)
    else -> emptyList()
}

/**
 * Non-sensitive summary facts derived from a typed value at save time, so
 * names listing can show fields/principals/expiry without decrypting.
 * Derivation failure yields no summary instead of blocking the save; the
 * use path still reports the concrete parse problem.
 */
internal fun typedSummaryMeta(type: String, value: String, publicKey: String): Map<String, String> {
    if (value.isBlank()) return emptyMap()
    // Extra multi-value fields apply to every type: their names/dates/flags
    // summary merges over the type-specific summary below.
    val multiSummary = VaultMultiValue.summaryMeta(value)
    val main = VaultMultiValue.mainOf(value) ?: value
    return multiSummary + runCatching {
        when (CredentialType.normalize(type)) {
            CredentialType.MULTI -> mapOf(
                "field_names" to VaultMultiField.parseFields(value).keys.joinToString(","),
            )
            CredentialType.MTLS -> VaultMtls.summarize(main)?.let { material ->
                val notAfter = java.time.Instant.ofEpochMilli(material.notAfterMs).toString()
                val expiresAt = material.notAfterMs.toString()
                mapOf(
                    "mtls_format" to material.format,
                    "cert_subject" to material.subject,
                    "cert_issuer" to material.issuer,
                    "cert_not_after" to notAfter,
                    "expires_at" to expiresAt,
                )
            }.orEmpty()
            CredentialType.SSH_CERT -> {
                val pairing = VaultSshCertValue.parse(main, publicKey)
                val info = me.rerere.rikkahub.data.ai.tools.local.parseSshCertificate(pairing.certificate)
                buildMap {
                    if (info.principals.isNotEmpty()) {
                        put("ssh_cert_principals", info.principals.joinToString(","))
                    }
                    if (info.keyId.isNotBlank()) put("ssh_cert_key_id", info.keyId)
                    put(
                        "ssh_cert_not_after",
                        if (info.validBeforeEpochSeconds == -1L) {
                            "never"
                        } else {
                            java.time.Instant.ofEpochSecond(info.validBeforeEpochSeconds).toString()
                        },
                    )
                }
            }
            CredentialType.COOKIE -> mapOf(
                "cookie_names" to VaultCookieValue.cookieNames(main).joinToString(","),
            ).filterValues { it.isNotBlank() }
            CredentialType.SAML -> {
                val info = VaultSamlValue.parseInfo(main)
                buildMap {
                    info.audience?.let { put("saml_audience", it) }
                    info.nameId?.let { put("saml_name_id", it) }
                    info.notOnOrAfterMs?.let {
                        put("saml_not_after", java.time.Instant.ofEpochMilli(it).toString())
                    }
                }
            }
            else -> emptyMap()
        }
    }.getOrDefault(emptyMap())
}
