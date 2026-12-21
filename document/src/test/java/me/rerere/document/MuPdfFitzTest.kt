package me.rerere.document

import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.StructuredText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The native library only loads on Android, so PdfParser itself cannot run under this
 * module's plain JVM unit tests. Quad, Matrix and the StructuredText flag constants are
 * pure Java / compile-time constants and need no native initialization, so the parts of
 * the 1.28.5 Java layer that changed behaviour are pinned here instead: the infinite-quad
 * guard in Quad.transformed and the renumbered StructuredText search flags that must stay
 * in step with the bundled native library.
 */
class MuPdfFitzTest {
    @Test
    fun `infinite quad is left unchanged by transformed`() {
        val quad = Quad.Infinite()

        val result = quad.transformed(Matrix.Translate(10f, 20f))

        assertSame(quad, result)
        assertTrue(result.isInfinite)
    }

    @Test
    fun `finite quad is shifted by a translation matrix`() {
        val quad = Quad(0f, 0f, 10f, 0f, 0f, 10f, 10f, 10f)

        val result = quad.transformed(Matrix.Translate(5f, 7f))

        assertEquals(5f, result.ul_x, 0f)
        assertEquals(7f, result.ul_y, 0f)
        assertEquals(15f, result.lr_x, 0f)
        assertEquals(17f, result.lr_y, 0f)
    }

    @Test
    fun `structured text flag values match the bundled native library`() {
        assertEquals(8, StructuredText.SEARCH_KEEP_LINES)
        assertEquals(16, StructuredText.SEARCH_KEEP_PARAGRAPHS)
        assertEquals(32, StructuredText.SEARCH_KEEP_HYPHENS)
        assertEquals(8, StructuredText.CHAR_FLAGS_BOLD)
        assertEquals(4, StructuredText.TEXT_JUSTIFY_FULL)
    }
}
