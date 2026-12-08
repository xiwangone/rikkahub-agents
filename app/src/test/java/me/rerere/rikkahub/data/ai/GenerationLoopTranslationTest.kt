package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * 翻译提示词目标语言：填英文名，不填 locale 代码。
 * locale 代码会被模型当成普通词（"it" 是英语代词），译文跑偏或夹带多余说明。
 * translateText 本体需要 Android Context + ProviderManager，进不了 JVM 单测，
 * 这里直接覆盖它实际填进提示词的值（translationTargetLanguageName）。
 */
class GenerationLoopTranslationTest {

    @Test
    fun `italian locale becomes Italian not it`() {
        assertEquals("Italian", Locale("it").translationTargetLanguageName())
    }

    @Test
    fun `chinese locale with country becomes Chinese not zh_CN`() {
        assertEquals("Chinese", Locale("zh", "CN").translationTargetLanguageName())
    }

    @Test
    fun `locale with country drops the country part`() {
        // getDisplayLanguage 而不是 getDisplayName：后者会返回 "Italian (Italy)"。
        assertEquals("Italian", Locale("it", "IT").translationTargetLanguageName())
    }

    @Test
    fun `english stays English`() {
        assertEquals("English", Locale.ENGLISH.translationTargetLanguageName())
    }
}
