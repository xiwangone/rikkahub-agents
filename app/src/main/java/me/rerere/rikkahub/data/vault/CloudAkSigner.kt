package me.rerere.rikkahub.data.vault

import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 云 AK/SK 请求签名：密文是 secret key，明文元数据带 access_key_id 与签名配置。
 *
 * 签名只在进程内计算，secret 不进请求、不进日志、不回显；请求只带签名结果与
 * access key id（标识而非秘密）。各 profile 的 canonicalization 细节差异很大
 * （参数排序、编码口径、派生密钥路径、时间格式），固化在此并以测试向量锁定，
 * 调用方只给 method/url/body，不需要自己拼签名串。
 */
internal object CloudAkProfile {
    const val VOLC = "volc"
    const val ALIYUN_RPC = "aliyun-rpc"
    const val TENCENT_TC3 = "tencent-tc3"
    const val HUAWEI = "huawei"
    const val AWS_SIGV4 = "aws-sigv4"
    const val GENERIC_HMAC = "generic-hmac"
    const val OCI = "oci"
    val KNOWN: Set<String> = setOf(VOLC, ALIYUN_RPC, TENCENT_TC3, HUAWEI, AWS_SIGV4, GENERIC_HMAC, OCI)
}

/** 签名配置（全部来自明文元数据，无秘密）。 */
internal data class CloudAkConfig(
    val profile: String,
    val accessKeyId: String,
    val region: String,
    val service: String,
    val apiBaseUrl: String?,
    val tenancyOcid: String = "",
    val userOcid: String = "",
    val fingerprint: String = "",
) {
    companion object {
        /** 配置不全返回 null，调用方以统一信封报错并指出缺哪项。 */
        fun fromMeta(meta: Map<String, String>): CloudAkConfig? {
            val profile = meta["sign_profile"]?.trim()?.lowercase().orEmpty()
            val ak = meta["access_key_id"]?.trim().orEmpty()
            if (profile !in CloudAkProfile.KNOWN) return null
            if (profile != CloudAkProfile.OCI && ak.isEmpty()) return null
            val ociIncomplete = profile == CloudAkProfile.OCI &&
                listOf("tenancy_ocid", "user_ocid", "fingerprint").any { meta[it].isNullOrBlank() }
            if (ociIncomplete) return null
            val region = meta["region"]?.trim().orEmpty()
            val service = meta["service"]?.trim().orEmpty()
            // 需要 scope 的 profile 缺 region/service 时签名必然被拒，提前判配置不全。
            if (profile in setOf(CloudAkProfile.VOLC, CloudAkProfile.AWS_SIGV4) &&
                (region.isEmpty() || service.isEmpty())
            ) return null
            if (profile == CloudAkProfile.TENCENT_TC3 && service.isEmpty()) return null
            return CloudAkConfig(
                profile, ak, region, service, meta["api_base_url"]?.trim()?.ifBlank { null },
                tenancyOcid = meta["tenancy_ocid"]?.trim().orEmpty(),
                userOcid = meta["user_ocid"]?.trim().orEmpty(),
                fingerprint = meta["fingerprint"]?.trim().orEmpty(),
            )
        }

        fun missingFields(meta: Map<String, String>): List<String> {
            val missing = mutableListOf<String>()
            val profile = meta["sign_profile"]?.trim()?.lowercase().orEmpty()
            if (profile !in CloudAkProfile.KNOWN) missing += "sign_profile(${CloudAkProfile.KNOWN.joinToString("/")})"
            if (profile == CloudAkProfile.OCI) {
                if (meta["tenancy_ocid"].isNullOrBlank()) missing += "tenancy_ocid"
                if (meta["user_ocid"].isNullOrBlank()) missing += "user_ocid"
                if (meta["fingerprint"].isNullOrBlank()) missing += "fingerprint"
            } else if (meta["access_key_id"].isNullOrBlank()) missing += "access_key_id"
            if (profile in setOf(CloudAkProfile.VOLC, CloudAkProfile.AWS_SIGV4)) {
                if (meta["region"].isNullOrBlank()) missing += "region"
                if (meta["service"].isNullOrBlank()) missing += "service"
            }
            if (profile == CloudAkProfile.TENCENT_TC3 && meta["service"].isNullOrBlank()) missing += "service"
            return missing
        }
    }
}

