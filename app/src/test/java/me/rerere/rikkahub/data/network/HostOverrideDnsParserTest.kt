package me.rerere.rikkahub.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostOverrideDnsParserTest {

    @Test
    fun `empty blank or hostname input is rejected`() {
        assertNull(parseFixedAddress(""))
        assertNull(parseFixedAddress("   "))
        assertNull(parseFixedAddress("example.com"))
        assertNull(parseFixedAddress("localhost"))
    }

    @Test
    fun `malformed ip literals are rejected`() {
        assertNull(parseFixedAddress("1.2.3"))
        assertNull(parseFixedAddress("1.2.3.4.5"))
        assertNull(parseFixedAddress(":::g"))
        assertNull(parseFixedAddress("1:2:3:4:5:6:7:8:9"))
    }

    @Test
    fun `valid ipv4 and ipv6 literals parse`() {
        assertEquals("192.0.2.10", parseFixedAddress("192.0.2.10")?.hostAddress)
        assertEquals("192.0.2.10", parseFixedAddress(" 192.0.2.10 ")?.hostAddress)
        val ipv6 = parseFixedAddress("2001:db8::1")
        assertNotNull(ipv6)
        assertEquals(16, ipv6?.address?.size)
        assertTrue(parseFixedAddress("::1")?.isLoopbackAddress == true)
    }

    @Test
    fun `parseFixedAddress rejects invalid out of range octets`() {
        assertNull(parseFixedAddress("999.1.1.1"))
        assertNull(parseFixedAddress("1.2.3.256"))
    }
}
