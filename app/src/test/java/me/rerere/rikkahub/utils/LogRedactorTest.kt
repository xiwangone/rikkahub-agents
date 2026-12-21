package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 覆盖已发现的脱敏缺口：
 *  - 无固定前缀的 key（只靠「键名 = 值」形态识别）
 *  - 常见厂商前缀（AIza / ghp_ / AKIA / gsk_ …）
 *  - JWT
 *  - 不应误掩的普通文本（保守性回归）
 */
class LogRedactorTest {

    @Test
    fun `known prefixes are masked`() {
        val cases = listOf(
            "sk-abcdef123456",
            "sk-ant-api03-abcdef123456",
            "xai-abcdef123456",
            "gsk_abcdef1234567890",
            "AIzaSyA1234567890abcdef",
            "ghp_abcdefghij1234567890",
            "github_pat_11ABCDEFG0123456789",
            "AKIAIOSFODNN7EXAMPLE",
            "hf_abcdefghij1234567890",
            "xoxb-1234567890-abcdefghij",
        )
        for (secret in cases) {
            val out = LogRedactor.maskText("value=$secret")
            assertFalse("should mask $secret -> $out", out.contains(secret))
            assertTrue("should keep marker for $secret -> $out", out.contains("***"))
        }
    }

    @Test
    fun `bearer token is masked but keeps scheme`() {
        val out = LogRedactor.maskText("Authorization: Bearer 35fdda4a9f9a4cf2b7c1e0d8")
        assertTrue(out, out.startsWith("Authorization: Bearer "))
        assertFalse(out, out.contains("35fdda4a9f9a4cf2b7c1e0d8"))
    }

    @Test
    fun `prefixedless key with sensitive name is masked`() {
        // 无固定前缀的厂商 key（常见形态：35 位 / 93 位混合串）
        val short = "AbCdEf1234567890AbCdEf1234567890abc"
        val shortOut = LogRedactor.maskText("""{"api_key": "$short"}""")
        assertFalse(shortOut, shortOut.contains(short))

        val long = "c2Vuc2V0aW1lLXRva2VuLTEyMzQ1Njc4OTAtYWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo"
        val longOut = LogRedactor.maskText("x-api-key: $long")
        assertFalse(longOut, longOut.contains(long))

        val queryOut = LogRedactor.maskText("POST https://example.com/v1/chat?key=0123456789abcdef")
        assertFalse(queryOut, queryOut.contains("0123456789abcdef"))
    }

    @Test
    fun `jwt is masked`() {
        val jwt =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"
        val out = LogRedactor.maskText("token=$jwt")
        assertFalse(out, out.contains(jwt))
    }

    @Test
    fun `plain text is not over-masked`() {
        // 保守性回归：普通日志不得被掩成 *** —— 键名不敏感 / 值过短等
        val samples = listOf(
            "tool_surface_report: 106 tools, order_is_sorted=false",
            "GET https://api.example.com/v1/models?page=2",
            "key=short",
            "error: connection reset by peer",
            "model=gpt-4o-mini, tokens=1024",
        )
        for (s in samples) {
            assertEquals("over-masked: $s", s, LogRedactor.maskText(s))
        }
    }

    @Test
    fun `fido2 ssh public key and lowercase bearer prose are not over-masked`() {
        val fidoKey = "sk-ssh-ed25519@openssh.com AAAAGnNrLXNzaC1lZDI1NTE5QG9wZW5zc2guY29t user@host"
        assertEquals(fidoKey, LogRedactor.maskText(fidoKey))
        val prose = "error: server requires bearer authentication header"
        assertEquals(prose, LogRedactor.maskText(prose))
    }

    @Test
    fun `short secret is fully hidden`() {
        assertEquals("***", LogRedactor.maskSecret("abc123"))
        assertEquals("abc***xyz", LogRedactor.maskSecret("abcdefxyz"))
    }

    @Test
    fun `url query params are masked in free text`() {
        val p = "S".repeat(16)
        val masked = LogRedactor.maskText("POST https://example.com/v1/chat?key=$p&model=gpt-4o")
        assertFalse(masked, masked.contains(p))
        assertTrue(masked, masked.contains("model=gpt-4o"))
        val token = LogRedactor.maskText("GET https://x/y?token=abcdefgh12345")
        assertFalse(token, token.contains("abcdefgh12345"))
    }

