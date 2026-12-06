package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.datastore.decodePrefOrDefault
import me.rerere.rikkahub.data.model.TerminalCustomKey
import me.rerere.rikkahub.data.model.TerminalCustomKeyKind
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义键的纯逻辑：组合 → 转义序列映射、显示名、可见过滤、分页数、上下换位、存储编解码。
 *
 * 序列按 xterm 惯例拼（修饰键参数 mod = 1 + shift + 2*alt + 4*ctrl），
 * 无修饰键的 F 键/特殊键序列与内置键栏的表逐个比对，防两边漂移。
 */
class TerminalCustomKeysTest {

    private fun keyCombo(
        label: String = "test",
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        mainKey: String = "",
        enabled: Boolean = true,
    ) = TerminalCustomKey(
        label = label,
        kind = TerminalCustomKeyKind.KEY,
        ctrl = ctrl,
        alt = alt,
        shift = shift,
        mainKey = mainKey,
        enabled = enabled,
    )

    private fun keyText(
        label: String = "test",
        text: String = "",
        enabled: Boolean = true,
    ) = TerminalCustomKey(
        label = label,
        kind = TerminalCustomKeyKind.TEXT,
        text = text,
        enabled = enabled,
    )

    @Test
    fun `ctrl letter maps to control code`() {
        assertEquals("\u0003", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "C")))
        assertEquals("\u0004", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "D")))
        assertEquals("\u001A", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "Z")))
    }

    @Test
    fun `ctrl alt del is the documented example`() {
        assertEquals(
            "\u001B[3;7~",
            terminalCustomKeySendText(keyCombo(ctrl = true, alt = true, mainKey = "DEL")),
        )
    }

    @Test
    fun `plain letter sends lowercase`() {
        assertEquals("a", terminalCustomKeySendText(keyCombo(mainKey = "A")))
    }

    @Test
    fun `shift letter sends uppercase`() {
        assertEquals("A", terminalCustomKeySendText(keyCombo(shift = true, mainKey = "A")))
    }

    @Test
    fun `alt letter sends esc plus letter`() {
        assertEquals("\u001Ba", terminalCustomKeySendText(keyCombo(alt = true, mainKey = "A")))
        assertEquals("\u001BA", terminalCustomKeySendText(keyCombo(alt = true, shift = true, mainKey = "A")))
    }

    @Test
    fun `ctrl alt letter sends esc plus control code`() {
        assertEquals(
            "\u001B\u0003",
            terminalCustomKeySendText(keyCombo(ctrl = true, alt = true, mainKey = "C")),
        )
    }

    @Test
    fun `modified arrows use csi one semicolon mod`() {
        assertEquals("\u001B[1;5A", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "UP")))
        assertEquals("\u001B[1;3B", terminalCustomKeySendText(keyCombo(alt = true, mainKey = "DOWN")))
        assertEquals("\u001B[1;2C", terminalCustomKeySendText(keyCombo(shift = true, mainKey = "RIGHT")))
        assertEquals("\u001B[1;8D", terminalCustomKeySendText(keyCombo(ctrl = true, alt = true, shift = true, mainKey = "LEFT")))
    }

    @Test
    fun `modified home end pgup pgdn ins del use csi mod`() {
        assertEquals("\u001B[1;5H", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "HOME")))
        assertEquals("\u001B[1;5F", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "END")))
        assertEquals("\u001B[5;5~", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "PGUP")))
        assertEquals("\u001B[6;5~", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "PGDN")))
        assertEquals("\u001B[2;5~", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "INS")))
        assertEquals("\u001B[3;5~", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "DEL")))
    }

    @Test
    fun `shift f5 sends csi 15 semicolon 2`() {
        assertEquals("\u001B[15;2~", terminalCustomKeySendText(keyCombo(shift = true, mainKey = "F5")))
    }

    @Test
    fun `modified f1 uses ss3 one semicolon mod`() {
        assertEquals("\u001BO1;5P", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "F1")))
        assertEquals("\u001BO1;7S", terminalCustomKeySendText(keyCombo(ctrl = true, alt = true, mainKey = "F4")))
    }

    @Test
    fun `tab enter backspace space modifier forms`() {
        assertEquals("\u001B[Z", terminalCustomKeySendText(keyCombo(shift = true, mainKey = "TAB")))
        assertEquals("\u001B\t", terminalCustomKeySendText(keyCombo(alt = true, mainKey = "TAB")))
        assertEquals("\t", terminalCustomKeySendText(keyCombo(mainKey = "TAB")))
        assertEquals("\u001B\r", terminalCustomKeySendText(keyCombo(alt = true, mainKey = "ENTER")))
        assertEquals("\r", terminalCustomKeySendText(keyCombo(mainKey = "ENTER")))
        assertEquals("\u0008", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "BACKSPACE")))
        assertEquals("\u001B\u007F", terminalCustomKeySendText(keyCombo(alt = true, mainKey = "BACKSPACE")))
        assertEquals("\u007F", terminalCustomKeySendText(keyCombo(mainKey = "BACKSPACE")))
        assertEquals("\u0000", terminalCustomKeySendText(keyCombo(ctrl = true, mainKey = "SPACE")))
        assertEquals("\u001B ", terminalCustomKeySendText(keyCombo(alt = true, mainKey = "SPACE")))
        assertEquals(" ", terminalCustomKeySendText(keyCombo(mainKey = "SPACE")))
        assertEquals("\u001B", terminalCustomKeySendText(keyCombo(mainKey = "ESC")))
    }

    @Test
    fun `unmodified f keys match builtin function key table`() {
        TERMINAL_FUNCTION_KEY_SEQUENCES.forEach { (label, sequence) ->
            assertEquals(
                "F key $label drifted from builtin table",
                sequence,
                terminalCustomKeySendText(keyCombo(mainKey = label)),
            )
        }
    }

    @Test
    fun `unmodified special keys match builtin key bar table`() {
        val expected = mapOf(
            "ESC" to "\u001B",
            "TAB" to "\t",
            "INS" to "\u001B[2~",
            "DEL" to "\u001B[3~",
            "UP" to "\u001B[A",
            "DOWN" to "\u001B[B",
            "RIGHT" to "\u001B[C",
            "LEFT" to "\u001B[D",
            "HOME" to "\u001B[H",
            "END" to "\u001B[F",
            "PGUP" to "\u001B[5~",
            "PGDN" to "\u001B[6~",
        )
        expected.forEach { (mainKey, sequence) ->
            assertEquals(
                "special key $mainKey drifted from builtin table",
                sequence,
                terminalCustomKeySendText(keyCombo(mainKey = mainKey)),
            )
        }
    }

    @Test
    fun `key without main key sends nothing`() {
        assertNull(terminalCustomKeySendText(keyCombo(ctrl = true, alt = true)))
        assertNull(terminalCustomKeySendText(keyCombo(mainKey = "NOT_A_KEY")))
    }

    @Test
    fun `text key sends text plus newline verbatim`() {
        assertEquals(
            "git status\n",
            terminalCustomKeySendText(keyText(text = "git status")),
        )
        assertEquals(
            "echo \"a|b\"; ls $\n",
            terminalCustomKeySendText(keyText(text = "echo \"a|b\"; ls $")),
        )
    }

    @Test
    fun `blank text sends nothing`() {
        assertNull(terminalCustomKeySendText(keyText(text = "   ")))
    }

    @Test
    fun `key send text has no trailing newline`() {
        val sent = terminalCustomKeySendText(keyCombo(ctrl = true, alt = true, mainKey = "DEL"))
        assertTrue(sent != null && !sent.endsWith("\n"))
    }

    @Test
    fun `display shows combination name`() {
        assertEquals(
            "Ctrl+Alt+Del",
            terminalCustomKeyDisplay(keyCombo(ctrl = true, alt = true, mainKey = "DEL")),
        )
        assertEquals(
            "Shift+F5",
            terminalCustomKeyDisplay(keyCombo(shift = true, mainKey = "F5")),
        )
        assertEquals("A", terminalCustomKeyDisplay(keyCombo(mainKey = "A")))
        assertEquals("git status", terminalCustomKeyDisplay(keyText(text = "git status")))
    }

    @Test
    fun `visible filter keeps order and drops hidden`() {
        val keys = listOf(
            keyCombo(label = "a", mainKey = "A", enabled = true),
            keyCombo(label = "b", mainKey = "B", enabled = false),
            keyCombo(label = "c", mainKey = "C", enabled = true),
        )

        assertEquals(
            listOf("a", "c"),
            visibleTerminalCustomKeys(keys).map { it.label },
        )
    }

    @Test
    fun `visible filter drops invalid content but keeps it stored`() {
        val keys = listOf(
            keyCombo(label = "good", mainKey = "A", enabled = true),
            keyCombo(label = "broken", mainKey = "NOT_A_KEY", enabled = true),
            keyText(label = "blank", text = "   ", enabled = true),
        )

        assertEquals(
            listOf("good"),
            visibleTerminalCustomKeys(keys).map { it.label },
        )
    }

    @Test
    fun `custom page count rounds up per fourteen`() {
        assertEquals(0, terminalCustomKeysPageCount(0))
        assertEquals(1, terminalCustomKeysPageCount(1))
        assertEquals(1, terminalCustomKeysPageCount(14))
        assertEquals(2, terminalCustomKeysPageCount(15))
        assertEquals(2, terminalCustomKeysPageCount(28))
        assertEquals(3, terminalCustomKeysPageCount(29))
    }

    @Test
    fun `swap adjacent works for custom keys`() {
        val keys = listOf(
            keyCombo(label = "a", mainKey = "A"),
            keyCombo(label = "b", mainKey = "B"),
            keyCombo(label = "c", mainKey = "C"),
        )

        assertEquals(listOf("b", "a", "c"), keys.swapAdjacent(0, 1).map { it.label })
        assertEquals(keys, keys.swapAdjacent(0, 3))
    }

    @Test
    fun `storage json round-trip keeps all fields`() {
        val keys = listOf(
            keyCombo(label = "del", ctrl = true, alt = true, mainKey = "DEL"),
            keyText(label = "status", text = "git status", enabled = false),
        )
        val raw = JsonInstant.encodeToString(keys)

        val decoded = decodePrefOrDefault<List<TerminalCustomKey>>(raw, emptyList())

        assertEquals(keys, decoded)
    }

    @Test
    fun `storage json round-trip keeps empty list`() {
        val raw = JsonInstant.encodeToString<List<TerminalCustomKey>>(emptyList())

        val decoded = decodePrefOrDefault<List<TerminalCustomKey>>(raw, emptyList())

        assertEquals(emptyList<TerminalCustomKey>(), decoded)
    }

    @Test
    fun `missing storage falls back to empty list`() {
        assertEquals(
            emptyList<TerminalCustomKey>(),
            decodePrefOrDefault<List<TerminalCustomKey>>(null, emptyList()),
        )
    }

    @Test
    fun `malformed stored value propagates instead of silently resetting`() {
        val failure = runCatching {
            decodePrefOrDefault<List<TerminalCustomKey>>("not json", emptyList())
        }

        assertTrue(failure.isFailure)
    }
}
