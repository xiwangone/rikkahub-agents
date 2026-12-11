package me.rerere.rikkahub.data.ai.net

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class GuardedDnsTest {

    private fun fixedDns(vararg ips: String) = Dns { _ ->
        ips.map { InetAddress.getByName(it) }
    }

    @Test
    fun `public address resolves normally`() {
        val dns = GuardedDns(fixedDns("93.184.216.34"), allowPrivate = false)

        val out = dns.lookup("example.com")

        assertEquals(1, out.size)
    }

    @Test
    fun `loopback is blocked`() {
        val dns = GuardedDns(fixedDns("127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("localhost")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `private ranges are blocked`() {
        listOf("10.0.0.5", "192.168.1.10", "172.16.0.3", "169.254.169.254").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `ipv6 loopback and link local are blocked`() {
        listOf("::1", "fe80::1", "fd00::1", "fc00::1").forEach { ip ->
            val dns = GuardedDns(fixedDns(ip), allowPrivate = false)
            try {
                dns.lookup("target.example")
                fail("expected UnknownHostException for $ip")
            } catch (e: UnknownHostException) {
                assertTrue(e.message!!.contains("blocked_private_address"))
            }
        }
    }

    @Test
    fun `a mixed answer set is rejected entirely`() {
        // If any address is unsafe the whole answer is refused, otherwise a hostile
        // resolver just adds one public address to smuggle a private one through.
        val dns = GuardedDns(fixedDns("93.184.216.34", "127.0.0.1"), allowPrivate = false)

        try {
            dns.lookup("mixed.example")
            fail("expected UnknownHostException")
        } catch (e: UnknownHostException) {
            assertTrue(e.message!!.contains("blocked_private_address"))
        }
    }

    @Test
    fun `hostIsBlockedLiteral refuses private ip literals and passes public ones`() {
        // Covers the literal-IP hosts OkHttp routes without consulting GuardedDns.
        listOf("127.0.0.1", "192.168.1.1", "169.254.169.254", "::1", "fd00::1").forEach { host ->
            assertTrue("$host should be blocked", hostIsBlockedLiteral(host))
        }
        listOf("8.8.8.8", "2001:4860:4860::8888", "example.com", "html.duckduckgo.com").forEach { host ->
            assertFalse("$host should be allowed", hostIsBlockedLiteral(host))
        }
    }

    @Test
    fun `parseIpv4Part rejects empty malformed and overflow parts`() {
        assertNull(parseIpv4Part(""))
        assertNull(parseIpv4Part("0x"))
        assertNull(parseIpv4Part("0X"))
        assertNull(parseIpv4Part("0xzz"))
        assertNull(parseIpv4Part("08"))
        assertNull(parseIpv4Part("09"))
        assertNull(parseIpv4Part("018"))
        assertNull(parseIpv4Part("abc"))
        assertNull(parseIpv4Part("12a"))
        assertNull(parseIpv4Part("-1"))
        assertNull(parseIpv4Part("+1"))
        assertNull(parseIpv4Part(" 1"))
        assertNull(parseIpv4Part("1 "))
        assertNull(parseIpv4Part("99999999999999999999"))
        assertNull(parseIpv4Part("0xfffffffffffffffff"))
    }

    @Test
    fun `parseIpv4Part reads decimal octal and hex parts`() {
        assertEquals(0L, parseIpv4Part("0"))
        assertEquals(0L, parseIpv4Part("00"))
        assertEquals(255L, parseIpv4Part("255"))
        assertEquals(127L, parseIpv4Part("0177"))
        assertEquals(127L, parseIpv4Part("0x7f"))
        assertEquals(16L, parseIpv4Part("0X10"))
    }

    @Test
    fun `parseNumericIpv4Literal rejects invalid segment counts and overflow`() {
        assertNull(parseNumericIpv4Literal(""))
        assertNull(parseNumericIpv4Literal("1.2.3.4.5"))
        assertNull(parseNumericIpv4Literal("256.0.0.1"))
        assertNull(parseNumericIpv4Literal("1.2.3.256"))
        assertNull(parseNumericIpv4Literal("1.2.65536"))
        assertNull(parseNumericIpv4Literal("1.16777216"))
        assertNull(parseNumericIpv4Literal("4294967296"))
        assertNull(parseNumericIpv4Literal("::1"))
        assertNull(parseNumericIpv4Literal("1.2.3."))
        assertNull(parseNumericIpv4Literal(".1.2.3"))
        assertNull(parseNumericIpv4Literal("example.com"))
    }

    @Test
    fun `parseNumericIpv4Literal reads inet aton forms`() {
        assertEquals("127.0.0.1", parseNumericIpv4Literal("127.0.0.1")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("127.1")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("2130706433")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("0x7f000001")?.hostAddress)
        assertEquals("127.0.0.1", parseNumericIpv4Literal("0177.0.0.1")?.hostAddress)
        assertEquals("255.255.255.255", parseNumericIpv4Literal("4294967295")?.hostAddress)
    }

    @Test
    fun `allowPrivate opt in permits private ranges`() {
        val dns = GuardedDns(fixedDns("192.168.1.10"), allowPrivate = true)

        assertEquals(1, dns.lookup("router.local").size)
    }

    @Test
    fun `parseIpv4Part rejects invalid signed hex parts`() {
        assertNull(parseIpv4Part("0x-1"))
        assertNull(parseIpv4Part("0x+1"))
        assertNull(parseNumericIpv4Literal("0x-1"))
    }
}
