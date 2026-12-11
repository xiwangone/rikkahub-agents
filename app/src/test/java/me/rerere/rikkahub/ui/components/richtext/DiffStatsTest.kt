package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Test

/** Unified diff line counting: file headers and non +/- lines never count. */
class DiffStatsTest {

    @Test
    fun parseDiffStatsCountsAdditionsAndDeletions() {
        val diff =
            """
            --- a/file.txt
            +++ b/file.txt
            @@ -1,3 +1,3 @@
             context
            -old line
            +new line
            +another line
            """.trimIndent()
        assertEquals(DiffStats(additions = 2, deletions = 1), parseDiffStats(diff))
    }

    @Test
    fun parseDiffStatsEmptyAndMalformedInputCountsNothing() {
        assertEquals("empty diff", DiffStats(0, 0), parseDiffStats(""))
        assertEquals("blank lines only", DiffStats(0, 0), parseDiffStats("\n\n  \n"))
        // Malformed lines: leading space before the marker, hunk headers, plain text.
        assertEquals(
            "malformed lines are not counted",
            DiffStats(0, 0),
            parseDiffStats(" +not an addition\n -not a deletion\n@@ -1 +1 @@\nplain text"),
        )
    }

    @Test
    fun parseDiffStatsSkipsFileHeadersOnly() {
        // ---/+++ headers are skipped, but shorter ++/-- lines are real content lines.
        assertEquals(DiffStats(0, 0), parseDiffStats("--- a/file.txt\n+++ b/file.txt"))
        assertEquals(DiffStats(1, 1), parseDiffStats("++\n--"))
    }
}