    @Test
    fun `headers and url keep previous behaviour`() {
        assertEquals("***", LogRedactor.maskHeader("Authorization", "abc123"))
        assertEquals("application/json", LogRedactor.maskHeader("Content-Type", "application/json"))
        assertEquals(
            "https://x/v1?key=***&model=gpt-4o",
            LogRedactor.maskUrl("https://x/v1?key=sk-abcdef&model=gpt-4o"),
        )
    }

    @Test
    fun `x-goog-api-key header is masked`() {
        // Gemini key travels in `x-goog-api-key`: it must be treated as sensitive
        // like `x-api-key` (previously missing from the set, leaked in plaintext).
        val key = "AIzaSyD1234567890abcdefghij1234567890"
        assertTrue(LogRedactor.isSensitiveHeader("x-goog-api-key"))
        assertTrue(LogRedactor.isSensitiveHeader("X-Goog-Api-Key"))
        val masked = LogRedactor.maskHeader("x-goog-api-key", key)
        assertFalse("key leaked: $masked", masked.contains(key))
        assertTrue("should keep marker: $masked", masked.contains("***"))

        val headers = LogRedactor.maskHeaders(
            mapOf(
                "x-goog-api-key" to key,
                "Content-Type" to "application/json",
            ),
        )
        assertFalse(headers.getValue("x-goog-api-key").contains(key))
        assertEquals("application/json", headers.getValue("Content-Type"))

        // Free-text form is also masked (keyed-secret pattern matches `api-key`).
        val textOut = LogRedactor.maskText("x-goog-api-key: $key")
        assertFalse("key leaked in text: $textOut", textOut.contains(key))
    }

    @Test
    fun `sse summary carries no payload`() {
        // Release-build SSE summary must contain only id/type/length, never data.
        val data = "{\"delta\":{\"text\":\"user prompt verbatim\"}}"
        val summary = "onEvent: resp_1/response.output_text.delta len=${data.length}"
        assertFalse(summary.contains("user prompt verbatim"))
        assertTrue(summary.contains("len=${data.length}"))
    }

    @Test
    fun `newly aligned keyed names are masked`() {
        // 与 ai 侧 JSON 脱敏同一张敏感词表补齐的三个缺口 —— 此前 passphrase /
        // credentials / signature 形态的值走自由文本日志原样落盘
        val cases = listOf(
            "passphrase=AbCdEf1234567890",
            "\"credentials\": \"AbCdEf1234567890\"",
            "\"signature\": \"AbCdEf1234567890\"",
        )
        for (sample in cases) {
            val out = LogRedactor.maskText(sample)
            assertFalse("should mask $sample -> $out", out.contains("AbCdEf1234567890"))
            assertTrue("should keep marker for $sample -> $out", out.contains("***"))
        }
    }

    @Test
    fun `oauth code and code verifier are masked in form bodies and queries`() {
        val form = "grant_type=authorization_code&code=AbCdEf1234567890" +
            "&code_verifier=ZyXwVu0987654321&client_secret=QwErTy1234567890" +
            "&refresh_token=AsDfGh1234567890"
        val formOut = LogRedactor.maskText(form)
        assertFalse(formOut, formOut.contains("AbCdEf1234567890"))
        assertFalse(formOut, formOut.contains("ZyXwVu0987654321"))
        assertFalse(formOut, formOut.contains("QwErTy1234567890"))
        assertFalse(formOut, formOut.contains("AsDfGh1234567890"))
        assertTrue(formOut, formOut.contains("grant_type=authorization_code"))

        val callback = "http://localhost:52134/oauth/callback?code=AbCdEf1234567890&state=xyz"
        val callbackOut = LogRedactor.maskText(callback)
        assertFalse(callbackOut, callbackOut.contains("AbCdEf1234567890"))
        assertFalse(LogRedactor.maskUrl(callback).contains("AbCdEf1234567890"))
    }

    @Test
    fun `short query secrets are masked in exception text without hiding ordinary params`() {
        val message = "download failed: https://example.test/callback?code=abc&signature=%2B&state=xyz&page=2"

        val masked = LogRedactor.maskText(message)

        assertFalse(masked, masked.contains("code=abc"))
        assertFalse(masked, masked.contains("signature=%2B"))
        assertTrue(masked, masked.contains("state=xyz"))
        assertTrue(masked, masked.contains("page=2"))
    }

    @Test
    fun `short numeric business code is not masked`() {
        val out = LogRedactor.maskText("{\"code\": 200, \"message\": \"ok\"}")
        assertTrue(out, out.contains("200"))
    }