/** 签名失败统一信封：错误码、卡在哪一环、可行动提示；不含 secret。 */
internal class CloudAkException(
    val code: String,
    val stage: String,
    val hint: String,
) : Exception("{\"error\":{\"code\":\"$code\",\"stage\":\"$stage\",\"hint\":\"$hint\"}}")

/** 签名结果：要注入的请求头，以及（仅 aliyun-rpc）要追加的查询参数。 */
internal data class CloudAkSigned(
    val headers: Map<String, String>,
    val queryParams: Map<String, String> = emptyMap(),
)

internal object CloudAkSigner {

    private val basicDate: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val dayDate: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
    private val isoDate: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
    private val tcDate: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)

    /** 目标域校验：api_base_url 填了就要求请求 host 与之一致，防签名被带去别的站。 */
    fun validateTarget(config: CloudAkConfig, url: String): CloudAkException? {
        val base = config.apiBaseUrl ?: return null
        val baseHost = runCatching { URI(base).host?.lowercase() }.getOrNull()
        val targetHost = runCatching { URI(url).host?.lowercase() }.getOrNull()
        if (baseHost.isNullOrBlank() || targetHost.isNullOrBlank() || baseHost != targetHost) {
            return CloudAkException(
                code = "target_domain_mismatch",
                stage = "validate_target",
                hint = "request host does not match credential api_base_url host; " +
                    "call the bound endpoint or update the credential metadata",
            )
        }
        return null
    }

    fun sign(
        config: CloudAkConfig,
        secret: String,
        method: String,
        url: String,
        body: String,
        contentType: String = "application/json; charset=utf-8",
        now: Instant = Instant.now(),
        nonce: String = UUID.randomUUID().toString(),
    ): CloudAkSigned {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: throw CloudAkException("invalid_url", "parse_url", "url is not a valid http(s) URL")
        val host = uri.host?.lowercase()
            ?: throw CloudAkException("invalid_url", "parse_url", "url must include a host")
        val path = uri.rawPath?.ifBlank { "/" } ?: "/"
        val query = CloudAkCrypto.parseQuery(uri.rawQuery)
        return when (config.profile) {
            CloudAkProfile.VOLC -> signVolc(config, secret, method, host, path, query, body, contentType, now)
            CloudAkProfile.AWS_SIGV4 -> signAws(config, secret, method, host, path, query, body, contentType, now)
            CloudAkProfile.HUAWEI -> signHuawei(config, secret, method, host, path, query, body, contentType, now)
            CloudAkProfile.TENCENT_TC3 -> signTencent(config, secret, method, host, path, query, body, contentType, now)
            CloudAkProfile.ALIYUN_RPC -> signAliyun(config, secret, method, query, now, nonce)
            CloudAkProfile.GENERIC_HMAC -> signGeneric(config, secret, method, path, query, body, now)
            CloudAkProfile.OCI -> signOci(config, secret, method, host, path, query, body, contentType, now)
            else -> throw CloudAkException(
                "unknown_profile", "resolve_config",
                "sign_profile must be one of ${CloudAkProfile.KNOWN.joinToString("/")}",
            )
        }
    }

    // 火山引擎：HMAC-SHA256，scope=<date>/<region>/<service>/request，
    // 签 content-type;host;x-content-sha256;x-date，派生密钥无前缀。
    private fun signVolc(
        c: CloudAkConfig, secret: String, method: String, host: String, path: String,
        query: List<Pair<String, String>>, body: String, contentType: String, now: Instant,
    ): CloudAkSigned {
        val xDate = basicDate.format(now)
        val day = dayDate.format(now)
        val bodyHash = CloudAkCrypto.sha256Hex(body)
        val canonicalHeaders = "content-type:$contentType\nhost:$host\n" +
            "x-content-sha256:$bodyHash\nx-date:$xDate\n"
        val signedHeaders = "content-type;host;x-content-sha256;x-date"
        val canonical = "$method\n$path\n${CloudAkCrypto.canonicalQuery(query)}\n$canonicalHeaders\n$signedHeaders\n$bodyHash"
        val scope = "$day/${c.region}/${c.service}/request"
        val stringToSign = "HMAC-SHA256\n$xDate\n$scope\n${CloudAkCrypto.sha256Hex(canonical)}"
        var key = CloudAkCrypto.hmac(secret.toByteArray(), day)
        key = CloudAkCrypto.hmac(key, c.region)
        key = CloudAkCrypto.hmac(key, c.service)
        key = CloudAkCrypto.hmac(key, "request")
        val signature = CloudAkCrypto.hex(CloudAkCrypto.hmac(key, stringToSign))
        return CloudAkSigned(
            mapOf(
                "Authorization" to "HMAC-SHA256 Credential=${c.accessKeyId}/$scope, " +
                    "SignedHeaders=$signedHeaders, Signature=$signature",
                "X-Date" to xDate,
                "X-Content-Sha256" to bodyHash,
                "Content-Type" to contentType,
            ),
        )
    }

    // AWS SigV4：AWS4-HMAC-SHA256，scope=<date>/<region>/<service>/aws4_request，
    // 派生密钥以 "AWS4"+secret 起步，签 content-type;host;x-amz-date。
    private fun signAws(
        c: CloudAkConfig, secret: String, method: String, host: String, path: String,
        query: List<Pair<String, String>>, body: String, contentType: String, now: Instant,
    ): CloudAkSigned {
        val amzDate = basicDate.format(now)
        val day = dayDate.format(now)
        val bodyHash = CloudAkCrypto.sha256Hex(body)
        // S3 协议（含 Cloudflare R2 的 s3 profile）要求 x-amz-content-sha256 进签名头。
        val s3Payload = c.service.equals("s3", ignoreCase = true)
        val payloadHeader = if (s3Payload) "x-amz-content-sha256:$bodyHash\n" else ""
        val canonicalHeaders = "content-type:$contentType\nhost:$host\n${payloadHeader}x-amz-date:$amzDate\n"
        val signedHeaders = if (s3Payload) "content-type;host;x-amz-content-sha256;x-amz-date" else "content-type;host;x-amz-date"
        val canonical = "$method\n$path\n${CloudAkCrypto.canonicalQuery(query)}\n$canonicalHeaders\n$signedHeaders\n$bodyHash"
        val scope = "$day/${c.region}/${c.service}/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n${CloudAkCrypto.sha256Hex(canonical)}"
        var key = CloudAkCrypto.hmac(("AWS4$secret").toByteArray(), day)
        key = CloudAkCrypto.hmac(key, c.region)
        key = CloudAkCrypto.hmac(key, c.service)
        key = CloudAkCrypto.hmac(key, "aws4_request")
        val signature = CloudAkCrypto.hex(CloudAkCrypto.hmac(key, stringToSign))
        val out = mutableMapOf(
            "Authorization" to "AWS4-HMAC-SHA256 Credential=${c.accessKeyId}/$scope, " +
                "SignedHeaders=$signedHeaders, Signature=$signature",
            "X-Amz-Date" to amzDate,
            "Content-Type" to contentType,
        )
        if (s3Payload) out["X-Amz-Content-Sha256"] = bodyHash
        return CloudAkSigned(out)
    }

    // 华为云：SDK-HMAC-SHA256，签名=HMAC(secret, stringToSign) 直接算、不派生，
    // 签 content-type;host;x-sdk-date。
    private fun signHuawei(
        c: CloudAkConfig, secret: String, method: String, host: String, path: String,
        query: List<Pair<String, String>>, body: String, contentType: String, now: Instant,
    ): CloudAkSigned {
        val sdkDate = basicDate.format(now)
        val bodyHash = CloudAkCrypto.sha256Hex(body)
        // 华为规范：canonical URI 必须以 "/" 结尾（请求路径无尾斜杠时补上，否则验签失败）。
        val canonicalPath = if (path.endsWith("/")) path else "$path/"
        val canonicalHeaders = "content-type:$contentType\nhost:$host\nx-sdk-date:$sdkDate\n"
        val signedHeaders = "content-type;host;x-sdk-date"
        val canonical = "$method\n$canonicalPath\n${CloudAkCrypto.canonicalQuery(query)}\n$canonicalHeaders\n$signedHeaders\n$bodyHash"
        val stringToSign = "SDK-HMAC-SHA256\n$sdkDate\n${CloudAkCrypto.sha256Hex(canonical)}"
        val signature = CloudAkCrypto.hex(CloudAkCrypto.hmac(secret.toByteArray(), stringToSign))
        return CloudAkSigned(
            mapOf(
                "Authorization" to "SDK-HMAC-SHA256 Access=${c.accessKeyId}, " +
                    "SignedHeaders=$signedHeaders, Signature=$signature",
                "X-Sdk-Date" to sdkDate,
                "Content-Type" to contentType,
            ),
        )
    }

    // 腾讯云 TC3：TC3-HMAC-SHA256，scope=<yyyy-MM-dd>/<service>/tc3_request，
    // 派生密钥以 "TC3"+secret 起步，签 content-type;host，时间戳走 X-TC-Timestamp。
    private fun signTencent(
        c: CloudAkConfig, secret: String, method: String, host: String, path: String,
        query: List<Pair<String, String>>, body: String, contentType: String, now: Instant,
    ): CloudAkSigned {
        val timestamp = now.epochSecond
        val date = tcDate.format(now)
        val bodyHash = CloudAkCrypto.sha256Hex(body)
        val canonicalHeaders = "content-type:$contentType\nhost:$host\n"
        val signedHeaders = "content-type;host"
        val canonical = "$method\n$path\n${CloudAkCrypto.canonicalQuery(query)}\n$canonicalHeaders\n$signedHeaders\n$bodyHash"
        val scope = "$date/${c.service}/tc3_request"
        val stringToSign = "TC3-HMAC-SHA256\n$timestamp\n$scope\n${CloudAkCrypto.sha256Hex(canonical)}"
        var key = CloudAkCrypto.hmac(("TC3$secret").toByteArray(), date)
        key = CloudAkCrypto.hmac(key, c.service)
        key = CloudAkCrypto.hmac(key, "tc3_request")
        val signature = CloudAkCrypto.hex(CloudAkCrypto.hmac(key, stringToSign))
        return CloudAkSigned(
            mapOf(
                "Authorization" to "TC3-HMAC-SHA256 Credential=${c.accessKeyId}/$scope, " +
                    "SignedHeaders=$signedHeaders, Signature=$signature",
                "X-TC-Timestamp" to timestamp.toString(),
                "Content-Type" to contentType,
            ),
        )
    }

    // 阿里云 RPC：公共参数进 query，参数排序后 percent-encode 拼 canonical，
    // stringToSign=<METHOD>&%2F&<encode(canonical)>，HMAC-SHA1 密钥为 secret+"&"，Base64。
    private fun signAliyun(
        c: CloudAkConfig, secret: String, method: String,
        query: List<Pair<String, String>>, now: Instant, nonce: String,
    ): CloudAkSigned {
        val params = query.toMap().toMutableMap()
        params.putIfAbsent("AccessKeyId", c.accessKeyId)
        params.putIfAbsent("SignatureMethod", "HMAC-SHA1")
        params.putIfAbsent("SignatureVersion", "1.0")
        params.putIfAbsent("SignatureNonce", nonce)
        params.putIfAbsent("Timestamp", isoDate.format(now))
        params.putIfAbsent("Format", "JSON")
        params.remove("Signature")
        val canonical = params.entries.sortedBy { it.key }
            .joinToString("&") { "${CloudAkCrypto.percentEncode(it.key)}=${CloudAkCrypto.percentEncode(it.value)}" }
        val stringToSign = "$method&${CloudAkCrypto.percentEncode("/")}&${CloudAkCrypto.percentEncode(canonical)}"
        val signature = Base64.getEncoder().encodeToString(
            CloudAkCrypto.hmac(("$secret&").toByteArray(), stringToSign, "HmacSHA1"),
        )
        return CloudAkSigned(emptyMap(), params + ("Signature" to signature))
    }

    // Oracle OCI HTTP signatures: RSA-SHA256 over (request-target)/host/date,
    // plus x-content-sha256/content-type/content-length for body methods.
    // Secret value is the API signing private key PEM (PKCS#8).
    private fun signOci(
        c: CloudAkConfig, secret: String, method: String, host: String, path: String,
        query: List<Pair<String, String>>, body: String, contentType: String, now: Instant,
    ): CloudAkSigned {
        val date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
            .withZone(ZoneOffset.UTC).format(now)
        val target = if (query.isEmpty()) path else "$path?${CloudAkCrypto.canonicalQuery(query)}"
        val bodyMethod = method in setOf("POST", "PUT", "PATCH")
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val contentSha = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(bodyBytes),
        )
        val lines = mutableListOf(
            "(request-target): ${method.lowercase()} $target",
            "host: $host",
            "date: $date",
        )
        val headerNames = mutableListOf("(request-target)", "host", "date")
        if (bodyMethod) {
            lines += "x-content-sha256: $contentSha"
            lines += "content-type: $contentType"
            lines += "content-length: ${bodyBytes.size}"
            headerNames += listOf("x-content-sha256", "content-type", "content-length")
        }
        val signingString = lines.joinToString("\n")
        val pemBody = secret.lineSequence().filterNot { it.contains("-----") }
            .joinToString("") { it.trim() }
        val signature = runCatching {
            val der = Base64.getDecoder().decode(pemBody)
            val key = java.security.KeyFactory.getInstance("RSA")
                .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(der))
            val signer = java.security.Signature.getInstance("SHA256withRSA")
            signer.initSign(key)
            signer.update(signingString.toByteArray(Charsets.UTF_8))
            Base64.getEncoder().encodeToString(signer.sign())
        }.getOrElse {
            throw CloudAkException("oci_key_parse_failed", "sign",
                "credential value must be the OCI API signing private key in PKCS#8 PEM form")
        }
        val keyId = "${c.tenancyOcid}/${c.userOcid}/${c.fingerprint}"
        val headers = mutableMapOf(
            "Authorization" to "Signature version=\"1\",keyId=\"$keyId\"," +
                "algorithm=\"rsa-sha256\",headers=\"${headerNames.joinToString(" ")}\"," +
                "signature=\"$signature\"",
            "Date" to date,
        )
        if (bodyMethod) {
            headers["X-Content-Sha256"] = contentSha
            headers["Content-Type"] = contentType
        }
        return CloudAkSigned(headers)
    }

    // 通用 HMAC 兜底：签 method/path?query/timestamp/bodyHash，
    // 头 X-Api-Key / X-Timestamp / X-Signature(hex)。
    private fun signGeneric(
        c: CloudAkConfig, secret: String, method: String, path: String,
        query: List<Pair<String, String>>, body: String, now: Instant,
    ): CloudAkSigned {
        val timestamp = now.epochSecond.toString()
        val target = if (query.isEmpty()) path else "$path?${CloudAkCrypto.canonicalQuery(query)}"
        val stringToSign = "$method\n$target\n$timestamp\n${CloudAkCrypto.sha256Hex(body)}"
        val signature = CloudAkCrypto.hex(CloudAkCrypto.hmac(secret.toByteArray(), stringToSign))
        return CloudAkSigned(
            mapOf(
                "X-Api-Key" to c.accessKeyId,
                "X-Timestamp" to timestamp,
                "X-Signature" to signature,
            ),
        )
    }
}

