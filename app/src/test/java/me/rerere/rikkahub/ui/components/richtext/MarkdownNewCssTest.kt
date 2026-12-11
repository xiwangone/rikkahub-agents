package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Inline CSS declaration parsing for Markdown/HTML rendering. Colors use named or
 * rgb() forms only: hex colors route through the Android color parser, which is a
 * stub in JVM unit tests.
 */
class MarkdownNewCssTest {

    private val density = Density(1f)
    private val baseFontSize = 16.sp

    // ── parseCssDeclarations ──

    @Test
    fun parseCssDeclarationsParsesPairsAndLowercasesKeys() {
        assertEquals(
            mapOf("color" to "red", "font-weight" to "bold"),
            parseCssDeclarations("color: red; font-weight: bold"),
        )
        assertEquals(mapOf("color" to "Red"), parseCssDeclarations("COLOR: Red"))
        // Only the first colon separates key and value; later colons stay in the value.
        assertEquals(mapOf("background" to "url(a:b)"), parseCssDeclarations("background: url(a:b)"))
        // A repeated key keeps the last declaration.
        assertEquals(mapOf("color" to "blue"), parseCssDeclarations("color: red; color: blue"))
    }

    @Test
    fun parseCssDeclarationsEmptyAndMalformedSegmentsAreDropped() {
        assertEquals("empty style", emptyMap<String, String>(), parseCssDeclarations(""))
        assertEquals("blank style", emptyMap<String, String>(), parseCssDeclarations("   "))
        assertEquals(
            "malformed segment without colon is dropped",
            mapOf("color" to "red"),
            parseCssDeclarations("not-a-declaration; color: red;"),
        )
        assertEquals(
            "empty value is kept as an empty string",
            mapOf("color" to ""),
            parseCssDeclarations("color:"),
        )
    }

    // ── parseSpacing ──

    @Test
    fun parseSpacingParsesUnits() {
        assertEquals(16.sp, parseSpacing("16sp", density, baseFontSize))
        assertEquals(16.sp, parseSpacing(" 16SP ", density, baseFontSize))
        assertEquals(16.sp, parseSpacing("16px", density, baseFontSize))
        assertEquals(8.sp, parseSpacing("16px", Density(2f), baseFontSize))
        assertEquals(1.5.em, parseSpacing("1.5em", density, baseFontSize))
        assertEquals(10.sp, parseSpacing("50%", density, 20.sp))
        // A bare number is treated as px at the current density.
        assertEquals(12.sp, parseSpacing("12", density, baseFontSize))
        assertEquals((-4).sp, parseSpacing("-4sp", density, baseFontSize))
    }

    @Test
    fun parseSpacingRemScalesFromBaseFontSize() {
        // rem scales from the sp base size when one is given...
        assertEquals(20.sp, parseSpacing("1rem", density, 20.sp))
        assertEquals(30.sp, parseSpacing("1.5rem", density, 20.sp))
        // ...and from a 16sp default when the base is unspecified or not in sp.
        assertEquals(32.sp, parseSpacing("2rem", density, TextUnit.Unspecified))
        assertEquals(16.sp, parseSpacing("1rem", density, 2.em))
        // em stays a relative unit and is not swallowed by the rem branch.
        assertEquals(2.em, parseSpacing("2em", density, 20.sp))
    }

    @Test
    fun parseSpacingRejectsInvalidInput() {
        assertNull("empty spacing is invalid", parseSpacing("", density, baseFontSize))
        assertNull("blank spacing is invalid", parseSpacing("   ", density, baseFontSize))
        assertNull("invalid non-numeric spacing", parseSpacing("abc", density, baseFontSize))
        assertNull("invalid unit without a number", parseSpacing("sp", density, baseFontSize))
        assertNull("invalid unit without a number", parseSpacing("rem", density, baseFontSize))
        assertNull("invalid unit without a number", parseSpacing("em", density, baseFontSize))
        assertNull("invalid malformed number", parseSpacing("1.2.3sp", density, baseFontSize))
        assertNull("invalid unsupported unit", parseSpacing("12vw", density, baseFontSize))
        // A percentage needs a specified base size to scale from.
        assertNull("invalid percent without base", parseSpacing("50%", density, TextUnit.Unspecified))
    }

