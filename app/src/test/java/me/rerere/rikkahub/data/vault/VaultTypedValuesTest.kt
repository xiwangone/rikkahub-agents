package me.rerere.rikkahub.data.vault

import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Typed credential forms: multi-field templates, mTLS material, SSH
 * certificate pairing, cookie normalization, SAML assertion injection, and
 * legacy type-name fallback. Fixtures are generated or public material only.
 */
class VaultTypedValuesTest {

    private val multiValue = VaultMultiField.encodeFields(
        mapOf(
            "customernumber" to "12345",
            "apikey" to "key-abcdef",
            "apipassword" to "pw-secret-1",
        ),
    )

    @Test
    fun multiTemplateRendersBodyAndMergesCallerParams() {
        val meta = mapOf(
            "body_template" to "{\"action\":\"{{action}}\",\"param\":{\"customernumber\":\"{{customernumber}}\"," +
                "\"apikey\":\"{{apikey}}\",\"apipassword\":\"{{apipassword}}\"}}",
        )
        val injection = VaultMultiField.buildInjection(
            meta,
            multiValue,
            "{\"action\":\"infoDomain\",\"param\":{\"domainname\":\"example.de\"}}",
        )
        val body = Json.parseToJsonElement(injection.bodyOverride.orEmpty()).jsonObject
        assertEquals("infoDomain", body["action"]?.jsonPrimitive?.content)
        val param = body["param"]?.jsonObject ?: error("param missing")
        assertEquals("example.de", param["domainname"]?.jsonPrimitive?.content)
        assertEquals("12345", param["customernumber"]?.jsonPrimitive?.content)
        assertEquals("key-abcdef", param["apikey"]?.jsonPrimitive?.content)
        assertEquals("pw-secret-1", param["apipassword"]?.jsonPrimitive?.content)
    }

    @Test
    fun multiTemplateCallerCannotShadowCredentialField() {
        val meta = mapOf("body_template" to "{\"apikey\":\"{{apikey}}\"}")
        val injection = VaultMultiField.buildInjection(meta, multiValue, "{\"apikey\":\"caller-value\"}")
        assertTrue(injection.bodyOverride.orEmpty().contains("key-abcdef"))
        assertFalse(injection.bodyOverride.orEmpty().contains("caller-value"))
    }

    @Test
    fun multiMissingFieldListsNamesOnly() {
        val meta = mapOf(
            "body_template" to "{\"a\":\"{{apikey}}\",\"b\":\"{{missing_field}}\"}",
        )
        val e = assertThrows(VaultTypedException::class.java) {
            VaultMultiField.buildInjection(meta, multiValue, "")
        }
        assertTrue(e.message.orEmpty().contains("missing_field"))
        assertFalse(e.message.orEmpty().contains("key-abcdef"))
    }

    @Test
    fun multiHeaderTemplateAndPlaceholderBody() {
        val headerMeta = mapOf(
            "header" to "X-Auth",
            "header_template" to "{{customernumber}}:{{apikey}}",
        )
        val headerInjection = VaultMultiField.buildInjection(headerMeta, multiValue, "")
        assertEquals("12345:key-abcdef", headerInjection.headers["X-Auth"])
        val bodyInjection = VaultMultiField.buildInjection(
            emptyMap(),
            multiValue,
            "{\"apipassword\":\"{{apipassword}}\"}",
        )
        assertTrue(bodyInjection.bodyOverride.orEmpty().contains("pw-secret-1"))
    }

    @Test
    fun multiBareJsonValueAndSummary() {
        val fields = VaultMultiField.parseFields("{\"apikey\":\"k\",\"customernumber\":\"9\"}")
        assertEquals("k", fields["apikey"])
        val summary = typedSummaryMeta(CredentialType.MULTI, multiValue, "")
        assertEquals("customernumber,apikey,apipassword", summary["field_names"])
        assertThrows(VaultTypedException::class.java) {
            VaultMultiField.parseFields("{\"nested\":{\"a\":\"b\"}}")
        }
    }

