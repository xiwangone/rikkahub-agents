package me.rerere.rikkahub.data.db.entity

import me.rerere.workspace.ssh.SshFallbackAddress
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SSH 主机实体的纯逻辑回归（不碰数据库）：
 * - 显示标题：自定义标题为空/空白时回落主机名；
 * - 拨号候选：主地址在先、备用地址按序、与主地址重复的行去掉；
 * - 备用地址 JSON 损坏时当空，不抛错。
 */
class SshHostEntityTest {

    private fun host(
        name: String = "myhost",
        hostAddr: String = "100.66.66.1",
        title: String? = null,
        fallbackAddressesJson: String? = null,
    ) = SshHostEntity(
        name = name,
        host = hostAddr,
        port = 22,
        user = "tester",
        title = title,
        fallbackAddressesJson = fallbackAddressesJson,
        createdAtMs = 0L,
    )

    @Test
    fun `displayTitle falls back to name when title is null or blank`() {
        assertEquals("myhost", host(title = null).displayTitle())
        assertEquals("myhost", host(title = "").displayTitle())
        assertEquals("myhost", host(title = "   ").displayTitle())
        assertEquals("My Server", host(title = "My Server").displayTitle())
        assertEquals("My Server", host(title = "  My Server  ").displayTitle())
    }

    @Test
    fun `dialTargets order primary first then fallbacks deduped`() {
        val h = host(
            fallbackAddressesJson = """[{"host":"64.205.78.70"},{"host":"2606:6680:5:1::1","port":2222},{"host":"100.66.66.1"}]""",
        )
        assertEquals(
            listOf(
                "100.66.66.1" to 22,
                "64.205.78.70" to 22,
                "2606:6680:5:1::1" to 2222,
            ),
            h.dialTargets(),
        )
    }

    @Test
    fun `dialTargets without fallbacks is just the primary address`() {
        assertEquals(listOf("100.66.66.1" to 22), host().dialTargets())
    }

    @Test
    fun `fallbackAddresses tolerates broken json`() {
        assertEquals(emptyList<SshFallbackAddress>(), host(fallbackAddressesJson = "not json").fallbackAddresses())
        assertEquals(emptyList<SshFallbackAddress>(), host(fallbackAddressesJson = null).fallbackAddresses())
        assertEquals(
            listOf(SshFallbackAddress("10.0.0.2", null)),
            host(fallbackAddressesJson = """["10.0.0.2"]""").fallbackAddresses(),
        )
    }
}
