package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the terminal extra keys bar: F-key escape sequences (xterm),
 * page-stepping boundaries, arrow-cluster geometry, and the no-lost-keys guard.
 */
class TerminalExtraKeysBarTest {
    // F 键转义序列：逐个比对 xterm 标准值（核对来源见 TERMINAL_FUNCTION_KEY_SEQUENCES）。
    @Test
    fun `F1 sends SS3 P`() {
        assertEquals("\u001BOP", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F1"))
    }

    @Test
    fun `F2 sends SS3 Q`() {
        assertEquals("\u001BOQ", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F2"))
    }

    @Test
    fun `F3 sends SS3 R`() {
        assertEquals("\u001BOR", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F3"))
    }

    @Test
    fun `F4 sends SS3 S`() {
        assertEquals("\u001BOS", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F4"))
    }

    @Test
    fun `F5 sends CSI 15 tilde`() {
        assertEquals("\u001B[15~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F5"))
    }

    @Test
    fun `F6 sends CSI 17 tilde`() {
        assertEquals("\u001B[17~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F6"))
    }

    @Test
    fun `F7 sends CSI 18 tilde`() {
        assertEquals("\u001B[18~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F7"))
    }

    @Test
    fun `F8 sends CSI 19 tilde`() {
        assertEquals("\u001B[19~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F8"))
    }

