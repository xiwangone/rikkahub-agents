package me.rerere.rikkahub.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Custom Bot API base URL: normalization, validation, URL assembly and token
 * redaction. Blank must keep the official endpoint; invalid values must be
 * rejected visibly, never silently fall back.
 */
class TelegramApiBaseUrlTest {

    @Test
    fun `blank resolves to the official endpoint`() {
        assertEquals("", normalizeTelegramApiBaseUrl(""))
        assertEquals("", normalizeTelegramApiBaseUrl("   "))
        assertNull(telegramApiBaseUrlError(""))
        assertEquals(TELEGRAM_OFFICIAL_API_BASE, telegramEffectiveApiBase(""))
        assertEquals(
            "https://api.telegram.org/bot123:abc/getMe".substringBefore("/getMe"),
            telegramBotApiUrl("", "123:abc"),
        )
    }

    @Test
    fun `custom https base is used and trailing slash normalized`() {
        assertEquals(
            "https://tg.example.com",
            normalizeTelegramApiBaseUrl(" https://tg.example.com/ "),
        )
        assertEquals(
            "https://tg.example.com/bot123:abc",
            telegramBotApiUrl("https://tg.example.com/", "123:abc"),
        )
        assertEquals(
            "https://tg.example.com/file/bot123:abc/photos/a.jpg",
            telegramFileApiUrl("https://tg.example.com", "123:abc", "photos/a.jpg"),
        )
        assertEquals(
            "https://tg.example.com/file/bot123:abc/photos/a.jpg",
            telegramFileApiUrl("https://tg.example.com/", "123:abc", "/photos/a.jpg"),
        )
    }

    @Test
    fun `path prefix for reverse proxy mounts is kept`() {
        assertEquals(
            "https://example.com/tg/bot123:abc",
            telegramBotApiUrl("https://example.com/tg/", "123:abc"),
        )
    }

    @Test
    fun `plain http is allowed for private and loopback hosts`() {
        assertNull(telegramApiBaseUrlError("http://10.0.2.2:18099"))
        assertNull(telegramApiBaseUrlError("http://192.168.1.10:8081"))
        assertNull(telegramApiBaseUrlError("http://127.0.0.1:8081"))
        assertNull(telegramApiBaseUrlError("http://localhost:8081"))
        assertEquals(
            "http://10.0.2.2:18099/bot123:abc",
            telegramBotApiUrl("http://10.0.2.2:18099", "123:abc"),
        )
    }

    @Test
    fun `plain http to a public host is rejected`() {
        assertEquals(
            TelegramApiBaseUrlError.CLEARTEXT_PUBLIC,
            telegramApiBaseUrlError("http://tg.example.com"),
        )
        assertEquals(
            TelegramApiBaseUrlError.CLEARTEXT_PUBLIC,
            telegramApiBaseUrlError("http://8.8.8.8:8081"),
        )
        assertNull(normalizeTelegramApiBaseUrl("http://tg.example.com"))
    }

    @Test
    fun `malformed values are rejected`() {
        val invalid = listOf(
            "tg.example.com",
            "ftp://tg.example.com",
            "https://",
            "https://tg.example.com?x=1",
            "https://tg.example.com#frag",
            "https://user:pass@tg.example.com",
            "https://tg.example.com:99999",
            "https://tg.example.com/a/../b",
            "https://tg .example.com",
        )
        for (value in invalid) {
            assertEquals(value, TelegramApiBaseUrlError.INVALID, telegramApiBaseUrlError(value))
            assertNull(value, normalizeTelegramApiBaseUrl(value))
        }
    }

    @Test
    fun `invalid stored value throws instead of falling back to official`() {
        val e = assertThrows(TelegramApiException::class.java) {
            telegramEffectiveApiBase("http://tg.example.com")
        }
        assertTrue(e.description.contains("invalid"))
        assertFalse(e.description.contains("123:abc"))
    }

    @Test
    fun `log form of the api base drops the path prefix`() {
        assertEquals(
            "https://tg.example.com:443",
            telegramApiBaseForLog("https://tg.example.com/secret-mount-key"),
        )
        assertEquals(
            "http://192.168.1.10:8081",
            telegramApiBaseForLog("http://192.168.1.10:8081/mount"),
        )
        assertEquals(
            "https://api.telegram.org:443",
            telegramApiBaseForLog(TELEGRAM_OFFICIAL_API_BASE),
        )
    }

    @Test
    fun `invalid stored value is not echoed into the error`() {
        val e = assertThrows(TelegramApiException::class.java) {
            telegramEffectiveApiBase("https://user:secretpass@tg.example.com/?key=secretquery")
        }
        assertFalse(e.description.contains("secretpass"))
        assertFalse(e.description.contains("secretquery"))
        assertFalse(e.description.contains("tg.example.com"))
    }

    @Test
    fun `token redaction removes every occurrence`() {
        val url = telegramBotApiUrl("https://tg.example.com", "123:secret")
        val redacted = redactTelegramToken("failed $url and again 123:secret", "123:secret")
        assertFalse(redacted.contains("123:secret"))
        assertTrue(redacted.contains("https://tg.example.com/bot***REDACTED***"))
        assertEquals("no token here", redactTelegramToken("no token here", "123:secret"))
        assertEquals("unchanged", redactTelegramToken("unchanged", ""))
    }
}