    @Test
    fun mtlsPemBundleLoadsInMemory() {
        val generated = VaultKeyGenerator.generate(VaultKeyType.X509_CERT, uid = "CN=client-test")
        val bundle = generated.publicText + "\n" + generated.privateText
        val material = VaultMtls.load(bundle)
        assertEquals("pem", material.format)
        assertTrue(material.subject.contains("client-test"))
        assertTrue(material.notAfterMs > System.currentTimeMillis())
        val summary = typedSummaryMeta(CredentialType.MTLS, bundle, "")
        assertEquals("pem", summary["mtls_format"])
        assertTrue(summary["cert_subject"].orEmpty().contains("client-test"))
        assertEquals(material.notAfterMs.toString(), summary["expires_at"])
        assertEquals("expires_ok", VaultFinalHelpers.expiryStatus(summary, System.currentTimeMillis()))
    }

    @Test
    fun mtlsPkcs12JsonLoadsAndWrongPasswordFails() {
        val generated = VaultKeyGenerator.generate(VaultKeyType.X509_CERT, uid = "CN=p12-test")
        val material = VaultMtls.load(generated.publicText + "\n" + generated.privateText)
        assertEquals("pem", material.format)
        val p12Bytes = buildPkcs12(generated, "bundle-pass")
        val encoded = Base64.getEncoder().encodeToString(p12Bytes)
        val loaded = VaultMtls.load(
            "{\"format\":\"p12\",\"data\":\"$encoded\",\"password\":\"bundle-pass\"}",
        )
        assertEquals("p12", loaded.format)
        assertTrue(loaded.subject.contains("p12-test"))
        val e = assertThrows(VaultTypedException::class.java) {
            VaultMtls.load("{\"format\":\"p12\",\"data\":\"$encoded\",\"password\":\"wrong\"}")
        }
        assertTrue(e.message.orEmpty().contains("PKCS#12"))
        assertFalse(e.message.orEmpty().contains("bundle-pass"))
    }

