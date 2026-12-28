package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertEquals
import org.junit.Test

class SshTerminalCdCommandTest {
    @Test
    fun posixCdQuotesPath() {
        assertEquals("cd '/root/work dir'", sshTerminalCdCommand("/root/work dir", false))
        assertEquals("cd '/root/it'\\''s'", sshTerminalCdCommand("/root/it's", false))
    }

    @Test
    fun windowsCdQuotesPath() {
        assertEquals(
            "Set-Location -LiteralPath 'C:\\work dir'",
            sshTerminalCdCommand("C:\\work dir", true),
        )
        assertEquals(
            "Set-Location -LiteralPath 'C:\\it''s'",
            sshTerminalCdCommand("C:\\it's", true),
        )
    }
}
