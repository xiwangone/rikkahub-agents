package me.rerere.rikkahub.ui.pages.extensions.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 键栏粘滞修饰键（SHIFT/CTRL/ALT）作用于内置键：按 xterm 惯例改写序列。
 * 键栏直接把序列写进会话，不经过 TerminalView 的 KeyEvent，修饰只能在这里拼。
 */
class TerminalExtraKeyModifierTest {

    private fun keySequence(label: String): String =
        TERMINAL_KEYS_PAGES.flatten().flatten().first { it.label == label }.sequence

    private fun shift(label: String) =
        terminalExtraKeyModifiedSequence(keySequence(label), ctrl = false, alt = false, shift = true)

    @Test
    fun `no modifier keeps every builtin key unchanged`() {
        TERMINAL_KEYS_PAGES.flatten().flatten().forEach { key ->
            assertEquals(key.label, key.sequence, terminalExtraKeyModifiedSequence(key.sequence, false, false, false))
        }
    }

    @Test
    fun `shift tab is reverse tab`() {
        assertEquals("\u001B[Z", shift("TAB"))
    }

    @Test
    fun `shift arrows use CSI 1 semicolon 2`() {
        assertEquals("\u001B[1;2A", shift("↑"))
        assertEquals("\u001B[1;2B", shift("↓"))
        assertEquals("\u001B[1;2C", shift("→"))
        assertEquals("\u001B[1;2D", shift("←"))
    }

    @Test
    fun `shift home and end`() {
        assertEquals("\u001B[1;2H", shift("HOME"))
        assertEquals("\u001B[1;2F", shift("END"))
    }

    @Test
    fun `shift tilde keys append the modifier`() {
        assertEquals("\u001B[5;2~", shift("PgUp"))
        assertEquals("\u001B[6;2~", shift("PgDn"))
        assertEquals("\u001B[2;2~", shift("INS"))
        assertEquals("\u001B[3;2~", shift("DEL"))
        assertEquals("\u001B[15;2~", shift("F5"))
        assertEquals("\u001B[24;2~", shift("F12"))
    }

    @Test
    fun `shift F1 to F4 switch from SS3 to CSI`() {
        assertEquals("\u001B[1;2P", shift("F1"))
        assertEquals("\u001B[1;2Q", shift("F2"))
        assertEquals("\u001B[1;2R", shift("F3"))
        assertEquals("\u001B[1;2S", shift("F4"))
    }

    @Test
    fun `ctrl and alt combine into the xterm modifier`() {
        val up = keySequence("↑")
        assertEquals("\u001B[1;5A", terminalExtraKeyModifiedSequence(up, ctrl = true, alt = false, shift = false))
        assertEquals("\u001B[1;3A", terminalExtraKeyModifiedSequence(up, ctrl = false, alt = true, shift = false))
        assertEquals("\u001B[1;6A", terminalExtraKeyModifiedSequence(up, ctrl = true, alt = false, shift = true))
        assertEquals("\u001B[1;8A", terminalExtraKeyModifiedSequence(up, ctrl = true, alt = true, shift = true))
    }

    @Test
    fun `tab with alt gets an ESC prefix and ctrl leaves it alone`() {
        val tab = keySequence("TAB")
        assertEquals("\u001B\t", terminalExtraKeyModifiedSequence(tab, ctrl = false, alt = true, shift = false))
        assertEquals("\u001B\u001B[Z", terminalExtraKeyModifiedSequence(tab, ctrl = false, alt = true, shift = true))
        assertEquals("\t", terminalExtraKeyModifiedSequence(tab, ctrl = true, alt = false, shift = false))
    }

    @Test
    fun `control codes escape and symbols ignore modifiers`() {
        listOf("ESC", "⌃C", "⌃D", "⌃Z", "⌃L", ":", "/", "|", "~", "-").forEach { label ->
            val sequence = keySequence(label)
            assertEquals(label, sequence, terminalExtraKeyModifiedSequence(sequence, ctrl = true, alt = true, shift = true))
        }
    }
}
