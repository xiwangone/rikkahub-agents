package me.rerere.rikkahub.ui.pages.setting

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.utils.baseUrlOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新建详情页的空表单模板：与原来新建对话框的初始草稿一致。
 * DeepSeek 直接用自带精选模型的模板；其他类型走 convertTo（会清空模型）。
 */
class NewProviderTemplateTest {

    @Test
    fun `deepseek template keeps curated models`() {
        val template = newProviderTemplate("deepseek")
        assertTrue(template is ProviderSetting.DeepSeek)
        assertEquals(ProviderSetting.DeepSeek().baseUrl, template.baseUrlOrNull())
        assertEquals(ProviderSetting.DeepSeek().models, template.models)
        assertTrue(template.models.isNotEmpty())
    }

    @Test
    fun `openai template uses official default endpoint`() {
        val template = newProviderTemplate("openai")
        assertTrue(template is ProviderSetting.OpenAI)
        assertEquals(ProviderSetting.OpenAI().baseUrl, template.baseUrlOrNull())
        assertTrue(template.models.isEmpty())
    }

    @Test
    fun `google template uses official default endpoint and clears models`() {
        val template = newProviderTemplate("google")
        assertTrue(template is ProviderSetting.Google)
        assertEquals(ProviderSetting.Google().baseUrl, template.baseUrlOrNull())
        assertTrue(template.models.isEmpty())
    }

    @Test
    fun `claude template uses official default endpoint and clears models`() {
        val template = newProviderTemplate("claude")
        assertTrue(template is ProviderSetting.Claude)
        assertEquals(ProviderSetting.Claude().baseUrl, template.baseUrlOrNull())
        assertTrue(template.models.isEmpty())
    }

    @Test
    fun `backend template uses backend default endpoint`() {
        val template = newProviderTemplate("backend")
        assertTrue(template is ProviderSetting.Backend)
        assertEquals(ProviderSetting.Backend().baseUrl, template.baseUrlOrNull())
    }
}
