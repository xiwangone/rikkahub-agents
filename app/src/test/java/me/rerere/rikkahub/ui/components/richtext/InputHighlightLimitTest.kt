package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputHighlightLimitTest {
    @Test
    fun `empty input is not highlighted`() {
        assertFalse(shouldHighlightInput(0))
    }

    @Test
    fun `input within limit is highlighted`() {
        assertTrue(shouldHighlightInput(1))
        assertTrue(shouldHighlightInput(MAX_INPUT_HIGHLIGHT_LENGTH - 1))
    }

    @Test
    fun `input at limit is highlighted`() {
        assertTrue(shouldHighlightInput(MAX_INPUT_HIGHLIGHT_LENGTH))
    }

    @Test
    fun `input over limit falls back to plain text`() {
        assertFalse(shouldHighlightInput(MAX_INPUT_HIGHLIGHT_LENGTH + 1))
        assertFalse(shouldHighlightInput(Int.MAX_VALUE))
    }

    @Test
    fun `limit matches highlight cache cap`() {
        assertEquals(20_000, MAX_INPUT_HIGHLIGHT_LENGTH)
    }
}
