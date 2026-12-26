package me.rerere.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DeepSeek ASR 入口回归：设置页 ASR 列表默认为空，入口在顶部添加菜单里
 * （与 OpenAI Realtime / DashScope / Volcengine / MiMo / Step 并列），
 * 类型注册与默认值必须一直在。
 */
class ASRProviderSettingDeepSeekTest {
    @Test
    fun deepseek_defaults_are_expected() {
        val setting = ASRProviderSetting.DeepSeek()

        assertEquals("DeepSeek ASR", setting.name)
        assertEquals("https://api.deepseek.com", setting.baseUrl)
        assertEquals("deepseek", setting.typeKey)
        assertEquals("", setting.apiKey)
    }

    @Test
    fun deepseek_is_registered_in_provider_types() {
        assertTrue(ASRProviderSetting.Types.contains("deepseek"))
        assertEquals(
            listOf("openai_realtime", "dashscope", "volcengine", "mimo", "step", "deepseek"),
            ASRProviderSetting.Types,
        )
    }
}
