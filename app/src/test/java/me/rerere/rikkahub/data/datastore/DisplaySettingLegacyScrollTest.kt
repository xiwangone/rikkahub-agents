package me.rerere.rikkahub.data.datastore

import org.junit.Assert.assertEquals
import org.junit.Test

/** 旧键 enableAutoScroll → chatScrollMode 的兼容映射。 */
class DisplaySettingLegacyScrollTest {

    @Test
    fun `legacy autoscroll off maps to pin message`() {
        val decoded = decodeDisplaySetting("""{"enableAutoScroll":false}""", DisplaySetting())
        assertEquals(ChatScrollMode.PIN_MESSAGE, decoded.chatScrollMode)
    }

    @Test
    fun `legacy autoscroll on keeps follow reply`() {
        val decoded = decodeDisplaySetting("""{"enableAutoScroll":true}""", DisplaySetting())
        assertEquals(ChatScrollMode.FOLLOW_REPLY, decoded.chatScrollMode)
    }

    @Test
    fun `explicit chatScrollMode wins over legacy key`() {
        val decoded = decodeDisplaySetting(
            """{"enableAutoScroll":false,"chatScrollMode":"follow_reply"}""",
            DisplaySetting(),
        )
        assertEquals(ChatScrollMode.FOLLOW_REPLY, decoded.chatScrollMode)
    }

    @Test
    fun `missing setting uses default`() {
        assertEquals(DisplaySetting(), decodeDisplaySetting(null, DisplaySetting()))
    }
}
