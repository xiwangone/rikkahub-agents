package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Test

class MathSourceTextTest {

    @Test
    fun `block raw latex gets display delimiters`() {
        assertEquals("\$\$x^2 + y^2 = z^2\$\$", mathSourceText("x^2 + y^2 = z^2", display = true))
    }

    @Test
    fun `block display delimited latex is kept as is`() {
        assertEquals("\$\$x^2\$\$", mathSourceText("  \$\$x^2\$\$  ", display = true))
        assertEquals("\\[x^2\\]", mathSourceText("\\[x^2\\]", display = true))
    }

    @Test
    fun `block single dollar latex is upgraded to display delimiters`() {
        assertEquals("\$\$x^2\$\$", mathSourceText("\$x^2\$", display = true))
    }

    @Test
    fun `inline raw latex gets inline delimiters`() {
        assertEquals("\$x^2\$", mathSourceText("x^2", display = false))
    }

    @Test
    fun `inline delimited latex is kept as is`() {
        assertEquals("\$x^2\$", mathSourceText("\$x^2\$", display = false))
        assertEquals("\\(x^2\\)", mathSourceText("\\(x^2\\)", display = false))
        assertEquals("\$\$x^2\$\$", mathSourceText("\$\$x^2\$\$", display = false))
    }

    @Test
    fun `blank latex stays blank`() {
        assertEquals("", mathSourceText("   ", display = true))
        assertEquals("", mathSourceText("", display = false))
    }

    @Test
    fun `malformed delimiters are treated as raw latex`() {
        assertEquals("\$\$\$x^2\$\$", mathSourceText("\$x^2", display = true))
        assertEquals("\$x^2\$\$", mathSourceText("x^2\$", display = false))
    }
}