    @Test
    fun `F9 sends CSI 20 tilde`() {
        assertEquals("\u001B[20~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F9"))
    }

    @Test
    fun `F10 sends CSI 21 tilde`() {
        assertEquals("\u001B[21~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F10"))
    }

    @Test
    fun `F11 sends CSI 23 tilde`() {
        assertEquals("\u001B[23~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F11"))
    }

    @Test
    fun `F12 sends CSI 24 tilde`() {
        assertEquals("\u001B[24~", TERMINAL_FUNCTION_KEY_SEQUENCES.getValue("F12"))
    }

    @Test
    fun `function key map holds all twelve keys`() {
        assertEquals(12, TERMINAL_FUNCTION_KEY_SEQUENCES.size)
        (1..12).forEach { n ->
            assertTrue(TERMINAL_FUNCTION_KEY_SEQUENCES.containsKey("F$n"))
        }
    }

    // 页切换边界：左滑进下一页、右滑回上一页，到边界时夹取，不回绕。
    @Test
    fun `right swipe on first page stays on first page`() {
        assertEquals(0, stepTerminalKeysPage(current = 0, forward = false))
    }

    @Test
    fun `left swipe on last page stays on last page`() {
        assertEquals(2, stepTerminalKeysPage(current = 2, forward = true))
    }

    @Test
    fun `left swipe from middle page advances one page`() {
        assertEquals(2, stepTerminalKeysPage(current = 1, forward = true))
    }

    @Test
    fun `right swipe from middle page goes back one page`() {
        assertEquals(0, stepTerminalKeysPage(current = 1, forward = false))
    }

    @Test
    fun `left swipe from first page advances to second page`() {
        assertEquals(1, stepTerminalKeysPage(current = 0, forward = true))
    }

    @Test
    fun `out of range page is clamped into range`() {
        assertEquals(2, stepTerminalKeysPage(current = 5, forward = true))
        assertEquals(0, stepTerminalKeysPage(current = -1, forward = false))
    }

    // 键位表结构：3 页，每页 2 行，每行 7 列。
    @Test
    fun `key table has three pages of two rows by seven columns`() {
        assertEquals(TERMINAL_KEYS_PAGE_COUNT, TERMINAL_KEYS_PAGES.size)
        assertEquals(3, TERMINAL_KEYS_PAGE_COUNT)
        TERMINAL_KEYS_PAGES.forEach { page ->
            assertEquals(2, page.size)
            page.forEach { row ->
                assertEquals(7, row.size)
            }
        }
    }

    // 箭头倒T：↑ 在第 1 行第 6 列（0 起第 5 列），正对第 2 行第 6 列的 ↓；
    // ←、→ 在 ↓ 两侧。
    @Test
    fun `arrow keys form an inverted T on the first page`() {
        val up = findKey(page = 0, label = "↑")
        val down = findKey(page = 0, label = "↓")
        val left = findKey(page = 0, label = "←")
        val right = findKey(page = 0, label = "→")
        assertEquals(0 to 5, up)
        assertEquals(1 to 5, down)
        assertEquals(1 to 4, left)
        assertEquals(1 to 6, right)
    }

    // 不丢键：重排前的全部键都在新键位表里；PgUp/PgDn 是新增的，也在表里。
    @Test
    fun `no existing key is lost in the new layout`() {
        val labels = allLabels()
        listOf(
            "ESC", "TAB", "CTRL", "ALT", "⌃C", "⌃D", "⌃L",
            "-", "/", "|", "←", "↓", "↑", "→", "HOME", "END",
        ).forEach { label ->
            assertTrue("missing key: $label", labels.contains(label))
        }
    }

    @Test
    fun `new PgUp and PgDn keys are present`() {
        val labels = allLabels()
        assertTrue(labels.contains("PgUp"))
        assertTrue(labels.contains("PgDn"))
    }

    @Test
    fun `new page keys send the expected sequences`() {
        val sequences = TERMINAL_KEYS_PAGES.flatten().flatten()
            .filter { it.action == TerminalExtraKeyAction.TEXT }
            .associateBy({ it.label }, { it.sequence })
        assertEquals("\u001B[5~", sequences.getValue("PgUp"))
        assertEquals("\u001B[6~", sequences.getValue("PgDn"))
        assertEquals("\u001B[2~", sequences.getValue("INS"))
        assertEquals("\u001B[3~", sequences.getValue("DEL"))
        assertEquals("\u001A", sequences.getValue("⌃Z"))
        assertEquals("\u000C", sequences.getValue("⌃L"))
    }

    // 键标签字号按长度分档：越长越小，8sp 是下限。
    @Test
    fun `one or two char labels keep default size`() {
        assertEquals(11.sp, terminalKeyLabelFontSize("↑"))
        assertEquals(11.sp, terminalKeyLabelFontSize("F1"))
        assertEquals(11.sp, terminalKeyLabelFontSize("⌃C"))
    }

    @Test
    fun `three or four char labels shrink one step`() {
        assertEquals(10.sp, terminalKeyLabelFontSize("ESC"))
        assertEquals(10.sp, terminalKeyLabelFontSize("CTRL"))
        assertEquals(10.sp, terminalKeyLabelFontSize("F10"))
        assertEquals(10.sp, terminalKeyLabelFontSize("PgUp"))
    }

    @Test
    fun `five or six char labels shrink two steps`() {
        assertEquals(9.sp, terminalKeyLabelFontSize("SHIFT"))
        assertEquals(9.sp, terminalKeyLabelFontSize("CADel"))
    }

    @Test
    fun `seven or more char labels bottom out at 8sp`() {
        assertEquals(8.sp, terminalKeyLabelFontSize("gitstatus"))
        assertEquals(8.sp, terminalKeyLabelFontSize("a-very-long-custom-label"))
    }

    @Test
    fun `every built-in key label stays within the size tiers`() {
        allLabels().forEach { label ->
            val size = terminalKeyLabelFontSize(label)
            assertTrue("label $label size $size out of range", size.value in 8f..11f)
        }
    }

    // 切页签恢复页码：存的页码夹取到当前总页数内，防自定义键删光后越界。
    @Test
    fun `restore page keeps saved page when in range`() {
        assertEquals(2, terminalKeyBarRestorePage(savedPage = 2, totalPages = 5))
        assertEquals(0, terminalKeyBarRestorePage(savedPage = 0, totalPages = 3))
    }

    @Test
    fun `restore page clamps saved page to last page`() {
        assertEquals(2, terminalKeyBarRestorePage(savedPage = 4, totalPages = 3))
        assertEquals(3, terminalKeyBarRestorePage(savedPage = 10, totalPages = 4))
    }

    @Test
    fun `restore page clamps negative saved page to first page`() {
        assertEquals(0, terminalKeyBarRestorePage(savedPage = -1, totalPages = 4))
    }

    private fun findKey(page: Int, label: String): Pair<Int, Int>? {
        TERMINAL_KEYS_PAGES[page].forEachIndexed { rowIndex, row ->
            row.forEachIndexed { colIndex, key ->
                if (key.label == label) return rowIndex to colIndex
            }
        }
        return null
    }

    private fun allLabels(): Set<String> =
        TERMINAL_KEYS_PAGES.flatten().flatten().map { it.label }.toSet()
}