    private fun buildPkcs12(
        generated: VaultKeyGenerator.GeneratedKey,
        password: String,
    ): ByteArray {
        // Rebuild a key store from the generated PEM pair through the same
        // in-memory path, then export it as a password-protected bundle.
        val bundle = generated.publicText + "\n" + generated.privateText
        val blocks = VaultMtls.pemBlocks(bundle)
        val certDer = blocks.first { it.first == "CERTIFICATE" }.second
        val keyDer = blocks.first { it.first.endsWith("PRIVATE KEY") }.second
        val certificate = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(java.io.ByteArrayInputStream(certDer))
        val key = listOf("RSA", "EC", "Ed25519").firstNotNullOf { algorithm ->
            runCatching {
                java.security.KeyFactory.getInstance(algorithm)
                    .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(keyDer))
            }.getOrNull()
        }
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("client", key, password.toCharArray(), arrayOf(certificate))
        }
        return ByteArrayOutputStream().also { out ->
            keyStore.store(out, password.toCharArray())
        }.toByteArray()
    }

    @Test
    fun sshCertificatePairingShapesAndSummary() {
        val privateKey = "-----BEGIN " + "OPENSSH PRIVATE KEY" + "-----\nZm9v\n" +
            "-----END " + "OPENSSH PRIVATE KEY" + "-----"
        val encoded = VaultSshCertValue.encode(privateKey, VALID_CERT)
        val pairing = VaultSshCertValue.parse(encoded, "")
        assertEquals(privateKey, pairing.privateKey)
        assertEquals(VALID_CERT, pairing.certificate)
        val legacy = VaultSshCertValue.parse(privateKey, VALID_CERT)
        assertEquals(VALID_CERT, legacy.certificate)
        val summary = typedSummaryMeta(CredentialType.SSH_CERT, encoded, "")
        assertEquals("testuser", summary["ssh_cert_principals"])
        assertEquals("test-user", summary["ssh_cert_key_id"])
        assertTrue(summary["ssh_cert_not_after"].orEmpty().startsWith("2036-"))
        assertThrows(VaultTypedException::class.java) {
            VaultSshCertValue.parse(privateKey, "ssh-ed25519 AAAA plain")
        }
    }

    @Test
    fun cookieNormalizationAndNames() {
        assertEquals(
            "session=abc123; theme=dark",
            VaultCookieValue.normalize("Cookie: session=abc123; theme=dark"),
        )
        assertEquals(listOf("session", "theme"), VaultCookieValue.cookieNames("session=abc123; theme=dark"))
        assertThrows(VaultTypedException::class.java) { VaultCookieValue.normalize("not-a-pair") }
        assertThrows(VaultTypedException::class.java) {
            VaultCookieValue.normalize("session=abc\r\nX-Injected: 1")
        }
        val summary = typedSummaryMeta(CredentialType.COOKIE, "session=abc123; theme=dark", "")
        assertEquals("session,theme", summary["cookie_names"])
    }

    @Test
    fun samlAssertionInfoAndFormBody() {
        val xml = "<saml:Assertion xmlns:saml=\"urn:oasis:names:tc:SAML:2.0:assertion\">" +
            "<saml:Issuer>https://idp.example</saml:Issuer>" +
            "<saml:Subject><saml:NameID>user@example</saml:NameID></saml:Subject>" +
            "<saml:Conditions NotOnOrAfter=\"2999-01-01T00:00:00Z\">" +
            "<saml:AudienceRestriction><saml:Audience>https://sp.example</saml:Audience>" +
            "</saml:AudienceRestriction></saml:Conditions></saml:Assertion>"
        val info = VaultSamlValue.parseInfo(xml)
        assertEquals("https://sp.example", info.audience)
        assertEquals("user@example", info.nameId)
        assertEquals("https://idp.example", info.issuer)
        val body = VaultSamlValue.buildBody(
            mapOf("relay_state" to "/home"),
            xml,
            "",
            System.currentTimeMillis(),
        )
        assertTrue(body.startsWith("SAMLResponse="))
        assertTrue(body.contains("&RelayState=%2Fhome"))
        val summary = typedSummaryMeta(CredentialType.SAML, xml, "")
        assertEquals("https://sp.example", summary["saml_audience"])
    }

    @Test
    fun samlExpiredAssertionFailsExplicitly() {
        val xml = "<Assertion><Conditions NotOnOrAfter=\"2000-01-01T00:00:00Z\"/></Assertion>"
        val e = assertThrows(VaultTypedException::class.java) {
            VaultSamlValue.buildBody(emptyMap(), xml, "", System.currentTimeMillis())
        }
        assertTrue(e.message.orEmpty().contains("expired"))
    }

    @Test
    fun legacyTypeNamesNormalizeAndUnknownFallsBack() {
        assertEquals(CredentialType.MULTI, CredentialType.normalize("multi_value"))
        assertEquals(CredentialType.MTLS, CredentialType.normalize("MTLS"))
        assertEquals(CredentialType.SSH_CERT, CredentialType.normalize("ssh-cert"))
        assertEquals(CredentialType.COOKIE, CredentialType.normalize("session-cookie"))
        assertEquals(CredentialType.SAML, CredentialType.normalize("saml"))
        assertTrue(CredentialType.isValid("client-cert"))
        assertFalse(CredentialType.isValid("not-a-type"))
        assertEquals("not-a-type", CredentialType.normalize("not-a-type"))
        assertEquals("use=unknown-type", vaultUsageHint("not-a-type", emptyMap()))
        assertEquals(
            CredentialType.MULTI,
            resolveType("multi-value", "", "SVC", "x", ""),
        )
        assertEquals(
            "legacy-unknown",
            resolveType("", "legacy-unknown", "SVC", "x", ""),
        )
    }

    @Test
    fun inferTypedValuesFromStructure() {
        assertEquals(CredentialType.MULTI, CredentialType.infer("SVC", multiValue))
        assertEquals(
            CredentialType.SSH_CERT,
            CredentialType.infer("HOST", "-----BEGIN " + "OPENSSH PRIVATE KEY" + "-----", VALID_CERT),
        )
        assertEquals(CredentialType.COOKIE, CredentialType.infer("SITE_COOKIE", "session=abc"))
        assertEquals(
            CredentialType.SAML,
            CredentialType.infer("IDP", "<Assertion>...</Assertion>"),
        )
        val generated = VaultKeyGenerator.generate(VaultKeyType.X509_CERT, uid = "CN=infer-test")
        assertEquals(
            CredentialType.MTLS,
            CredentialType.infer("CLIENT", generated.publicText + "\n" + generated.privateText),
        )
    }

    @Test
    fun typedSecretPartsCoverFieldValues() {
        assertTrue(typedSecretParts(CredentialType.MULTI, multiValue).contains("pw-secret-1"))
        assertTrue(
            typedSecretParts(CredentialType.COOKIE, "session=abc123456").contains("abc123456"),
        )
        assertTrue(
            vaultUsageHint(
                CredentialType.MULTI,
                mapOf("field_names" to "apikey,apipassword", "body_template" to "{}"),
            ).contains("fields=apikey,apipassword"),
        )
        assertTrue(
            vaultUsageHint(
                CredentialType.COOKIE,
                mapOf("expires_at" to "1000", "cookie_names" to "session"),
            ).contains("cookie_expired=yes"),
        )
    }

    @Test
    fun parseExpiryMsBoundaries() {
        assertEquals(123456789L, parseExpiryMs("123456789"))
        assertEquals(
            java.time.Instant.parse("2030-01-01T00:00:00Z").toEpochMilli(),
            parseExpiryMs("2030-01-01T00:00:00Z"),
        )
        assertNull(parseExpiryMs(null))
        assertNull(parseExpiryMs(""))
        assertNull(parseExpiryMs("not-a-date"))
        assertNull(parseExpiryMs("2030-13-40"))
    }

    private companion object {
        // Public test certificate fixture (same material as the SSH auth tests).
        const val VALID_CERT =
            "ssh-ed25519-cert-v01@openssh.com AAAAIHNzaC1lZDI1NTE5LWNlcnQtdjAxQG9wZW5zc2guY29tAAAAIBiHkwJ7QJutc8srmUpxYw7h7nKmIV4dKyZXnPBuv2P3AAAAIGDJ/oYJJ9nJCtVVzqQJWrAOYp+PgVq9qFKEDiiWgp1TAAAAAAAAAAoAAAABAAAACXRlc3QtdXNlcgAAAAwAAAAIdGVzdHVzZXIAAAAAav3SogAAAAB9vKfOAAAAAAAAAIIAAAAVcGVybWl0LVgxMS1mb3J3YXJkaW5nAAAAAAAAABdwZXJtaXQtYWdlbnQtZm9yd2FyZGluZwAAAAAAAAAWcGVybWl0LXBvcnQtZm9yd2FyZGluZwAAAAAAAAAKcGVybWl0LXB0eQAAAAAAAAAOcGVybWl0LXVzZXItcmMAAAAAAAAAAAAAADMAAAALc3NoLWVkMjU1MTkAAAAgLpUdeJAoImP11yYNxXKXJqu4nS9//5URzxHdouDDmyMAAABTAAAAC3NzaC1lZDI1NTE5AAAAQAmoL9+WhUgTpWHifoXdMqzcgsyoBQ/0RjZdsuBwffB9oWhE/I99Zesan30KpmyJRDC8QHBtIe7FFk/jmQZEcgQ= test-user"
    }
}
