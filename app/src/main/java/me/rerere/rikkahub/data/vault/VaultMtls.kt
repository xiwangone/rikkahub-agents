package me.rerere.rikkahub.data.vault

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.sec.ECPrivateKey as BcEcPrivateKey
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers

/**
 * mTLS client-certificate material, built in memory per call.
 *
 * Accepted value shapes (all inside the encrypted value column):
 * - `vault-mtls:v1:` JSON: {"format":"pem","certificate":"...","private_key":"..."}
 *   or {"format":"p12","data":"<base64>","password":"..."}
 * - a bare JSON object of the same shape (editor paste)
 * - a PEM bundle holding certificate block(s) plus one private-key block
 * - a file-credential value whose bytes are a PEM bundle or a PKCS#12 bundle
 *   (empty password only; a password-protected bundle uses the JSON form)
 *
 * Nothing is written to disk: the key store, key managers, and TLS context
 * live only for the request. Server verification keeps the platform default
 * trust manager and hostname checks; only the client identity is added.
 */
internal object VaultMtls {
    const val VALUE_PREFIX = "vault-mtls:v1:"

    data class Material(
        val sslContext: SSLContext,
        val trustManager: X509TrustManager,
        val subject: String,
        val issuer: String,
        val notAfterMs: Long,
        val format: String,
    )

    fun isMtlsValue(value: String): Boolean = value.trimStart().startsWith(VALUE_PREFIX)

    fun load(value: String, nowMs: Long = System.currentTimeMillis()): Material =
        loadInternal(value, nowMs, checkValidity = true)

    /** Certificate facts for metadata summary; expiry does not block saving. */
    fun summarize(value: String): Material? =
        runCatching { loadInternal(value, System.currentTimeMillis(), checkValidity = false) }.getOrNull()

    private fun loadInternal(value: String, nowMs: Long, checkValidity: Boolean): Material {
        val raw = value.trim()
        val jsonText = raw.removePrefix(VALUE_PREFIX).trim()
        return when {
            jsonText.startsWith("{") -> loadJson(jsonText, nowMs, checkValidity)
            VaultFileCredential.isFileValue(raw) -> loadFileBytes(raw, nowMs, checkValidity)
            raw.contains("-----BEGIN ") -> loadPemBundle(raw, nowMs, checkValidity)
            else -> throw VaultTypedException(
                "mtls-client-cert value must be a PEM bundle (certificate + private key), " +
                    "a PKCS#12 file credential, or {\"format\":\"p12\",\"data\":\"<base64>\",\"password\":\"...\"}",
            )
        }
    }

    /** PEM blocks as (label, DER bytes); malformed base64 is an explicit error. */
    internal fun pemBlocks(pem: String): List<Pair<String, ByteArray>> {
        val regex = Regex(
            """-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \1-----""",
            RegexOption.DOT_MATCHES_ALL,
        )
        return regex.findAll(pem).map { match ->
            val body = match.groupValues[2].lineSequence()
                .filterNot { it.contains(':') && !it.trim().matches(Regex("[A-Za-z0-9+/=]+")) }
                .joinToString("") { it.trim() }
            val der = runCatching { Base64.getDecoder().decode(body) }.getOrNull()
                ?: throw VaultTypedException("mtls-client-cert PEM block is not valid base64")
            match.groupValues[1].trim() to der
        }.toList()
    }

}