    // ── parseInlineSpanStyle ──

    @Test
    fun parseInlineSpanStyleParsesKnownProperties() {
        val style = parseInlineSpanStyle("color: red; font-weight: bold", density, baseFontSize)
        assertNotNull(style)
        assertEquals(Color.Red, style?.color)
        assertEquals(FontWeight.Bold, style?.fontWeight)

        val rgb = parseInlineSpanStyle("color: rgb(255, 0, 0)", density, baseFontSize)
        assertEquals(Color(255, 0, 0), rgb?.color)

        val sized = parseInlineSpanStyle("font-size: 20px; letter-spacing: 0.5rem", density, baseFontSize)
        assertEquals(20.sp, sized?.fontSize)
        assertEquals(8.sp, sized?.letterSpacing)
    }

    @Test
    fun parseInlineSpanStyleRejectsInvalidInput() {
        assertNull("empty style is invalid", parseInlineSpanStyle("", density, baseFontSize))
        assertNull("blank style is invalid", parseInlineSpanStyle("   ", density, baseFontSize))
        assertNull(
            "malformed declaration is invalid",
            parseInlineSpanStyle("not-a-declaration", density, baseFontSize),
        )
        assertNull(
            "invalid unknown property",
            parseInlineSpanStyle("unknown-prop: value", density, baseFontSize),
        )
        assertNull(
            "invalid color value",
            parseInlineSpanStyle("color: notacolor", density, baseFontSize),
        )
        assertNull(
            "invalid rgb component out of range",
            parseInlineSpanStyle("color: rgb(256, 0, 0)", density, baseFontSize),
        )
        assertNull(
            "invalid font weight value",
            parseInlineSpanStyle("font-weight: heavy", density, baseFontSize),
        )
    }

    @Test
    fun parseInlineSpanStyleDropsInvalidDeclarationsButKeepsValidOnes() {
        val style = parseInlineSpanStyle("color: notacolor; font-weight: bold", density, baseFontSize)
        assertNotNull("invalid color dropped, valid weight kept", style)
        assertEquals(FontWeight.Bold, style?.fontWeight)
        assertEquals(Color.Unspecified, style?.color)
    }

    // ── parseBlockTextStyle ──

    @Test
    fun parseBlockTextStyleParsesBlockProperties() {
        val base = TextStyle(fontSize = baseFontSize)
        val centered = parseBlockTextStyle("text-align: center", density, base)
        assertEquals(TextAlign.Center, centered?.textAlign)

        val lined = parseBlockTextStyle("color: blue; line-height: 1.5", density, base)
        assertEquals(Color.Blue, lined?.color)
        assertEquals(24.sp, lined?.lineHeight)
    }

    @Test
    fun parseBlockTextStyleRejectsInvalidInput() {
        val base = TextStyle(fontSize = baseFontSize)
        assertNull("empty style is invalid", parseBlockTextStyle("", density, base))
        assertNull("malformed declaration is invalid", parseBlockTextStyle("garbage", density, base))
        assertNull("invalid unknown property", parseBlockTextStyle("unknown: x", density, base))
        assertNull(
            "invalid text align value",
            parseBlockTextStyle("text-align: sideways", density, base),
        )
        assertNull("invalid color value", parseBlockTextStyle("color: notacolor", density, base))
        assertNull(
            "invalid line height value",
            parseBlockTextStyle("line-height: abc", density, base),
        )
        // A unitless line height scales from the base font size; without one it is invalid.
        assertNull(
            "invalid line height without a base font size",
            parseBlockTextStyle("line-height: 1.5", density, TextStyle()),
        )
    }
}
