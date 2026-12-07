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
    fun `deepseek template keeps curated models with fresh ids`() {
        val template = newProviderTemplate("deepseek")
        assertTrue(template is ProviderSetting.DeepSeek)
        assertEquals("DeepSeek", template.name)
        assertEquals(ProviderSetting.DeepSeek().baseUrl, template.baseUrlOrNull())
        val defaults = ProviderSetting.DeepSeek().models
        // 模型内容不变（除 id），id 全部换新，避免与内置 DeepSeek 撞 id
        assertEquals(defaults.map { it.modelId }, template.models.map { it.modelId })
        assertEquals(defaults.map { it.displayName }, template.models.map { it.displayName })
        assertTrue(template.models.isNotEmpty())
        assertTrue(template.models.none { m -> defaults.any { it.id == m.id } })
        assertEquals(template.models.size, template.models.map { it.id }.toSet().size)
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
        assertEquals("Google", template.name)
        assertEquals(ProviderSetting.Google().baseUrl, template.baseUrlOrNull())
        assertTrue(template.models.isEmpty())
    }

    @Test
    fun `claude template uses official default endpoint and clears models`() {
        val template = newProviderTemplate("claude")
        assertTrue(template is ProviderSetting.Claude)
        assertEquals("Claude", template.name)
        assertEquals(ProviderSetting.Claude().baseUrl, template.baseUrlOrNull())
        assertTrue(template.models.isEmpty())
    }

    @Test
    fun `backend template uses backend default endpoint`() {
        val template = newProviderTemplate("backend")
        assertTrue(template is ProviderSetting.Backend)
        assertEquals("Backend Service", template.name)
        assertEquals(ProviderSetting.Backend().baseUrl, template.baseUrlOrNull())
    }

    @Test
    fun `backend template takes the localized backend name from the caller`() {
        val template = newProviderTemplate("backend", backendName = "Backend")
        assertTrue(template is ProviderSetting.Backend)
        assertEquals("Backend", template.name)
    }

    @Test
    fun `openai_compatible template is an openai provider with an empty endpoint`() {
        val template = newProviderTemplate("openai_compatible", "OpenAI Compatible")
        assertTrue(template is ProviderSetting.OpenAI)
        assertEquals("", template.baseUrlOrNull())
        assertEquals("OpenAI Compatible", template.name)
        assertTrue(template.models.isEmpty())
    }

    @Test
    fun `openai template is unaffected by the compatible entry`() {
        val template = newProviderTemplate("openai")
        assertTrue(template is ProviderSetting.OpenAI)
        assertEquals(ProviderSetting.OpenAI().baseUrl, template.baseUrlOrNull())
        assertEquals("OpenAI", template.name)
    }
}
