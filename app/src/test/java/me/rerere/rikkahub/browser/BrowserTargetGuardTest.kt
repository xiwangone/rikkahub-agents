package me.rerere.rikkahub.browser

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
}
