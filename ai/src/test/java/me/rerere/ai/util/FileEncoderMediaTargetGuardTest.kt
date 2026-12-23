package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.URL

/** Model/provider-supplied media URLs must not reach private or loopback targets. */
class FileEncoderMediaTargetGuardTest {

    @Test
    fun `private and loopback addresses are blocked targets`() {
        // RFC1918 / link-local / CGNAT 保留网段，仅作内网判定测试数据
        val reservedHosts = listOf(
            "127.0.0.1", // public-surface-ok
            "10.0.0.5", // public-surface-ok
            "192.168.1.1", // public-surface-ok
            "172.16.0.9", // public-surface-ok
            "169.254.169.254", // public-surface-ok
            "100.127.255.254",
        )
        for (host in reservedHosts) {
            assertTrue(host, InetAddress.getByName(host).isBlockedMediaTarget())
        }
        assertTrue(InetAddress.getByName("::1").isBlockedMediaTarget())
        assertTrue(InetAddress.getByName("fd00::1").isBlockedMediaTarget())
    }

    @Test
    fun `public addresses are not blocked targets`() {
        assertFalse(InetAddress.getByName("8.8.8.8").isBlockedMediaTarget())
        assertFalse(InetAddress.getByName("1.1.1.1").isBlockedMediaTarget())
    }

    @Test
    fun `numeric ipv4 literal forms parse to the same address`() {
        assertEquals("127.0.0.1", parseNumericIpv4Literal("2130706433")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("127.1")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("0x7f000001")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("0177.0.0.1")?.hostAddress)
        assertNull(parseNumericIpv4Literal("example.com"))
    }

    @Test
    fun `literal private media urls are refused before dialing`() {
        for (url in listOf(
            "http://127.0.0.1:8080/x.png",
            "http://2130706433/x.png",
            "http://192.168.1.1/x.png",
            "http://[::1]/x.png",
            "http://999.999.999.999/x.png",
        )) {
            assertThrows(url, IllegalArgumentException::class.java) {
                checkMediaUrlTarget(URL(url))
            }
        }
    }

    @Test
    fun `literal public media urls pass the target check`() {
        checkMediaUrlTarget(URL("https://8.8.8.8/x.png"))
    }

    @Test
    fun `https media redirect downgrading to http is refused`() {
        assertThrows(me.rerere.common.http.CleartextDeniedException::class.java) {
            resolveMediaRedirect(URL("https://cdn.example.com/x.png"), "http://cdn.example.com/x.png")
        }
        assertEquals(
            "https://cdn2.example.com/x.png",
            resolveMediaRedirect(URL("https://cdn.example.com/x.png"), "https://cdn2.example.com/x.png")
                .toString(),
        )
    }

    @Test
    fun `non http schemes are refused`() {
        assertThrows(IllegalArgumentException::class.java) {
            checkMediaUrlTarget(URL("file:///etc/passwd"))
        }
    }
}
