package me.rerere.rikkahub.ui.pages.mediacreation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Aspect ratio parsing from "width:height" text; both sides must be positive. */
class MediaCreationComposerSheetsTest {

    @Test
    fun parseAspectRatioParsesValidRatios() {
        assertEquals(16f / 9f, parseAspectRatio("16:9"))
        assertEquals(4f / 3f, parseAspectRatio(" 4 : 3 "))
        assertEquals(1.5f, parseAspectRatio("1.5:1"))
        assertEquals(1f, parseAspectRatio("1:1"))
    }

    @Test
    fun parseAspectRatioRejectsInvalidInput() {
        assertNull("empty input is invalid", parseAspectRatio(""))
        assertNull("invalid missing colon", parseAspectRatio("16"))
        assertNull("invalid extra segment", parseAspectRatio("16:9:1"))
        assertNull("invalid zero width", parseAspectRatio("0:9"))
        assertNull("invalid zero height", parseAspectRatio("16:0"))
        assertNull("invalid negative width", parseAspectRatio("-16:9"))
        assertNull("invalid negative height", parseAspectRatio("16:-9"))
        assertNull("invalid non-numeric sides", parseAspectRatio("a:b"))
        assertNull("invalid missing height", parseAspectRatio("16:"))
        assertNull("invalid missing width", parseAspectRatio(":9"))
        assertNull("invalid NaN width", parseAspectRatio("NaN:9"))
    }

    @Test
    fun `parseAspectRatio rejects invalid infinite values`() {
        assertNull(parseAspectRatio("Infinity:9"))
        assertNull(parseAspectRatio("16:Infinity"))
        assertNull(parseAspectRatio("1e40:1"))
    }
}
