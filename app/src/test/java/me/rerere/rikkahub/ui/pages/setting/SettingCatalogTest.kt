package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置首页入口注册表回归：巡查曾报 Termux / Tool approvals / Permissions
 * 三入口找不到，核查为滚动定位问题而非入口缺失——三条目必须一直在目录里，
 * 且分属工具/安全组（设置页按组全量渲染、无折叠隐藏）。
 */
class SettingCatalogTest {
    @Test
    fun `termux tool approvals and permissions entries are registered`() {
        val termux = SettingCatalog.byId("termux")
        val approvals = SettingCatalog.byId("tool_approvals")
        val permissions = SettingCatalog.byId("permissions")

        assertEquals(Screen.SettingTermux, termux?.screen)
        assertEquals(SettingGroup.TOOLS, termux?.group)
        assertEquals(Screen.SettingToolApprovals, approvals?.screen)
        assertEquals(SettingGroup.SECURITY, approvals?.group)
        assertEquals(Screen.SettingPermissions, permissions?.screen)
        assertEquals(SettingGroup.SECURITY, permissions?.group)
    }

    @Test
    fun `every entry belongs to a rendered group and ids are unique`() {
        val ids = SettingCatalog.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val grouped = SettingGroup.entries.flatMap { SettingCatalog.entriesOf(it) }
        assertEquals(SettingCatalog.entries.toSet(), grouped.toSet())
        assertTrue(grouped.isNotEmpty())
    }
}
