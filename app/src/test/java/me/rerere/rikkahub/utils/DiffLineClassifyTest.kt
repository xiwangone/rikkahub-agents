package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Test

/** diff 行分类：hunk 体内 `+++foo`/`---foo` 是增删行不是文件头，多文件 diff 同样成立。 */
class DiffLineClassifyTest {

    private val diff = """
        --- a/file.txt
        +++ b/file.txt
        @@ -1,2 +1,2 @@
         context
        ---foo
        +++foo
    """.trimIndent()

    @Test
    fun `plus plus content lines count as additions`() {
        assertEquals(1 to 1, diffLineCounts(diff))
    }

    @Test
    fun `added lines keep plus plus content`() {
        assertEquals(listOf("++foo"), diffAddedLines(diff))
    }

    @Test
    fun `file headers are not counted`() {
        val headerOnly = "--- a/x\n+++ b/x\n@@ -1 +1 @@\n-old\n+new"
        assertEquals(1 to 1, diffLineCounts(headerOnly))
    }

    @Test
    fun `second file header after hunk is still a header`() {
        val multi = diff + "\n--- a/other.txt\n+++ b/other.txt\n@@ -1 +1 @@\n-a\n+b"
        assertEquals(2 to 2, diffLineCounts(multi))
    }

    @Test
    fun `fragment without hunk header keeps prefix counting`() {
        assertEquals(1 to 1, diffLineCounts("-old\n+new"))
        assertEquals(0 to 0, diffLineCounts("--- a/x\n+++ b/x"))
    }

    @Test
    fun `classify marks header and hunk kinds`() {
        val kinds = classifyDiffLines(diff).map { it.second }
        assertEquals(
            listOf(
                DiffLineKind.HEADER,
                DiffLineKind.HEADER,
                DiffLineKind.HUNK,
                DiffLineKind.CONTEXT,
                DiffLineKind.REMOVED,
                DiffLineKind.ADDED,
            ),
            kinds,
        )
    }
}
