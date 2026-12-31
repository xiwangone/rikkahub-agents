package me.rerere.rikkahub.data.db.entity

import kotlinx.serialization.json.Json
import me.rerere.workspace.ssh.SshFallbackAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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
    fun `displayEndpoint brackets ipv6 host and leaves ipv4 and hostname bare`() {
        assertEquals("tester@[2606:6680:5:1::1]:22", host(hostAddr = "2606:6680:5:1::1").displayEndpoint())
        assertEquals("tester@100.66.66.1:22", host().displayEndpoint())
        assertEquals("tester@relay.example:22", host(hostAddr = "relay.example").displayEndpoint())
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

    @Test
    fun `legacy backup json without id decodes with a generated id`() {
        // v52 及更早的逻辑备份 ssh_hosts.json 没有 id 字段：导入不能因此失败，
        // 缺失时生成新 id，仓储层再按 name 与已有行对齐。
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacy = """[{"name":"old-host","host":"203.0.113.1","port":22,"user":"tester","createdAtMs":1}]"""
        val decoded = json.decodeFromString<List<SshHostEntity>>(legacy)
        assertEquals(1, decoded.size)
        assertEquals("old-host", decoded[0].name)
        assertTrue("generated id must not be blank", decoded[0].id.isNotBlank())
    }

    @Test
    fun `id survives a json round trip and differs per new host`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val original = host()
        val decoded = json.decodeFromString<List<SshHostEntity>>(
            json.encodeToString(listOf(original)),
        )
        assertEquals(original.id, decoded[0].id)
        assertNotEquals(host().id, host().id)
    }
}
