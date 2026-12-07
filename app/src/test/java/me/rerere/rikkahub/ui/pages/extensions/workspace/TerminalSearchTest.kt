package me.rerere.rikkahub.ui.pages.extensions.workspace

import com.termux.terminal.TerminalBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalSearchTest {

    @Test
    fun `multiple hits return all rows in order`() {
        val text = "first line\nerror here\nmiddle\nanother ERROR\nlast"
        assertEquals(listOf(-4, -2), findMatchRows(text, "error", 5))
    }

    @Test
    fun `matching ignores case on both sides`() {
        val text = "Error occurred\nno match\nERROR again"
        assertEquals(listOf(-2, 0), findMatchRows(text, "eRrOr", 2))
    }

    @Test
    fun `no match returns empty list`() {
        val text = "alpha\nbeta\ngamma"
        assertTrue(findMatchRows(text, "delta", 3).isEmpty())
    }

    @Test
    fun `blank query returns empty list`() {
        val text = "alpha\nbeta"
        assertTrue(findMatchRows(text, "   ", 2).isEmpty())
        assertTrue(findMatchRows(text, "", 2).isEmpty())
    }

    @Test
    fun `transcript offset shifts row numbers`() {
        // 5 行回滚 + 2 行当前屏：首行是 -5，屏内行是 0 起。
        val text = "hit\nplain\nhit\nplain\nhit\nplain\nhit"
        assertEquals(listOf(-5, -3, -1, 1), findMatchRows(text, "hit", 5))
    }

    @Test
    fun `empty text returns empty list`() {
        assertTrue(findMatchRows("", "x", 0).isEmpty())
    }

    @Test
    fun `zero transcript rows start at zero`() {
        val text = "one\ntwo hit\nthree"
        assertEquals(listOf(1), findMatchRows(text, "hit", 0))
    }

    @Test
    fun `step forward wraps at the end`() {
        assertEquals(0, stepSearchIndex(2, 1, 3))
        assertEquals(1, stepSearchIndex(0, 1, 3))
    }

    @Test
    fun `step backward wraps at the start`() {
        assertEquals(2, stepSearchIndex(0, -1, 3))
        assertEquals(1, stepSearchIndex(2, -1, 3))
    }

    @Test
    fun `step on empty list returns zero`() {
        assertEquals(0, stepSearchIndex(0, 1, 0))
    }

    @Test
    fun `step on single match stays put`() {
        assertEquals(0, stepSearchIndex(0, 1, 1))
        assertEquals(0, stepSearchIndex(0, -1, 1))
    }

    /** 回归：右边界用 Int.MAX_VALUE 时底部一行会被溢出吞掉，查找永远搜不到最新一行。 */
    @Test
    fun `reads bottom screen row`() {
        val buffer = TerminalBuffer(20, 30, 5)
        for (column in 0 until 20) buffer.blockSet(column, 4, 1, 1, 'Z'.code, 0)

        assertEquals("ZZZZZZZZZZZZZZZZZZZZ", readTerminalScreenText(buffer).split("\n").last())
    }

    /** 回滚区里的行也要读得到，且位置在屏内行之前。 */
    @Test
    fun `reads newest transcript row before screen rows`() {
        val buffer = TerminalBuffer(20, 30, 5)
        for (column in 0 until 20) buffer.blockSet(column, 0, 1, 1, 'Y'.code, 0)
        buffer.scrollDownOneLine(0, 4, 0)
        for (column in 0 until 20) buffer.blockSet(column, 4, 1, 1, 'Z'.code, 0)

        val lines = readTerminalScreenText(buffer).split("\n")
        assertEquals("YYYYYYYYYYYYYYYYYYYY", lines.first())
        assertEquals("ZZZZZZZZZZZZZZZZZZZZ", lines.last())
    }

    /** 回归：软换行行不能被拼进下一行，否则折行以下的匹配行号整体偏小。 */
    @Test
    fun `soft wrapped rows keep one line per screen row`() {
        val buffer = TerminalBuffer(10, 30, 5)
        // 第 0 行写满并标记软换行（长输出折到第 1 行），匹配在第 3 行。
        for (column in 0 until 10) buffer.blockSet(column, 0, 1, 1, 'L'.code, 0)
        buffer.setLineWrap(0)
        for (column in 0 until 4) buffer.blockSet(column, 1, 1, 1, 'W'.code, 0)
        for ((column, ch) in "hit".withIndex()) buffer.blockSet(column, 3, 1, 1, ch.code, 0)

        val text = readTerminalScreenText(buffer)
        assertEquals(5, text.split("\n").size)
        assertEquals(listOf(3), findMatchRows(text, "hit", buffer.activeTranscriptRows))
    }
}
