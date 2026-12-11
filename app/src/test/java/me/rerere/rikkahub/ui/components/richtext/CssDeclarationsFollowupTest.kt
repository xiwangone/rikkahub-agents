package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** CSS 声明解析：空键声明丢弃，不产出空字符串键。 */
class CssDeclarationsFollowupTest {

    @Test
    fun `empty key declaration is dropped`() {
        val parsed = parseCssDeclarations(": red")
        assertFalse(parsed.containsKey(""))
        assertEquals(emptyMap<String, String>(), parsed)
    }

    @Test
    fun `empty key among valid declarations is dropped only`() {
        assertEquals(
            mapOf("color" to "blue"),
            parseCssDeclarations("color: blue; :red"),
        )
    }

    @Test
    fun `valid declarations still parse`() {
        assertEquals(
            mapOf("color" to "red", "font-weight" to "bold"),
            parseCssDeclarations("Color: red; font-weight: bold"),
        )
    }
}
