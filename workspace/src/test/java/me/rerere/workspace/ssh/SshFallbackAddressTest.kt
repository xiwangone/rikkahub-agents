package me.rerere.workspace.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 备用地址的纯逻辑回归（不连网）：
 * - 单行解析：`host` / `host:port` / `[ipv6]` / `[ipv6]:port` / 裸 IPv6；
 * - 归一化：去空白、去重、上限 5；
 * - JSON 编解码往返与历史纯字符串数组兼容；
 * - 拨号候选顺序：主地址在先、备用按序、与主地址重复的行去掉。
 */
class SshFallbackAddressTest {

    @Test
    fun `parse plain host and host-port`() {
        assertEquals(SshFallbackAddress("10.0.0.2", null), parseFallbackAddressText("10.0.0.2"))
        assertEquals(SshFallbackAddress("example.com", 2222), parseFallbackAddressText("example.com:2222"))
        assertEquals(SshFallbackAddress("example.com", 2222), parseFallbackAddressText("  example.com:2222  "))
    }

    @Test
    fun `parse ipv6 forms`() {
        assertEquals(
            SshFallbackAddress("2606:6680:5:1::265c:b7cb", null),
            parseFallbackAddressText("2606:6680:5:1::265c:b7cb"),
        )
        assertEquals(
            SshFallbackAddress("2606:6680:5:1::265c:b7cb", null),
            parseFallbackAddressText("[2606:6680:5:1::265c:b7cb]"),
        )
        assertEquals(
            SshFallbackAddress("2606:6680:5:1::265c:b7cb", 2222),
            parseFallbackAddressText("[2606:6680:5:1::265c:b7cb]:2222"),
        )
    }

    @Test
    fun `parse rejects bad input`() {
        assertNull(parseFallbackAddressText(""))
        assertNull(parseFallbackAddressText("   "))
        assertNull(parseFallbackAddressText("example.com:0"))
        assertNull(parseFallbackAddressText("example.com:65536"))
        assertNull(parseFallbackAddressText("example.com:notaport"))
        assertNull(parseFallbackAddressText("[2606::1"))
        assertNull(parseFallbackAddressText(":22"))
        // 主机名里的空格与非法字符直接拒（不能等拨号时才失败，UI 行内标红靠它）。
        assertNull(parseFallbackAddressText("not an address"))
        assertNull(parseFallbackAddressText("exa mple.com"))
        assertNull(parseFallbackAddressText("[not an address]"))
        assertNull(parseFallbackAddressText("1:2:3:4:5:6:7:8:9"))
        assertNull(parseFallbackAddressText("2606:::1"))
    }

    @Test
    fun `parse accepts valid hostnames and ipv6 literals`() {
        assertEquals(SshFallbackAddress("host_name-1.example.com", null), parseFallbackAddressText("host_name-1.example.com"))
        assertEquals(SshFallbackAddress("::", null), parseFallbackAddressText("::"))
        assertEquals(SshFallbackAddress("1:2:3:4:5:6:7:8", null), parseFallbackAddressText("1:2:3:4:5:6:7:8"))
        assertEquals(SshFallbackAddress("10.0.0.1", null), parseFallbackAddressText("[10.0.0.1]"))
    }

    @Test
    fun `parse rejects invalid IPv4 octets including embedded IPv4 in IPv6`() {
        assertEquals(null, parseFallbackAddressText("999.999.999.999"))
        assertEquals(null, parseFallbackAddressText("256.0.0.1"))
        assertEquals(null, parseFallbackAddressText("192.0.2.1::"))
        assertEquals(null, parseFallbackAddressText("2001:db8::192.0.2.999"))
        assertEquals(null, parseFallbackAddressText("1:2:3:4:5:6::192.0.2.1"))
        assertEquals(SshFallbackAddress("192.0.2.1", null), parseFallbackAddressText("192.0.2.1"))
        assertEquals(
            SshFallbackAddress("1:2:3:4:5::192.0.2.1", null),
            parseFallbackAddressText("1:2:3:4:5::192.0.2.1"),
        )
        assertEquals(
            SshFallbackAddress("::ffff:192.0.2.1", null),
            parseFallbackAddressText("::ffff:192.0.2.1"),
        )
    }

    @Test
    fun `parse fallback address lines reject any nonblank invalid row`() {
        assertEquals(
            listOf(SshFallbackAddress("192.0.2.1"), SshFallbackAddress("host.example", 2222)),
            parseFallbackAddressLines(listOf("192.0.2.1", "", "host.example:2222")),
        )
        assertEquals(null, parseFallbackAddressLines(listOf("192.0.2.1", "bad host!")))
        assertEquals(emptyList<SshFallbackAddress>(), parseFallbackAddressLines(listOf("", "   ")))
    }

    @Test
    fun `normalize trims dedupes and caps at five`() {
        val input = listOf(
            SshFallbackAddress("  10.0.0.2  ", null),
            SshFallbackAddress("10.0.0.2", null),
            SshFallbackAddress("", null),
            SshFallbackAddress("10.0.0.3", 22),
            SshFallbackAddress("10.0.0.4", null),
            SshFallbackAddress("10.0.0.5", null),
            SshFallbackAddress("10.0.0.6", null),
            SshFallbackAddress("10.0.0.7", null),
        )
        assertEquals(
            listOf(
                SshFallbackAddress("10.0.0.2", null),
                SshFallbackAddress("10.0.0.3", 22),
                SshFallbackAddress("10.0.0.4", null),
                SshFallbackAddress("10.0.0.5", null),
                SshFallbackAddress("10.0.0.6", null),
            ),
            normalizeFallbackAddresses(input),
        )
    }

