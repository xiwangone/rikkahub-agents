package me.rerere.rikkahub.data.vault

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 [VaultHttpInsecureAllow] 的两条判据：
 *  1. 哪些 host 算"私网"（决定明文 http 能否放行）
 *  2. 允许表的 host 级记忆与清空
 *
 * 时间/环境无关，纯字符串判定。
 */
class VaultHttpInsecureAllowTest {

    @After
    fun tearDown() {
        VaultHttpInsecureAllow.clear()
    }

    @Test
    fun `private ipv4 ranges are accepted`() {
        listOf(
            "10.0.0.1",
            "10.1.2.3",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.100.1",
            "100.64.0.15",
            "100.127.255.1",
            "169.254.1.1",
            "127.0.0.1",
        ).forEach { assertTrue("$it should be private", VaultHttpInsecureAllow.isPrivateHost(it)) }
    }

    @Test
    fun `public ipv4 addresses are rejected`() {
        listOf(
            "8.8.8.8",
            "1.1.1.1",
            "203.0.113.45",  // TEST-NET-3，专用于文档示例
            "172.32.0.1",    // 172.32 不在 172.16/12 内
            "192.169.1.1",   // 不在 192.168/16 内
            "100.63.0.1",    // 100.63 不在 100.64/10 内
            "100.128.0.1",   // 100.128 越界
        ).forEach { assertFalse("$it must not be private", VaultHttpInsecureAllow.isPrivateHost(it)) }
    }

    @Test
    fun `ipv6 ula and link-local are accepted`() {
        listOf(
            "::1",
            "fd00::1",
            "fc00::1",
            "fe80::1",
            "fe8f::1",   // 链路本地 fe80::/10 的首段是 fe80–febf，不能只认 "fe80"
            "fea0::1",
            "febf::1",
            "[fd00::1]",
        ).forEach { assertTrue("$it should be private", VaultHttpInsecureAllow.isPrivateHost(it)) }
    }

    @Test
    fun `public ipv6 is rejected`() {
        listOf(
            "2001:db8::1",
            "2400:3200::1",
            "2606:4700::6812:b42",
            "fec0::1",   // 已废弃的 site-local，不属于 fe80::/10
            "fe8::1",    // 首段只有 3 位 = 0x0fe8，不是 0xfe80
        ).forEach { assertFalse("$it must not be private", VaultHttpInsecureAllow.isPrivateHost(it)) }
    }

    @Test
    fun `mdns style hostnames are accepted but public names are not`() {
        assertTrue(VaultHttpInsecureAllow.isPrivateHost("nas.local"))
        assertTrue(VaultHttpInsecureAllow.isPrivateHost("router.lan"))
        assertTrue(VaultHttpInsecureAllow.isPrivateHost("printer.home.arpa"))
        assertTrue(VaultHttpInsecureAllow.isPrivateHost("LOCALHOST."))
        assertFalse(VaultHttpInsecureAllow.isPrivateHost("example.com"))
        assertFalse(VaultHttpInsecureAllow.isPrivateHost("api.github.com"))
        assertFalse(VaultHttpInsecureAllow.isPrivateHost(""))
    }

    @Test
    fun `loopback hosts are detected`() {
        listOf(
            "localhost",
            "LOCALHOST.",
            "127.0.0.1",
            "127.1.2.3",
            "::1",
            "[::1]",
            "0:0:0:0:0:0:0:1",
            "::ffff:127.0.0.1",
            "0.0.0.0",
        ).forEach { assertTrue("$it should be loopback", VaultHttpInsecureAllow.isLoopbackHost(it)) }
    }

    @Test
    fun `private but non-loopback hosts are not loopback`() {
        // 私网 ≠ 环回：这些地址仍需 insecure_http 声明一次，环回才直接放行。
        listOf(
            "fd00::1",
            "fd12:3456:789a::1",
            "fe80::1",
            "nas.local",
            "8.8.8.8",
            "example.com",
            "",
        ).forEach { assertFalse("$it must not be loopback", VaultHttpInsecureAllow.isLoopbackHost(it)) }
    }

    @Test
    fun `allow list remembers a host case-insensitively and clears`() {
        assertFalse(VaultHttpInsecureAllow.isAllowed("10.1.2.3"))
        VaultHttpInsecureAllow.allow("10.1.2.3")
        assertTrue(VaultHttpInsecureAllow.isAllowed("10.1.2.3"))
        assertTrue(VaultHttpInsecureAllow.snapshot().contains("10.1.2.3"))

        VaultHttpInsecureAllow.allow("Nas.Local")
        assertTrue(VaultHttpInsecureAllow.isAllowed("nas.local"))
        assertTrue("lookup must be case-insensitive", VaultHttpInsecureAllow.isAllowed("NAS.LOCAL"))

        VaultHttpInsecureAllow.clear()
        assertFalse(VaultHttpInsecureAllow.isAllowed("10.1.2.3"))
        assertTrue(VaultHttpInsecureAllow.snapshot().isEmpty())
    }
}
