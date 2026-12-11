package me.rerere.rikkahub.ui.pages.assistant.detail

import org.junit.Assert.assertEquals
import org.junit.Test

/** Tool name draft splitting: comma, newline, space and tab separate names. */
class ToolNameListEditorDialogTest {

    @Test
    fun parseToolNameDraftSplitsTrimsAndDeduplicates() {
        assertEquals(
            listOf("read_file", "list_files", "search"),
            parseToolNameDraft("read_file, list_files\nsearch\tread_file"),
        )
        assertEquals(
            listOf("read_file", "list_files"),
            parseToolNameDraft("  read_file   list_files  "),
        )
    }

    @Test
    fun parseToolNameDraftEmptyInputYieldsEmptyList() {
        assertEquals("empty input", emptyList<String>(), parseToolNameDraft(""))
        assertEquals("blank input", emptyList<String>(), parseToolNameDraft("   "))
        assertEquals("separators only", emptyList<String>(), parseToolNameDraft(", ,\n\t "))
    }

    @Test
    fun parseToolNameDraftKeepsMalformedNamesUnchanged() {
        // Only the four separators split; other punctuation stays inside a name,
        // including a fullwidth comma, which is not a separator here.
        assertEquals(
            listOf("read-file", "a\uFF0Cb"),
            parseToolNameDraft("read-file, a\uFF0Cb"),
        )
    }
}