    @Test
    fun `normalize drops out of range ports`() {
        assertEquals(
            listOf(SshFallbackAddress("10.0.0.2", null)),
            normalizeFallbackAddresses(
                listOf(
                    SshFallbackAddress("10.0.0.2", null),
                    SshFallbackAddress("10.0.0.3", 0),
                    SshFallbackAddress("10.0.0.4", 65536),
                    SshFallbackAddress("10.0.0.5", -1),
                ),
            ),
        )
    }

    @Test
    fun `normalize dedupes host case-insensitively`() {
        // DNS 与 IPv6 字面量不区分大小写：只留先出现的一行，存的值保持原样；
        // 端口不同仍是两个地址。
        assertEquals(
            listOf(
                SshFallbackAddress("EXAMPLE.com", 22),
                SshFallbackAddress("example.com", 2222),
                SshFallbackAddress("2001:DB8::1", null),
            ),
            normalizeFallbackAddresses(
                listOf(
                    SshFallbackAddress("EXAMPLE.com", 22),
                    SshFallbackAddress("example.com", 22),
                    SshFallbackAddress("example.com", 2222),
                    SshFallbackAddress("2001:DB8::1", null),
                    SshFallbackAddress("2001:db8::1", null),
                ),
            ),
        )
    }

    @Test
    fun `json object array drops out of range ports`() {
        assertEquals(
            listOf(SshFallbackAddress("10.0.0.2", null), SshFallbackAddress("10.0.0.3", 2222)),
            parseFallbackAddressesJson(
                """[{"host":"10.0.0.2"},{"host":"10.0.0.3","port":2222},{"host":"10.0.0.4","port":0},{"host":"10.0.0.5","port":70000}]""",
            ),
        )
    }

    @Test
    fun `json round trip and legacy string array`() {
        val list = listOf(
            SshFallbackAddress("10.0.0.2", null),
            SshFallbackAddress("2606:6680:5:1::1", 2222),
        )
        val encoded = encodeFallbackAddresses(list)
        assertEquals(list, parseFallbackAddressesJson(encoded))
        assertNull(encodeFallbackAddresses(emptyList()))
        assertEquals(emptyList<SshFallbackAddress>(), parseFallbackAddressesJson(null))
        assertEquals(emptyList<SshFallbackAddress>(), parseFallbackAddressesJson("not json"))
        assertEquals(
            listOf(SshFallbackAddress("host-b", null), SshFallbackAddress("host-c", 2222)),
            parseFallbackAddressesJson("""["host-b", "host-c:2222"]"""),
        )
    }

    @Test
    fun `display address brackets ipv6`() {
        assertEquals("10.0.0.2:22", SshFallbackAddress("10.0.0.2", null).displayAddress(22))
        assertEquals("10.0.0.2:2222", SshFallbackAddress("10.0.0.2", 2222).displayAddress(22))
        assertEquals(
            "[2606:6680:5:1::1]:2222",
            SshFallbackAddress("2606:6680:5:1::1", 2222).displayAddress(22),
        )
    }

    @Test
    fun `targets order primary first then fallbacks deduped`() {
        assertEquals(
            listOf(
                "100.66.66.1" to 22,
                "64.205.78.70" to 22,
                "2606:6680:5:1::1" to 2222,
            ),
            fallbackAddressTargets(
                "100.66.66.1",
                22,
                listOf(
                    SshFallbackAddress("64.205.78.70", null),
                    SshFallbackAddress("2606:6680:5:1::1", 2222),
                    SshFallbackAddress("100.66.66.1", null),
                ),
            ),
        )
    }

    @Test
    fun `targets drop fallback duplicating primary only by case`() {
        // 备选与主地址仅大小写不同时不重复拨号；端口不同仍是另一条路。
        assertEquals(
            listOf(
                "example.com" to 22,
                "Example.COM" to 2222,
                "203.0.113.70" to 22,
            ),
            fallbackAddressTargets(
                "example.com",
                22,
                listOf(
                    SshFallbackAddress("EXAMPLE.com", null),
                    SshFallbackAddress("Example.COM", 2222),
                    SshFallbackAddress("203.0.113.70", null),
                ),
            ),
        )
    }

    @Test
    fun `select dial targets auto returns all in order`() {
        assertEquals(
            listOf("10.0.0.1" to 22, "10.0.0.2" to 22),
            selectDialTargets("10.0.0.1", 22, listOf(SshFallbackAddress("10.0.0.2")), null),
        )
    }

    @Test
    fun `select dial targets specific address returns only it`() {
        val fallbacks = listOf(SshFallbackAddress("10.0.0.2"), SshFallbackAddress("2001:db8::1", 2222))
        assertEquals(
            listOf("10.0.0.2" to 22),
            selectDialTargets("10.0.0.1", 22, fallbacks, "10.0.0.2"),
        )
        assertEquals(
            listOf("2001:db8::1" to 2222),
            selectDialTargets("10.0.0.1", 22, fallbacks, "[2001:db8::1]:2222"),
        )
    }

    @Test
    fun `select dial targets unconfigured address returns null`() {
        assertEquals(
            null,
            selectDialTargets("10.0.0.1", 22, listOf(SshFallbackAddress("10.0.0.2")), "10.0.0.9"),
        )
        assertEquals(
            null,
            selectDialTargets("10.0.0.1", 22, emptyList(), "bad host!"),
        )
    }
}
