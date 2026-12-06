package me.rerere.rikkahub.ui.pages.extensions.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for the workspace terminal tab title: the tab number goes first
 * on multi-tab titles so it survives end-ellipsis, and the fallbacks keep
 * working when the workspace name is not loaded yet.
 */
class WorkspaceTerminalTabTitleTest {

    @Test
    fun `first tab shows workspace name and terminal word`() {
        assertEquals(
            "uitest-ssh 终端",
            workspaceTerminalTabTitle(
                workspaceName = "uitest-ssh",
                shellTitle = null,
                tabNumber = 1,
                terminalWord = "终端",
                fallbackDescription = "终端 1",
            ),
        )
    }

    @Test
    fun `second tab puts the number first so ellipsis keeps it`() {
        assertEquals(
            "2 · uitest-ssh 终端",
            workspaceTerminalTabTitle(
                workspaceName = "uitest-ssh",
                shellTitle = null,
                tabNumber = 2,
                terminalWord = "终端",
                fallbackDescription = "终端 2",
            ),
        )
    }

    @Test
    fun `blank workspace name falls back to shell title`() {
        assertEquals(
            "root@localhost:/workspace",
            workspaceTerminalTabTitle(
                workspaceName = "   ",
                shellTitle = "root@localhost:/workspace",
                tabNumber = 1,
                terminalWord = "终端",
                fallbackDescription = "终端 1",
            ),
        )
    }

    @Test
    fun `missing name and shell title fall back to tab description`() {
        assertEquals(
            "终端 2",
            workspaceTerminalTabTitle(
                workspaceName = null,
                shellTitle = null,
                tabNumber = 2,
                terminalWord = "终端",
                fallbackDescription = "终端 2",
            ),
        )
    }

    @Test
    fun `blank shell title falls back to tab description`() {
        assertEquals(
            "终端 1",
            workspaceTerminalTabTitle(
                workspaceName = null,
                shellTitle = "",
                tabNumber = 1,
                terminalWord = "终端",
                fallbackDescription = "终端 1",
            ),
        )
    }
}