/** 签名共用编码与散列辅助（与 profile 逻辑分离，避免单对象函数数膨胀）。 */
internal object CloudAkCrypto {
    internal fun parseQuery(raw: String?): List<Pair<String, String>> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split("&").filter { it.isNotEmpty() }.map { part ->
            val idx = part.indexOf('=')
            if (idx < 0) CloudAkCrypto.percentDecode(part) to "" else {
                CloudAkCrypto.percentDecode(part.substring(0, idx)) to CloudAkCrypto.percentDecode(part.substring(idx + 1))
            }
        }
    }

    /**
     * Canonical query：先逐项 percent-encode，再按编码后的键、值排序。
     * 按解码原文排序对非 ASCII 键是错的（如 `é` 编码为 `%C3%A9`，
     * `%` 小于字母，应排在 `a` 之前）；重复键按编码后的值再排。
     */
    internal fun canonicalQuery(query: List<Pair<String, String>>): String =
        query.map { percentEncode(it.first) to percentEncode(it.second) }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${it.first}=${it.second}" }

    /** RFC 3986 percent-encode：空格 %20、* %2A、~ 不编码（阿里云口径与其余 profile 共用）。 */
    internal fun percentEncode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())
            .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    /**
     * Percent-decode a raw query component. `+` stays a literal plus: the raw
     * query is RFC 3986 form, not application/x-www-form-urlencoded, and
     * URLDecoder would turn `a+b` into `a b`, re-encoding as `a%20b` and
     * breaking signatures (OCI request-target) for values containing `+`.
     */
    private fun percentDecode(value: String): String {
        if ('%' !in value) return value
        val bytes = java.io.ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            val hex = if (c == '%' && i + 2 < value.length) {
                value.substring(i + 1, i + 3).toIntOrNull(16)
            } else {
                null
            }
            if (hex != null) {
                bytes.write(hex)
                i += 3
            } else {
                bytes.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    internal fun sha256Hex(value: String): String =
        CloudAkCrypto.hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

    internal fun hmac(key: ByteArray, data: String, algorithm: String = "HmacSHA256"): ByteArray {
        val mac = Mac.getInstance(algorithm)
        mac.init(SecretKeySpec(key, algorithm))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
    }

    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
