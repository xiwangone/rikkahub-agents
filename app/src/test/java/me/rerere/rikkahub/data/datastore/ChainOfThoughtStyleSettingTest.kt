package me.rerere.rikkahub.data.datastore

import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** chainOfThoughtStyle 的持久化：缺失默认 CARD，显式 text/card 往返一致。 */
class ChainOfThoughtStyleSettingTest {

    @Test
    fun `text style decodes from json`() {
        val decoded = decodeDisplaySetting("""{"chainOfThoughtStyle":"text"}""", DisplaySetting())
        assertEquals(ChainOfThoughtStyle.TEXT, decoded.chainOfThoughtStyle)
    }

    @Test
    fun `card style decodes from json`() {
        val decoded = decodeDisplaySetting("""{"chainOfThoughtStyle":"card"}""", DisplaySetting())
        assertEquals(ChainOfThoughtStyle.CARD, decoded.chainOfThoughtStyle)
    }

    @Test
    fun `missing style defaults to card`() {
        val decoded = decodeDisplaySetting("""{}""", DisplaySetting())
        assertEquals(ChainOfThoughtStyle.CARD, decoded.chainOfThoughtStyle)
    }

    @Test
    fun `text style round trips through encoding`() {
        val setting = DisplaySetting(chainOfThoughtStyle = ChainOfThoughtStyle.TEXT)
        val raw = JsonInstant.encodeToString(setting)
        assertTrue(raw.contains("\"chainOfThoughtStyle\":\"text\""))
        assertEquals(
            ChainOfThoughtStyle.TEXT,
            decodeDisplaySetting(raw, DisplaySetting()).chainOfThoughtStyle,
        )
    }
}
