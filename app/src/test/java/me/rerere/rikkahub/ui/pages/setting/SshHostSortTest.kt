package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SshHostSort
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SSH 主机列表排序的纯逻辑回归：
 * - RECENT（默认）：最近连接在先，从未连过的排最后；
 * - NAME：按显示标题（忽略大小写）；
 * - CREATED：按创建时间，新的在先；
 * - 偏好值映射（未知/空值回落默认最近连接）与 Settings 默认值。
 */
class SshHostSortTest {

    private fun host(
        name: String,
        createdAtMs: Long,
        lastConnectedAtMs: Long? = null,
        title: String? = null,
    ) = SshHostEntity(
        name = name,
        host = "10.0.0.1",
        user = "tester",
        title = title,
        lastConnectedAtMs = lastConnectedAtMs,
        createdAtMs = createdAtMs,
    )

    @Test
    fun `recent puts latest connection first and never-connected last`() {
        val hosts = listOf(
            host("a", createdAtMs = 300, lastConnectedAtMs = 100),
            host("b", createdAtMs = 100, lastConnectedAtMs = 300),
            host("c", createdAtMs = 200, lastConnectedAtMs = null),
        )
        assertEquals(listOf("b", "a", "c"), sortSshHosts(hosts, SshHostSort.RECENT).map { it.name })
    }

    @Test
    fun `recent breaks ties by display title`() {
        val hosts = listOf(
            host("a", createdAtMs = 1, lastConnectedAtMs = 100, title = "banana"),
            host("b", createdAtMs = 2, lastConnectedAtMs = 100, title = "Apple"),
        )
        assertEquals(listOf("b", "a"), sortSshHosts(hosts, SshHostSort.RECENT).map { it.name })
    }

    @Test
    fun `name sorts by display title case-insensitively`() {
        val hosts = listOf(
            host("a", createdAtMs = 1, title = "banana"),
            host("b", createdAtMs = 2, title = "Apple"),
            host("c", createdAtMs = 3),
        )
        assertEquals(listOf("b", "a", "c"), sortSshHosts(hosts, SshHostSort.NAME).map { it.name })
    }

    @Test
    fun `created puts newest first`() {
        val hosts = listOf(
            host("a", createdAtMs = 100),
            host("b", createdAtMs = 300),
            host("c", createdAtMs = 200),
        )
        assertEquals(listOf("b", "c", "a"), sortSshHosts(hosts, SshHostSort.CREATED).map { it.name })
    }

    @Test
    fun `fromPreference maps all three sorts`() {
        assertEquals(SshHostSort.RECENT, SshHostSort.fromPreference("RECENT"))
        assertEquals(SshHostSort.NAME, SshHostSort.fromPreference("NAME"))
        assertEquals(SshHostSort.CREATED, SshHostSort.fromPreference("CREATED"))
    }

    @Test
    fun `fromPreference falls back to recent for unknown or missing values`() {
        assertEquals(SshHostSort.RECENT, SshHostSort.fromPreference("BOGUS"))
        assertEquals(SshHostSort.RECENT, SshHostSort.fromPreference(null))
        assertEquals(SshHostSort.RECENT, SshHostSort.fromPreference(""))
    }

    @Test
    fun `Settings defaults to recent sort`() {
        assertEquals(SshHostSort.RECENT, Settings().sshHostSort)
    }
}
