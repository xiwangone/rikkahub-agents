package me.rerere.rikkahub.data.vault

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.yaml.snakeyaml.Yaml

/**
 * 文件型凭证：证书 / 私钥 / kubeconfig / 云凭证 JSON / PKCS#12 这类天生是文件的凭证。
 *
 * 存储形态（不升 Room schema）：文件字节 Base64 后加 [VALUE_PREFIX] 标记，作为值走既有
 * AES-GCM 加密列；类型为 [CredentialType.FILE]，文件名/种类/大小/证书到期时间走明文
 * 元数据（[CredentialMeta] 白名单）。这样全量导出（.vault / CSV / Bitwarden /
 * load-creds.sh）原样带走值 + 元数据即可往返，CSV/Bitwarden 不带类型列时靠值标记
 * 与元数据在导入推断时还原（见 [CredentialType.infer]）。
 *
 * 密码 / API Key 类保持值形态，不进这里。
 */
object VaultFileCredential {

    /** 值标记前缀：识别文件型值的唯一依据（类型列丢失时仍可还原）。 */
    const val VALUE_PREFIX = "vault-file:v1:"

    /** 单文件上限 1MB：密钥文件通常几 KB 到几十 KB，超限多半是选错文件。 */
    const val MAX_FILE_BYTES = 1024 * 1024

    /** 文件种类（存 meta `file_kind`，界面徽标与导出扩展名据此）。 */
    enum class Kind(val id: String) {
        CERTIFICATE("certificate"),
        CERT_CHAIN("cert-chain"),
        PRIVATE_KEY("private-key"),
        CSR("csr"),
        PUBLIC_KEY("public-key"),
        KUBECONFIG("kubeconfig"),
        CLOUD_CREDENTIALS("cloud-credentials"),
        PKCS12("pkcs12"),
    }

    /** 校验通过的文件凭证（字节原样保留，导出/注入逐字节还原）。 */
    data class ParsedFile(
        val fileName: String,
        val kind: Kind,
        val bytes: ByteArray,
        /** 证书最早到期时间（epoch ms）；非证书为 null。 */
        val notAfterMs: Long? = null,
    ) {
        val sizeBytes: Int get() = bytes.size

        /** 落库值：标记 + Base64（单行，清洗器与各导出格式都原样保留）。 */
        fun encodeValue(): String = VALUE_PREFIX + Base64.getEncoder().encodeToString(bytes)

        /** 明文元数据（非敏感：文件名/种类/大小/到期）。 */
        fun meta(): Map<String, String> = buildMap {
            put("file_name", fileName)
            put("file_kind", kind.id)
            put("file_size", sizeBytes.toString())
            notAfterMs?.let { put("file_not_after", it.toString()) }
        }

        override fun equals(other: Any?): Boolean =
            other is ParsedFile && fileName == other.fileName && kind == other.kind &&
                bytes.contentEquals(other.bytes) && notAfterMs == other.notAfterMs

        override fun hashCode(): Int =
            31 * (31 * fileName.hashCode() + kind.hashCode()) + bytes.contentHashCode()
    }

    /** 校验失败原因（界面按 code 取本地化文案，detail 只作排查）。 */
    enum class RejectCode {
        EMPTY,
        TOO_LARGE,
        UNRECOGNIZED,
        MALFORMED,
    }

    sealed interface ParseOutcome {
        data class Ok(val file: ParsedFile) : ParseOutcome
        data class Rejected(val code: RejectCode, val detail: String = "") : ParseOutcome
    }

    fun isFileValue(value: String): Boolean = value.startsWith(VALUE_PREFIX)

    /** 还原文件字节；非文件值 / Base64 损坏返回 null（调用方显式报错，不静默）。 */
    fun decodeValue(value: String): ByteArray? {
        if (!isFileValue(value)) return null
        return runCatching { Base64.getDecoder().decode(value.removePrefix(VALUE_PREFIX).trim()) }.getOrNull()
    }

