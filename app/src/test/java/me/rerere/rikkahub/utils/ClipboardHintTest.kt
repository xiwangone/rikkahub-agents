package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClipboardHintTest {
    @Test
    fun `links and long text hint, short text does not`() {
        assertEquals("https://example.com/a", classifyClipboardText(" https://example.com/a "))
        assertEquals("x".repeat(80), classifyClipboardText("x".repeat(80)))
        assertNull(classifyClipboardText("hello"))
        assertNull(classifyClipboardText(null))
        assertNull(classifyClipboardText("  "))
    }
}