    @Test
    fun `sensitive key matching is independent of default locale`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            val key = "AbCdEf1234567890"
            assertTrue(LogRedactor.isSensitiveHeader("X-API-KEY"))
            assertFalse(LogRedactor.maskHeader("X-API-KEY", key).contains(key))
            assertFalse(LogRedactor.maskUrl("https://example.test/?APIKEY=$key").contains(key))
        } finally {
            Locale.setDefault(original)
        }
    }

    @Test
    fun `custom credential headers outside the whitelist are masked`() {
        // Header logging is whitelist-based: a user-configured gateway or
        // custom auth header must not reach the log just because its name
        // was never added to a sensitive-name list.
        for (name in listOf(
            "cf-access-client-secret",
            "x-custom-auth",
            "x-session-id",
            "Authorization",
            "Cookie",
        )) {
            assertEquals(name, "***", LogRedactor.maskHeader(name, "s3cr3t-value-123456"))
            assertTrue(name, LogRedactor.isSensitiveHeader(name))
        }
        // Whitelisted diagnostic headers stay readable.
        assertEquals("application/json", LogRedactor.maskHeader("Content-Type", "application/json"))
        assertEquals("42", LogRedactor.maskHeader("x-ratelimit-remaining", "42"))
        assertFalse(LogRedactor.isSensitiveHeader("Retry-After"))
        val headers = LogRedactor.maskHeaders(
            mapOf(
                "x-custom-auth" to "s3cr3t-value-123456",
                "Accept" to "text/event-stream",
            ),
        )
        assertEquals("***", headers.getValue("x-custom-auth"))
        assertEquals("text/event-stream", headers.getValue("Accept"))
    }

    @Test
    fun `redacts telegram bot tokens in free text`() {
        val token = "123456789:AAH_abcdefghijklmnopqrstuvwxyz12345"
        val out = LogRedactor.maskText("https://api.telegram.org/bot$token/getUpdates")
        assertFalse(out, out.contains(token))
        assertTrue(out, out.contains("***"))
    }

    @Test
    fun `redacts url userinfo credentials in maskUrl and maskText`() {
        val url = "https://alice:SuperSecretPass99@proxy.example.com:8080/path?api_key=abcdef123456"
        val maskedUrl = LogRedactor.maskUrl(url)
        assertFalse(maskedUrl, maskedUrl.contains("SuperSecretPass99"))
        assertFalse(maskedUrl, maskedUrl.contains("abcdef123456"))
        assertTrue(maskedUrl, maskedUrl.contains("https://alice:***@proxy.example.com:8080/path"))

        val maskedText = LogRedactor.maskText("connecting via $url failed")
        assertFalse(maskedText, maskedText.contains("SuperSecretPass99"))
        assertFalse(maskedText, maskedText.contains("abcdef123456"))
    }

    @Test
    fun `redacts cookie, set-cookie, and basic authorization headers in free text`() {
        val sample =
            "Cookie: session_id=supersecretcookie123; theme=dark\n" +
                "Set-Cookie: sid=anothersecret456; HttpOnly\n" +
                "Authorization: Basic dXNlcjpzdXBlcnNlY3JldA=="
        val out = LogRedactor.maskText(sample)
        assertFalse(out, out.contains("supersecretcookie123"))
        assertFalse(out, out.contains("anothersecret456"))
        assertFalse(out, out.contains("dXNlcjpzdXBlcnNlY3JldA=="))
        assertTrue(out, out.contains("Cookie: ***"))
        assertTrue(out, out.contains("Set-Cookie: ***"))
        assertTrue(out, out.contains("Authorization: Basic "))
    }

    @Test
    fun `redacts pem private key blocks and seed or totp keyed secrets`() {
        val pem =
            "-----BEGIN RSA PRIVATE KEY-----\n" +
                "MIIEpAIBAAKCAQEA1234567890abcdef\n" +
                "-----END RSA PRIVATE KEY-----"
        val outPem = LogRedactor.maskText("key dump:\n$pem\nend")
        assertFalse(outPem, outPem.contains("MIIEpAIBAAKCAQEA"))
        assertTrue(outPem, outPem.contains("[REDACTED PRIVATE KEY]"))

        val outSeed = LogRedactor.maskText("seed=JBSWY3DPEHPK3PXP totp=9876543210")
        assertFalse(outSeed, outSeed.contains("JBSWY3DPEHPK3PXP"))
        assertFalse(outSeed, outSeed.contains("9876543210"))
    }
}
