package me.rerere.rikkahub.ui.pages.extensions.workspace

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
}
