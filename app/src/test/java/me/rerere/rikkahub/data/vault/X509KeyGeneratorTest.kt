package me.rerere.rikkahub.data.vault

import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.Extensions
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class X509KeyGeneratorTest {

    @Test
    fun `self-signed certificate verifies with its own key and stays self-issued`() {
        val key = X509KeyGenerator.generate(
            X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE,
            "CN=test.local, O=Test",
        )
        val certificate = readCertificate(key.publicText)

        assertEquals(certificate.subjectX500Principal, certificate.issuerX500Principal)
        // 真正的有效性检查：用证书自身公钥验签
        certificate.verify(certificate.publicKey)
        assertTrue(certificate.subjectX500Principal.name.contains("CN=test.local"))
    }

    @Test
    fun `certificate validity is about one year`() {
        val key = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "CN=validity")
        val certificate = readCertificate(key.publicText)
        val days = (certificate.notAfter.time - certificate.notBefore.time) / 86_400_000L

        assertTrue("validity days=$days", days in 364..366)
        // notBefore 需要容忍客户端时钟偏差（不晚于当前时间）
        assertTrue(certificate.notBefore.time <= System.currentTimeMillis())
    }

    @Test
    fun `bare name is treated as the CN and blank falls back to the default`() {
        val bare = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "myhost")
        assertTrue(readCertificate(bare.publicText).subjectX500Principal.name.contains("CN=myhost"))

        val blank = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE, "   ")
        assertTrue(
            readCertificate(blank.publicText).subjectX500Principal.name.contains("CN=Yao"),
        )
    }

    @Test
    fun `csr parses back with its subject and a verifiable signature`() {
        val key = X509KeyGenerator.generate(X509KeyGenerator.Kind.CSR, "CN=csr.example.com")
        val csr = PKCS10CertificationRequest(pemToDer(key.publicText))

        assertEquals("CN=csr.example.com", csr.subject.toString())
        // 用 CSR 内嵌公钥验证其自签名
        val verifier = JcaContentVerifierProviderBuilder().build(csr.subjectPublicKeyInfo)
        assertTrue(csr.isSignatureValid(verifier))
    }

    @Test
    fun `certificate and csr include requested dns and ip subject alternative names`() {
        val sans = "DNS:api.example.com,\n*.example.net, IP:192.0.2.10, IP:2001:db8::1"
        val certificateKey = X509KeyGenerator.generate(
            X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE,
            "CN=mtls.example.com",
            sans,
        )
        val certificateNames = readCertificate(certificateKey.publicText)
            .subjectAlternativeNames.orEmpty()
            .mapNotNull { entry ->
                val type = entry.firstOrNull() as? Int ?: return@mapNotNull null
                type to entry.getOrNull(1).toString()
            }
        assertEquals(4, certificateNames.size)
        assertTrue(certificateNames.contains(GeneralName.dNSName to "api.example.com"))
        assertTrue(certificateNames.contains(GeneralName.dNSName to "*.example.net"))
        assertTrue(certificateNames.contains(GeneralName.iPAddress to "192.0.2.10"))

        val csrKey = X509KeyGenerator.generate(X509KeyGenerator.Kind.CSR, "CN=mtls.example.com", sans)
        val csr = PKCS10CertificationRequest(pemToDer(csrKey.publicText))
        val requestAttribute = csr.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest).single()
        val requestedExtensions = Extensions.getInstance(requestAttribute.attrValues.getObjectAt(0))
        val sanExtension = requestedExtensions.getExtension(Extension.subjectAlternativeName)
            ?: error("subjectAltName extension missing")
        val csrNames = GeneralNames.getInstance(sanExtension.parsedValue).names

        assertEquals(4, csrNames.size)
        assertTrue(csrNames.any { it.tagNo == GeneralName.dNSName && it.name.toString() == "api.example.com" })
        assertTrue(csrNames.any { it.tagNo == GeneralName.dNSName && it.name.toString() == "*.example.net" })
        val expectedIpv4 = InetAddress.getByName("192.0.2.10").address
        val expectedIpv6 = InetAddress.getByName("2001:db8::1").address
        val requestedIps = csrNames.filter { it.tagNo == GeneralName.iPAddress }
            .map { (it.name as ASN1OctetString).octets }
        assertTrue(requestedIps.any { it.contentEquals(expectedIpv4) })
        assertTrue(requestedIps.any { it.contentEquals(expectedIpv6) })
    }

    @Test
    fun `invalid dns and ip subject alternative names are rejected`() {
        listOf("DNS:bad*.example", "IP:256.0.2.1", "IP:fe80::1%eth0").forEach { san ->
            assertThrows(X509KeyGenerator.InvalidSubjectAlternativeNameException::class.java) {
                X509KeyGenerator.generate(
                    X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE,
                    subjectAlternativeNames = san,
                )
            }
        }
    }

    @Test
    fun `both kinds emit pem blocks with the expected labels`() {
        val certificate = X509KeyGenerator.generate(X509KeyGenerator.Kind.SELF_SIGNED_CERTIFICATE)
        assertTrue(certificate.publicText.startsWith("-----BEGIN CERTIFICATE-----"))
        assertTrue(certificate.publicText.trimEnd().endsWith("-----END CERTIFICATE-----"))
        assertTrue(certificate.privateKeyPem.startsWith("-----BEGIN PRIVATE KEY-----"))

        val csr = X509KeyGenerator.generate(X509KeyGenerator.Kind.CSR)
        assertTrue(csr.publicText.startsWith("-----BEGIN CERTIFICATE REQUEST-----"))
        assertTrue(csr.publicText.trimEnd().endsWith("-----END CERTIFICATE REQUEST-----"))
        assertTrue(csr.privateKeyPem.startsWith("-----BEGIN PRIVATE KEY-----"))
    }

    @Test
    fun `each call produces fresh material`() {
        val first = X509KeyGenerator.generate(X509KeyGenerator.Kind.CSR)
        val second = X509KeyGenerator.generate(X509KeyGenerator.Kind.CSR)
        assertTrue(first.publicText != second.publicText)
        assertTrue(first.privateKeyPem != second.privateKeyPem)
    }

    private fun readCertificate(pem: String): X509Certificate =
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(pem.toByteArray())) as X509Certificate

    private fun pemToDer(pem: String): ByteArray =
        Base64.getMimeDecoder().decode(
            pem.lineSequence().filter { !it.startsWith("-----") }.joinToString(""),
        )
}