    /**
     * 识别 + 校验单个文件。识别顺序：PEM 块 → PKCS#12（二进制）→ kubeconfig YAML →
     * 云凭证 JSON。校验不过明确拒绝，不存坏文件。
     */
    fun parse(fileName: String, bytes: ByteArray): ParseOutcome {
        if (bytes.isEmpty()) return ParseOutcome.Rejected(RejectCode.EMPTY)
        if (bytes.size > MAX_FILE_BYTES) {
            return ParseOutcome.Rejected(RejectCode.TOO_LARGE, "${bytes.size} > $MAX_FILE_BYTES")
        }
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\').trim()
            .ifBlank { "credential-file" }
        val text = decodeUtf8Strict(bytes)
        if (text != null) {
            // 云凭证 JSON / kubeconfig 内部嵌有 PEM 文本，必须先于 PEM 识别，
            // 否则会被误判成坏 PEM。
            parseCloudJson(safeName, bytes, text)?.let { return it }
            parseKubeconfig(safeName, bytes, text)?.let { return it }
        }
        if (text != null && text.contains("-----BEGIN ")) {
            return parsePem(safeName, bytes, text)
        }
        if (looksLikePkcs12(safeName, bytes)) {
            return parsePkcs12(safeName, bytes)
        }
        return ParseOutcome.Rejected(RejectCode.UNRECOGNIZED, safeName)
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    private val pemBlockRegex = Regex(
        """-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \1-----""",
        RegexOption.DOT_MATCHES_ALL,
    )

    private fun parsePem(fileName: String, bytes: ByteArray, text: String): ParseOutcome {
        val blocks = pemBlockRegex.findAll(text).toList()
        if (blocks.isEmpty()) return ParseOutcome.Rejected(RejectCode.MALFORMED, "pem block")
        // 每个块的 Base64 正文必须能解码（去掉空白与旧式 PEM 头行）
        val decoded = blocks.map { match ->
            val body = match.groupValues[2].lineSequence()
                .filterNot { it.contains(':') && !it.trim().matches(Regex("[A-Za-z0-9+/=]+")) }
                .joinToString("") { it.trim() }
            val der = runCatching { Base64.getDecoder().decode(body) }.getOrNull()
                ?: return ParseOutcome.Rejected(RejectCode.MALFORMED, "pem base64")
            match.groupValues[1].trim() to der
        }
        val labels = decoded.map { it.first }
        return when {
            labels.all { it == "CERTIFICATE" } -> {
                val certs = decoded.map { (_, der) ->
                    runCatching {
                        CertificateFactory.getInstance("X.509")
                            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                    }.getOrNull() ?: return ParseOutcome.Rejected(RejectCode.MALFORMED, "x509 parse")
                }
                ParseOutcome.Ok(
                    ParsedFile(
                        fileName = fileName,
                        kind = if (certs.size > 1) Kind.CERT_CHAIN else Kind.CERTIFICATE,
                        bytes = bytes,
                        notAfterMs = certs.minOf { it.notAfter.time },
                    ),
                )
            }
            labels.any { it.endsWith("PRIVATE KEY") } -> {
                // 通用 PKCS#8 私钥再验一层结构；RSA/EC/OpenSSH/加密私钥只验 PEM 结构
                // （加密私钥无口令本就解不开，结构合法即接受）。
                decoded.filter { it.first == "PRIVATE KEY" }.forEach { (_, der) ->
                    val ok = listOf("RSA", "EC", "Ed25519").any { algo ->
                        runCatching {
                            KeyFactory.getInstance(algo).generatePrivate(PKCS8EncodedKeySpec(der))
                        }.isSuccess
                    }
                    if (!ok) return ParseOutcome.Rejected(RejectCode.MALFORMED, "pkcs8 parse")
                }
                ParseOutcome.Ok(ParsedFile(fileName, Kind.PRIVATE_KEY, bytes))
            }
            labels.all { it == "CERTIFICATE REQUEST" || it == "NEW CERTIFICATE REQUEST" } ->
                ParseOutcome.Ok(ParsedFile(fileName, Kind.CSR, bytes))
            labels.all { it == "PUBLIC KEY" } ->
                ParseOutcome.Ok(ParsedFile(fileName, Kind.PUBLIC_KEY, bytes))
            // 证书 + 私钥合一文件（如 fullchain+key）：按证书链存，到期取证书部分
            labels.any { it == "CERTIFICATE" } -> {
                val certs = decoded.filter { it.first == "CERTIFICATE" }.map { (_, der) ->
                    runCatching {
                        CertificateFactory.getInstance("X.509")
                            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
                    }.getOrNull() ?: return ParseOutcome.Rejected(RejectCode.MALFORMED, "x509 parse")
                }
                ParseOutcome.Ok(
                    ParsedFile(fileName, Kind.CERT_CHAIN, bytes, certs.minOf { it.notAfter.time }),
                )
            }
            else -> ParseOutcome.Rejected(RejectCode.UNRECOGNIZED, labels.joinToString(","))
        }
    }

    private fun looksLikePkcs12(fileName: String, bytes: ByteArray): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext == "p12" || ext == "pfx") return true
        // DER SEQUENCE 起头且非文本：交给 KeyStore 验
        return bytes.size > 4 && bytes[0] == 0x30.toByte()
    }

    private fun parsePkcs12(fileName: String, bytes: ByteArray): ParseOutcome {
        // 无口令/空口令能打开即结构合法；带口令的包打开会失败——此时只验 DER
        // SEQUENCE 头部长度自洽，接受存入（口令由使用方在注入后处理）。
        val opened = runCatching {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), null)
            }
        }.isSuccess || runCatching {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), CharArray(0))
            }
        }.isSuccess
        if (opened) return ParseOutcome.Ok(ParsedFile(fileName, Kind.PKCS12, bytes))
        return if (derSequenceLengthOk(bytes)) {
            ParseOutcome.Ok(ParsedFile(fileName, Kind.PKCS12, bytes))
        } else {
            ParseOutcome.Rejected(RejectCode.MALFORMED, "pkcs12 parse")
        }
    }

    /** DER SEQUENCE 长度字段与实际字节数自洽（短/长形式都认）。 */
    internal fun derSequenceLengthOk(bytes: ByteArray): Boolean {
        if (bytes.size < 2 || bytes[0] != 0x30.toByte()) return false
        val first = bytes[1].toInt() and 0xFF
        return when {
            first < 0x80 -> first + 2 == bytes.size
            first == 0x81 && bytes.size >= 3 ->
                (bytes[2].toInt() and 0xFF) + 3 == bytes.size
            first == 0x82 && bytes.size >= 4 ->
                (((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)) + 4 == bytes.size
            first == 0x83 && bytes.size >= 5 ->
                (((bytes[2].toInt() and 0xFF) shl 16) or ((bytes[3].toInt() and 0xFF) shl 8) or
                    (bytes[4].toInt() and 0xFF)) + 5 == bytes.size
            else -> false
        }
    }

    private fun parseKubeconfig(fileName: String, bytes: ByteArray, text: String): ParseOutcome? {
        if (!text.contains("kind:") || !text.contains("Config")) return null
        val loaded = runCatching { Yaml().load<Any?>(text) }.getOrNull() as? Map<*, *>
            ?: return ParseOutcome.Rejected(RejectCode.MALFORMED, "kubeconfig yaml")
        val kind = loaded["kind"]?.toString()
        val hasSections = listOf("clusters", "users", "contexts").any { loaded[it] is List<*> }
        if (kind != "Config" || !hasSections) {
            return ParseOutcome.Rejected(RejectCode.MALFORMED, "kubeconfig structure")
        }
        return ParseOutcome.Ok(ParsedFile(fileName, Kind.KUBECONFIG, bytes))
    }

    private fun parseCloudJson(fileName: String, bytes: ByteArray, text: String): ParseOutcome? {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{")) return null
        val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
            ?: return ParseOutcome.Rejected(RejectCode.MALFORMED, "json parse")
        fun str(key: String): String? = obj[key]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        val isGcpServiceAccount = str("type") == "service_account" &&
            !str("private_key").isNullOrBlank() && !str("client_email").isNullOrBlank()
        val isAwsStyle = listOf("access_key_id", "aws_access_key_id", "AccessKeyId")
            .any { !str(it).isNullOrBlank() } &&
            listOf("secret_access_key", "aws_secret_access_key", "SecretAccessKey")
                .any { !str(it).isNullOrBlank() }
        val isAzureStyle = !str("tenantId").isNullOrBlank() &&
            (!str("clientSecret").isNullOrBlank() || !str("clientId").isNullOrBlank())
        if (!isGcpServiceAccount && !isAwsStyle && !isAzureStyle) return null
        return ParseOutcome.Ok(ParsedFile(fileName, Kind.CLOUD_CREDENTIALS, bytes))
    }
}
