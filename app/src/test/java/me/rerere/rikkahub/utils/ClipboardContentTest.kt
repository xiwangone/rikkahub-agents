package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardContentTest {
    @Test
    fun `real text is returned as text including empty string`() {
        assertEquals(
            ClipboardContent.Text("hello"),
            classifyClipboardItem(hasItem = true, text = "hello", hasNonTextPayload = false),
        )
        assertEquals(
            ClipboardContent.Text(""),
            classifyClipboardItem(hasItem = true, text = "", hasNonTextPayload = false),
        )
    }

    @Test
    fun `no item is empty`() {
        assertEquals(
            ClipboardContent.Empty,
            classifyClipboardItem(hasItem = false, text = null, hasNonTextPayload = false),
        )
    }

    @Test
    fun `non-text payload is not reported as the string null`() {
        assertEquals(
            ClipboardContent.NonText,
            classifyClipboardItem(hasItem = true, text = null, hasNonTextPayload = true),
        )
    }

    @Test
    fun `item with neither text nor payload is empty`() {
        assertEquals(
            ClipboardContent.Empty,
            classifyClipboardItem(hasItem = true, text = null, hasNonTextPayload = false),
        )
    }
}
