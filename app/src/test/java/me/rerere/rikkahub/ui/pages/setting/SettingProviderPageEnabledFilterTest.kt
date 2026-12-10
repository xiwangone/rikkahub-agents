package me.rerere.rikkahub.ui.pages.setting

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提供商列表「只看已启用」过滤（[List.filterVisibleProviders]）：
 * 开关与搜索词是与关系；开关只藏禁用项，不碰搜索匹配本身。
 */
class SettingProviderPageEnabledFilterTest {

    private val enabled = ProviderSetting.OpenAI(name = "Work")
    private val disabled = ProviderSetting.OpenAI(name = "Personal", enabled = false)
    private val providers = listOf(enabled, disabled)
    private val typeNames = mapOf(enabled.id to "OpenAI", disabled.id to "OpenAI")

    @Test
    fun `filter off shows everything`() {
        assertEquals(providers, providers.filterVisibleProviders("", typeNames, false))
    }

    @Test
    fun `filter on hides disabled providers`() {
        assertEquals(listOf(enabled), providers.filterVisibleProviders("", typeNames, true))
    }

    @Test
    fun `filter on with no enabled providers is empty`() {
        assertTrue(listOf(disabled).filterVisibleProviders("", typeNames, true).isEmpty())
    }

    @Test
    fun `filter on still applies the search query`() {
        assertEquals(listOf(enabled), providers.filterVisibleProviders("work", typeNames, true))
        assertTrue(providers.filterVisibleProviders("personal", typeNames, true).isEmpty())
    }

    @Test
    fun `filter off does not hide a disabled provider matching the query`() {
        assertEquals(listOf(disabled), providers.filterVisibleProviders("personal", typeNames, false))
    }

    @Test
    fun `detail page save of a disabled provider is hidden until the list filter is cleared`() {
        // 详情页新建：表单里关掉启用开关的新项插到最前；回列表时「只看已启用」仍开着，
        // 新项被滤掉、待滚请求也挂住。修法与本页 addProvider() 同口径：消费新建滚动请求时先清过滤。
        val freshDisabled = ProviderSetting.OpenAI(name = "Fresh", enabled = false)
        val afterSave = listOf(freshDisabled) + providers
        val names = typeNames + (freshDisabled.id to "OpenAI")
        assertTrue(afterSave.filterVisibleProviders("", names, true).none { it.id == freshDisabled.id })
        assertEquals(afterSave, afterSave.filterVisibleProviders("", names, false))
    }
}
