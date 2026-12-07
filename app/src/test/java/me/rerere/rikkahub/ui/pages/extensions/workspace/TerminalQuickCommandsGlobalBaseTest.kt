package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.model.TerminalQuickCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 管理页「全局默认」套的编辑起点：从未设置时固定 POSIX 预设，不随当前连接平台变，
 * 免得在 Windows 工作区里改一下就把 PowerShell 那套写成所有工作区的全局默认。
 */
class TerminalQuickCommandsGlobalBaseTest {

    @Test
    fun `unset global default starts from the posix preset`() {
        assertEquals(TERMINAL_QUICK_COMMANDS_POSIX, globalTerminalQuickCommandsEditBase(null))
    }

    @Test
    fun `unset global default never starts from the windows preset`() {
        val base = globalTerminalQuickCommandsEditBase(null)
        assertTrue(base.none { it in TERMINAL_QUICK_COMMANDS_WINDOWS })
    }

    @Test
    fun `saved global default is used as is including an empty list`() {
        val saved = listOf(TerminalQuickCommand("htop", "htop"))
        assertEquals(saved, globalTerminalQuickCommandsEditBase(saved))
        assertEquals(emptyList<TerminalQuickCommand>(), globalTerminalQuickCommandsEditBase(emptyList()))
    }
}
