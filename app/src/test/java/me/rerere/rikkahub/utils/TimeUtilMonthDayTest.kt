package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class TimeUtilMonthDayTest {
    private val date = LocalDate.of(2026, 12, 2)

    @Test
    fun chineseLocalePutsMonthBeforeDayWithUnits() {
        val text = formatMonthDay(date, Locale.SIMPLIFIED_CHINESE)
        assertTrue("expected month before day in $text", text.indexOf("12") < text.indexOf("2"))
        assertTrue("expected month unit in $text", text.contains("\u6708"))
        assertTrue("expected day unit in $text", text.contains("\u65e5"))
    }

    @Test
    fun chineseLocaleWithoutCountryStillPutsMonthFirst() {
        // The old hand-maintained country list missed language-only locales
        // and produced day-before-month output for them.
        val text = formatMonthDay(date, Locale.forLanguageTag("zh"))
        assertTrue("expected month before day in $text", text.indexOf("12") < text.indexOf("2"))
    }

    @Test
    fun usLocalePutsMonthNameBeforeDay() {
        assertEquals("Dec 2", formatMonthDay(date, Locale.US))
    }

    @Test
    fun germanLocalePutsDayBeforeMonth() {
        val text = formatMonthDay(date, Locale.GERMANY)
        assertTrue("expected day before month in $text", text.indexOf("2") < text.indexOf("12"))
    }

    @Test
    fun patternNeverContainsYearField() {
        listOf(Locale.US, Locale.SIMPLIFIED_CHINESE, Locale.GERMANY, Locale.JAPAN, Locale.KOREA)
            .forEach { locale ->
                assertTrue(
                    "pattern for $locale must not contain a year field",
                    !monthDayPattern(locale).contains('y'),
                )
            }
    }
}
