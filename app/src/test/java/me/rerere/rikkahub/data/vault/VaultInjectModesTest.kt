package me.rerere.rikkahub.data.vault

import me.rerere.rikkahub.data.db.entity.VaultCredentialEntity
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class VaultInjectModesTest {

    @Test
    fun `totp matches rfc6238 sha1 vector`() {
        // RFC 6238 Appendix B: seed ASCII "12345678901234567890", T=59s -> 94287082 (8 digits)
        val seed = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        assertEquals("94287082", totpCode(seed, "SHA1", 8, 30L, 59_000L))
        assertEquals("287082", totpCode(seed, "", 6, 30L, 59_000L))
    }

    @Test
    fun `totp rejects bad seed and params`() {
        assertNull(totpCode("0189", "SHA1", 6, 30L, 0L))
        assertNull(totpCode("GEZDGNBVGY3TQOJQ", "MD5", 6, 30L, 0L))
        assertNull(totpCode("GEZDGNBVGY3TQOJQ", "SHA1", 5, 30L, 0L))
        assertNull(decodeBase32(""))
    }

    @Test
    fun `totp window covers adjacent periods without negative counter`() {
        // 59s / 30s → counter 1；窗口为 0 / 1 / 2
        assertEquals(listOf(0L, 1L, 2L), totpWindowCounters(59_000L, 30L))
        // 起点 counter 0：负邻槽被过滤
        assertEquals(listOf(0L, 1L), totpWindowCounters(0L, 30L))
        val seed = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        assertEquals("94287082", totpCode(seed, "SHA1", 8, 30L, 59_000L))
    }

    @Test
    fun `http error message masks embedded query credential`() {
        val masked = safeVaultErrorMessage(
            "Failed https://api.example.com/v1?api_key=supersecretvalue123&x=1 timeout", "fallback",
        )
        assertTrue(!masked.contains("supersecretvalue123"))
        assertEquals("HTTP request failed", safeVaultErrorMessage(null, "HTTP request failed"))
    }

    @Test
    fun `refresh secret parses plain and json forms`() {
        assertEquals(OAuth2RefreshSecret("rt-1", ""), OAuth2RefreshSecret.parse("rt-1"))
        assertEquals(
            OAuth2RefreshSecret("rt-2", "cs-2"),
            OAuth2RefreshSecret.parse("""{"refresh_token":"rt-2","client_secret":"cs-2"}"""),
        )
        assertNull(OAuth2RefreshSecret.parse(""))
        assertNull(OAuth2RefreshSecret.parse("""{"client_secret":"x"}"""))
        assertEquals("rt-3", OAuth2RefreshSecret.encode(OAuth2RefreshSecret("rt-3", "")))
        assertEquals(
            OAuth2RefreshSecret("rt-4", "cs-4"),
            OAuth2RefreshSecret.parse(OAuth2RefreshSecret.encode(OAuth2RefreshSecret("rt-4", "cs-4"))),
        )
    }

    @Test
    fun `refresh request public client sends client id in form`() {
        val config = OAuth2ClientConfig("cid", "https://oauth2.googleapis.com/token", "", "")
        val request = OAuth2TokenClient.buildRefreshRequest(config, OAuth2RefreshSecret("rt-1", ""))
        assertNull(request.header("Authorization"))
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        val body = buffer.readUtf8()
        assertTrue(body.contains("grant_type=refresh_token"))
        assertTrue(body.contains("refresh_token=rt-1"))
        assertTrue(body.contains("client_id=cid"))
    }

    @Test
    fun `refresh request confidential client uses basic`() {
        val config = OAuth2ClientConfig("cid", "https://login.microsoftonline.com/common/oauth2/v2.0/token", "openid", "")
        val request = OAuth2TokenClient.buildRefreshRequest(config, OAuth2RefreshSecret("rt-1", "cs-1"))
        val expected = Base64.getEncoder().encodeToString("cid:cs-1".toByteArray(Charsets.UTF_8))
        assertEquals("Basic $expected", request.header("Authorization"))
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        assertTrue(!buffer.readUtf8().contains("cs-1"))
    }

    @Test
    fun `refresh response captures rotation`() {
        val parsed = OAuth2TokenClient.parseRefreshResponse(
            """{"access_token":"at-1","token_type":"Bearer","expires_in":3600,"refresh_token":"rt-new"}""",
            nowMs = 0L,
        )
        assertEquals("at-1", parsed?.cached?.accessToken)
        assertEquals("rt-new", parsed?.rotatedRefreshToken)
        val noRotation = OAuth2TokenClient.parseRefreshResponse(
            """{"access_token":"at-2","expires_in":60}""",
            nowMs = 0L,
        )
        assertNull(noRotation?.rotatedRefreshToken)
    }

    @Test
    fun `import preview classification`() {
        assertEquals(ImportPreviewKind.NEW, classifyImportPreview(false, false, false))
        assertEquals(ImportPreviewKind.BLANK_KEEPS_OLD, classifyImportPreview(true, true, false))
        assertEquals(ImportPreviewKind.SAME_VALUE, classifyImportPreview(true, false, true))
        assertEquals(ImportPreviewKind.DIFFERENT_VALUE, classifyImportPreview(true, false, false))
    }

    @Test
    fun `credential type inference refresh before generic token`() {
        assertEquals(CredentialType.OAUTH2_REFRESH, CredentialType.infer("GOOGLE_REFRESH_TOKEN", "x"))
        assertTrue(CredentialType.OAUTH2_REFRESH in CredentialType.KNOWN)
    }

    @Test
    fun `template main value visibility by credential type`() {
        // Dedicated postures keep the raw main value out of generic templates.
        assertFalse(templateMainValueVisible(CredentialType.MTLS, emptyMap()))
        assertFalse(templateMainValueVisible(CredentialType.OAUTH2_CC, emptyMap()))
        assertFalse(templateMainValueVisible(CredentialType.OAUTH2_REFRESH, emptyMap()))
        assertFalse(templateMainValueVisible(CredentialType.MULTI, emptyMap()))
        assertFalse(
            templateMainValueVisible(
                CredentialType.CLOUD_AK, mapOf("sign_profile" to "aws-sigv4"),
            ),
        )
        // Classic forms already send the main value to the bound destination.
        assertTrue(templateMainValueVisible(CredentialType.API_KEY, emptyMap()))
        assertTrue(templateMainValueVisible(CredentialType.BASIC_AUTH, emptyMap()))
        assertTrue(templateMainValueVisible(CredentialType.CLOUD_AK, emptyMap()))
        assertTrue(templateMainValueVisible(CredentialType.COOKIE, emptyMap()))
        assertTrue(templateMainValueVisible(CredentialType.SAML, emptyMap()))
    }

    private fun granted(
        type: String,
        value: String,
        fields: List<VaultMultiValue.Field> = emptyList(),
        meta: Map<String, String> = emptyMap(),
    ) = CredentialResolution.Granted(
        value = value,
        entry = VaultCredentialEntity(
            name = "TEST_CRED",
            type = type,
            metaJson = CredentialMeta.encode(meta),
            valueEncrypted = "",
        ),
        fields = fields,
    )

    @Test
    fun `extra header value placeholder follows template visibility`() {
        // mTLS material must not render into a header via {{value}}.
        val mtls = granted(CredentialType.MTLS, "fake-pem-bundle")
        val error = assertThrows(VaultTypedException::class.java) {
            renderExtraHeaderFields(mapOf("X-Test" to "{{value}}"), mtls, null)
        }
        assertTrue(error.message.orEmpty().contains("not available"))
        // Named extra fields still render for dedicated types.
        val withField = granted(
            CredentialType.MTLS, "fake-pem-bundle",
            fields = listOf(VaultMultiValue.Field("tenant", "t-1")),
        )
        assertEquals(
            mapOf("X-Test" to "t-1"),
            renderExtraHeaderFields(mapOf("X-Test" to "{{tenant}}"), withField, null),
        )
        // Classic api-key main value renders; a field named "value" wins over it.
        val apiKey = granted(CredentialType.API_KEY, "fake-key")
        assertEquals(
            mapOf("X-Test" to "fake-key"),
            renderExtraHeaderFields(mapOf("X-Test" to "{{value}}"), apiKey, null),
        )
        val namedValue = granted(
            CredentialType.OAUTH2_CC, "fake-client-secret",
            fields = listOf(VaultMultiValue.Field("value", "field-value")),
        )
        assertEquals(
            mapOf("X-Test" to "field-value"),
            renderExtraHeaderFields(mapOf("X-Test" to "{{value}}"), namedValue, null),
        )
    }
}