private fun loadJson(jsonText: String, nowMs: Long, checkValidity: Boolean): VaultMtls.Material {
    val obj = runCatching { Json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
        ?: throw VaultTypedException("mtls-client-cert JSON value is malformed")
    fun field(name: String): String? =
        (obj[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val format = field("format")?.lowercase()
    val certificate = field("certificate") ?: field("cert")
    val privateKey = field("private_key") ?: field("key")
    return when {
        format == "p12" || format == "pkcs12" || field("data") != null -> {
            val data = field("data")
                ?: throw VaultTypedException("mtls-client-cert p12 form needs a data field (base64)")
            val bytes = runCatching {
                Base64.getDecoder().decode(data.filterNot { it.isWhitespace() })
            }.getOrNull() ?: throw VaultTypedException("mtls-client-cert p12 data is not valid base64")
            loadPkcs12(bytes, field("password"), nowMs, checkValidity)
        }
        certificate != null && privateKey != null ->
            buildMaterial(parseCertificates(certificate), parsePrivateKey(privateKey), "pem", nowMs, checkValidity)
        else -> throw VaultTypedException(
            "mtls-client-cert JSON needs certificate+private_key (pem) or data+password (p12)",
        )
    }
}

private fun loadFileBytes(value: String, nowMs: Long, checkValidity: Boolean): VaultMtls.Material {
    val bytes = VaultFileCredential.decodeValue(value)
        ?: throw VaultTypedException("mtls-client-cert file value is damaged (base64 does not decode)")
    val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
    return if (text != null && text.contains("-----BEGIN ")) {
        loadPemBundle(text, nowMs, checkValidity)
    } else {
        loadPkcs12(bytes, null, nowMs, checkValidity)
    }
}

private fun loadPemBundle(pem: String, nowMs: Long, checkValidity: Boolean): VaultMtls.Material {
    val certificates = parseCertificates(pem)
    val keyBlock = VaultMtls.pemBlocks(pem).firstOrNull { it.first.endsWith("PRIVATE KEY") }
        ?: throw VaultTypedException(
            "mtls-client-cert PEM bundle has no private key block; " +
                "store the certificate and its private key together",
        )
    return buildMaterial(certificates, parsePrivateKeyBlock(keyBlock.first, keyBlock.second), "pem", nowMs, checkValidity)
}

private fun loadPkcs12(bytes: ByteArray, password: String?, nowMs: Long, checkValidity: Boolean): VaultMtls.Material {
    val keyStore = openPkcs12(bytes, password)
    val alias = keyStore.aliases().toList().firstOrNull { keyStore.isKeyEntry(it) }
        ?: throw VaultTypedException("mtls-client-cert PKCS#12 bundle holds no key entry")
    val entryPassword = (password ?: "").toCharArray()
    val key = runCatching { keyStore.getKey(alias, entryPassword) as? PrivateKey }.getOrNull()
        ?: throw VaultTypedException(
            "mtls-client-cert PKCS#12 key could not be opened; check the bundle password",
        )
    val chain = keyStore.getCertificateChain(alias)
        ?.filterIsInstance<X509Certificate>()
        .orEmpty()
    if (chain.isEmpty()) {
        throw VaultTypedException("mtls-client-cert PKCS#12 bundle holds no certificate chain")
    }
    return buildMaterial(chain, key, "p12", nowMs, checkValidity)
}

private fun openPkcs12(bytes: ByteArray, password: String?): KeyStore {
    val candidates = listOfNotNull(password, "", null).distinct()
    for (candidate in candidates) {
        val opened = runCatching {
            KeyStore.getInstance("PKCS12").apply {
                load(ByteArrayInputStream(bytes), candidate?.toCharArray())
            }
        }.getOrNull()
        if (opened != null) return opened
    }
    throw VaultTypedException(
        "mtls-client-cert PKCS#12 bundle could not be opened; " +
            "for a password-protected bundle store {\"format\":\"p12\",\"data\":\"<base64>\",\"password\":\"...\"}",
    )
}

private fun buildMaterial(
    chain: List<X509Certificate>,
    key: PrivateKey,
    format: String,
    nowMs: Long,
    checkValidity: Boolean,
): VaultMtls.Material {
    val leaf = chain.firstOrNull()
        ?: throw VaultTypedException("mtls-client-cert material has no certificate")
    if (checkValidity && nowMs < leaf.notBefore.time) {
        throw VaultTypedException(
            "client certificate is not yet valid (from ${leaf.notBefore.toInstant()}); " +
                "check the certificate or the device clock",
        )
    }
    if (checkValidity && nowMs >= leaf.notAfter.time) {
        throw VaultTypedException(
            "client certificate expired at ${leaf.notAfter.toInstant()}; renew it and update the credential",
        )
    }
    val keyStore = KeyStore.getInstance("PKCS12").apply {
        load(null, null)
        setKeyEntry("client", key, CharArray(0), chain.toTypedArray())
    }
    val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        .apply { init(keyStore, CharArray(0)) }
    val trustManager = defaultTrustManager()
    val context = SSLContext.getInstance("TLS").apply {
        init(keyManagers.keyManagers, arrayOf(trustManager), null)
    }
    return VaultMtls.Material(
        sslContext = context,
        trustManager = trustManager,
        subject = leaf.subjectX500Principal.name,
        issuer = leaf.issuerX500Principal.name,
        notAfterMs = leaf.notAfter.time,
        format = format,
    )
}

private fun defaultTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        ?: throw VaultTypedException("no platform trust manager available for mTLS")
}

private fun parseCertificates(pem: String): List<X509Certificate> {
    val blocks = VaultMtls.pemBlocks(pem).filter { it.first == "CERTIFICATE" }
    if (blocks.isEmpty()) {
        throw VaultTypedException("mtls-client-cert material has no CERTIFICATE block")
    }
    val factory = CertificateFactory.getInstance("X.509")
    return blocks.map { (_, der) ->
        runCatching {
            factory.generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        }.getOrNull() ?: throw VaultTypedException("mtls-client-cert certificate block does not parse")
    }
}

private fun parsePrivateKey(pem: String): PrivateKey {
    val block = VaultMtls.pemBlocks(pem).firstOrNull { it.first.endsWith("PRIVATE KEY") }
        ?: throw VaultTypedException("mtls-client-cert private_key has no PRIVATE KEY block")
    return parsePrivateKeyBlock(block.first, block.second)
}

/**
 * PKCS#8 directly; PKCS#1 (RSA) and SEC1 (EC) are wrapped into PKCS#8
 * with their algorithm identifiers so the platform KeyFactory can read
 * them. Encrypted key blocks are refused with a conversion hint: the
 * vault value is already encrypted at rest.
 */
private fun parsePrivateKeyBlock(label: String, der: ByteArray): PrivateKey {
    val pkcs8 = when (label) {
        "PRIVATE KEY" -> der
        "RSA PRIVATE KEY" -> PrivateKeyInfo(
            AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption, DERNull.INSTANCE),
            ASN1Primitive.fromByteArray(der),
        ).encoded
        "EC PRIVATE KEY" -> {
            val sec1 = runCatching { BcEcPrivateKey.getInstance(der) }.getOrNull()
                ?: throw VaultTypedException("mtls-client-cert EC private key does not parse")
            val curve = sec1.parametersObject
                ?: throw VaultTypedException(
                    "mtls-client-cert EC private key carries no curve parameters; convert it to PKCS#8",
                )
            PrivateKeyInfo(
                AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, curve),
                sec1,
            ).encoded
        }
        "ENCRYPTED PRIVATE KEY" -> throw VaultTypedException(
            "mtls-client-cert private key is passphrase-encrypted; convert it to an unencrypted " +
                "PKCS#8 key or a PKCS#12 bundle (the vault stores the value encrypted)",
        )
        else -> throw VaultTypedException("unsupported mtls-client-cert private key form: $label")
    }
    for (algorithm in listOf("RSA", "EC", "Ed25519", "DSA")) {
        val key = runCatching {
            KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        }.getOrNull()
        if (key != null) return key
    }
    throw VaultTypedException("mtls-client-cert private key does not parse as RSA/EC/Ed25519")
}

/** Secret parts of an mTLS value for output masking (key block, bundle password). */
internal fun mtlsSecretParts(value: String): List<String> {
    val parts = mutableListOf<String>()
    Regex(
        """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
        RegexOption.DOT_MATCHES_ALL,
    ).findAll(value).forEach { parts += it.value }
    val jsonText = value.trim().removePrefix(VaultMtls.VALUE_PREFIX).trim()
    if (jsonText.startsWith("{")) {
        val obj = runCatching { Json.parseToJsonElement(jsonText) as? JsonObject }.getOrNull()
        listOf("password", "private_key", "key").forEach { name ->
            (obj?.get(name) as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { parts += it }
        }
    }
    return parts.distinct()
}
