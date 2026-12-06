package me.rerere.rikkahub.ui.pages.setting.components

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 新建提供商保存前的校验：名字必填，baseUrl 填了就必须是合法地址。
 * 校验不过只弹错、不落盘；这里只覆盖纯函数，弹错与否由详情页的保存路径负责。
 */
class ProviderCreateValidationTest {

    @Test
    fun `blank name is rejected`() {
        val provider = ProviderSetting.OpenAI(name = "   ")
        assertEquals(NewProviderValidationError.NAME_REQUIRED, provider.validateForCreate())
    }

    @Test
    fun `invalid baseUrl is rejected`() {
        val provider = ProviderSetting.OpenAI(name = "Test", baseUrl = "not a url")
        assertEquals(NewProviderValidationError.INVALID_BASE_URL, provider.validateForCreate())
    }

    @Test
    fun `valid provider passes`() {
        val provider = ProviderSetting.OpenAI(name = "Test", baseUrl = "https://api.openai.com/v1")
        assertNull(provider.validateForCreate())
    }

    @Test
    fun `vault ref baseUrl passes`() {
        val provider = ProviderSetting.OpenAI(name = "Test", baseUrl = "\$\$my.endpoint")
        assertNull(provider.validateForCreate())
    }

    @Test
    fun `blank baseUrl passes for cli backend`() {
        val provider = ProviderSetting.Backend(name = "Local", baseUrl = "", backendType = "cli")
        assertNull(provider.validateForCreate())
    }

    @Test
    fun `name is checked before baseUrl`() {
        val provider = ProviderSetting.OpenAI(name = "", baseUrl = "not a url")
        assertEquals(NewProviderValidationError.NAME_REQUIRED, provider.validateForCreate())
    }
}
