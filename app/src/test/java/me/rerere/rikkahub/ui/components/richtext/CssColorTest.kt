package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** CSS rgb()/rgba() component parsing: exactly 3 (or 4) in-range numeric segments. */
class CssColorTest {

    @Test
    fun parseRgbColorParsesValidComponents() {
        assertEquals(Color(255, 0, 128), parseRgbColor("255, 0, 128"))
        assertEquals(Color(0, 0, 0), parseRgbColor("0,0,0"))
        assertEquals(Color(255, 255, 255), parseRgbColor(" 255 , 255 , 255 "))
    }

    @Test
    fun parseRgbColorRejectsInvalidInput() {
        assertNull("empty input is invalid", parseRgbColor(""))
        assertNull("invalid segment count", parseRgbColor("255,0"))
        assertNull("invalid segment count", parseRgbColor("1,2,3,4"))
        assertNull("invalid non-numeric component", parseRgbColor("a,b,c"))
        assertNull("invalid fractional component", parseRgbColor("1.5,2,3"))
        assertNull("invalid component above 255", parseRgbColor("256,0,0"))
        assertNull("invalid negative component", parseRgbColor("-1,0,0"))
    }

    @Test
    fun parseRgbaColorParsesValidComponentsAndAlpha() {
        assertEquals(Color(255, 0, 0, 255), parseRgbaColor("255,0,0,1"))
        assertEquals(Color(255, 0, 0, 0), parseRgbaColor("255, 0, 0, 0"))
        // Alpha is scaled to 0..255 and truncated: 0.5 * 255 = 127.5 -> 127.
        assertEquals(Color(10, 20, 30, 127), parseRgbaColor("10,20,30,0.5"))
    }

    @Test
    fun parseRgbaColorRejectsInvalidInput() {
        assertNull("empty input is invalid", parseRgbaColor(""))
        assertNull("invalid segment count", parseRgbaColor("255,0,0"))
        assertNull("invalid segment count", parseRgbaColor("255,0,0,0.5,9"))
        assertNull("invalid alpha above 1", parseRgbaColor("255,0,0,1.5"))
        assertNull("invalid negative alpha", parseRgbaColor("255,0,0,-0.1"))
        assertNull("invalid non-numeric alpha", parseRgbaColor("255,0,0,half"))
        assertNull("invalid component above 255", parseRgbaColor("0,256,0,0.5"))
        assertNull("invalid negative component", parseRgbaColor("0,-1,0,0.5"))
    }
}
