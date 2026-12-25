package me.rerere.rikkahub.browser

import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserTargetGuardTest {

    @Test
    fun `public https url is allowed`() {
        assertEquals(
            BrowserTargetVerdict.ALLOWED,
            browserTargetVerdict("https://example.com/page?q=1", allowPrivateTargets = false),
        )
    }

    @Test
    fun `blank page is allowed exactly`() {
        assertEquals(
            BrowserTargetVerdict.ALLOWED,
            browserTargetVerdict("about:blank", allowPrivateTargets = false),
        )
        assertEquals(
            BrowserTargetVerdict.SCHEME_NOT_ALLOWED,
            browserTargetVerdict("about:config", allowPrivateTargets = false),
        )
    }

    @Test
    fun `scheme-less and host-less urls are invalid`() {
        assertEquals(
            BrowserTargetVerdict.INVALID_URL,
            browserTargetVerdict("example.com/page", allowPrivateTargets = false),
        )
        assertEquals(
            BrowserTargetVerdict.INVALID_URL,
            browserTargetVerdict("https:///page", allowPrivateTargets = false),
        )
    }

    @Test
    fun `non http schemes are refused`() {
        listOf("file:///data/data/app.db", "javascript:alert(1)", "intent://x").forEach { url ->
            assertEquals(
                url,
                BrowserTargetVerdict.SCHEME_NOT_ALLOWED,
                browserTargetVerdict(url, allowPrivateTargets = false),
            )
        }
    }

    @Test
    fun `private literals and local names are refused by default`() {
        listOf(
            "http://127.0.0.1:8080/admin",
            "http://192.168.1.1/",
            "http://10.0.0.5/",
            "http://172.16.0.3/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/",
            "http://[fd00::1]/",
            "http://localhost:3000/",
            "http://nas.local/",
            "http://2130706433/",
            "http://0x7f000001/",
            "http://0177.0.0.1/",
        ).forEach { url ->
            assertEquals(
                url,
                BrowserTargetVerdict.PRIVATE_TARGET,
                browserTargetVerdict(url, allowPrivateTargets = false),
            )
        }
    }

    @Test
    fun `private targets pass when the user enabled them`() {
        assertEquals(
            BrowserTargetVerdict.ALLOWED,
            browserTargetVerdict("http://192.168.1.1/", allowPrivateTargets = true),
        )
        assertEquals(
            BrowserTargetVerdict.ALLOWED,
            browserTargetVerdict("http://localhost:3000/", allowPrivateTargets = true),
        )
    }

    @Test
    fun `userinfo and port do not hide the host`() {
        assertEquals(
            BrowserTargetVerdict.PRIVATE_TARGET,
            browserTargetVerdict("http://example.com@127.0.0.1:8080/", allowPrivateTargets = false),
        )
        assertEquals("example.com", extractUrlHost("https://user:pass@example.com:8443/x"))
        assertEquals("::1", extractUrlHost("http://[::1]:8080/x"))
    }

    @Test
    fun `subresource check only flags private http targets`() {
        assertTrue(isPrivateBrowserTargetUrl("http://192.168.1.10/app.js"))
        assertFalse(isPrivateBrowserTargetUrl("https://example.com/app.js"))
        assertFalse(isPrivateBrowserTargetUrl("data:text/plain,hello"))
    }

    private fun cacheReturning(vararg addresses: String): BrowserDnsVerdictCache =
        BrowserDnsVerdictCache(
            resolver = { addresses.map { InetAddress.getByName(it) } },
        )

    @Test
    fun `hostname resolving to a private address is blocked`() {
        assertTrue(cacheReturning("192.168.1.10").resolvesToPrivate("evil.example.com"))
        assertTrue(cacheReturning("127.0.0.1").resolvesToPrivate("evil.example.com"))
        assertTrue(cacheReturning("169.254.169.254").resolvesToPrivate("evil.example.com"))
        assertTrue(cacheReturning("fd00::1").resolvesToPrivate("evil.example.com"))
    }

    @Test
    fun `mixed answer set is blocked as a whole`() {
        assertTrue(
            cacheReturning("93.184.216.34", "10.0.0.5").resolvesToPrivate("evil.example.com"),
        )
    }

    @Test
    fun `public and fake-ip answers are allowed`() {
        assertFalse(cacheReturning("93.184.216.34").resolvesToPrivate("example.com"))
        // TUN fake-ip setups resolve public names into 198.18.0.0/15.
        assertFalse(cacheReturning("198.18.0.7").resolvesToPrivate("example.com"))
    }

    @Test
    fun `literals and local names are not resolved by the dns layer`() {
        var calls = 0
        val cache = BrowserDnsVerdictCache(
            resolver = {
                calls++
                listOf(InetAddress.getByName("127.0.0.1"))
            },
        )
        assertFalse(cache.resolvesToPrivate("93.184.216.34"))
        assertFalse(cache.resolvesToPrivate("192.168.1.1"))
        assertFalse(cache.resolvesToPrivate("localhost"))
        assertFalse(cache.resolvesToPrivate("nas.local"))
        assertEquals(0, calls)
    }

    @Test
    fun `resolution failure is not treated as private`() {
        val cache = BrowserDnsVerdictCache(
            resolver = { throw UnknownHostException(it) },
        )
        assertFalse(cache.resolvesToPrivate("missing.example.com"))
    }

    @Test
    fun `verdicts are cached within their ttl and refreshed after`() {
        var now = 0L
        var calls = 0
        val cache = BrowserDnsVerdictCache(
            resolver = {
                calls++
                listOf(InetAddress.getByName(if (calls == 1) "93.184.216.34" else "10.0.0.5"))
            },
            clockMs = { now },
            allowedTtlMs = 1_000L,
        )
        assertFalse(cache.resolvesToPrivate("flip.example.com"))
        now = 500L
        assertFalse(cache.resolvesToPrivate("flip.example.com"))
        assertEquals(1, calls)
        now = 1_500L
        assertTrue(cache.resolvesToPrivate("flip.example.com"))
        assertEquals(2, calls)
    }

    @Test
    fun `url level resolution check only applies to http hosts`() {
        val cache = cacheReturning("192.168.1.10")
        assertTrue(browserUrlResolvesToPrivate("https://evil.example.com/x", cache))
        assertFalse(browserUrlResolvesToPrivate("data:text/plain,hello", cache))
        assertFalse(browserUrlResolvesToPrivate("file:///etc/hosts", cache))
    }
}
