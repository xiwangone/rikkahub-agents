package me.rerere.rikkahub.ui.pages.extensions.workspace

import android.app.Application
import com.termux.terminal.TerminalSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 建新标签时的状态变迁：已结束的旧标签不再占位。
 *
 * 认证失败后重输会反复建标签，旧标签只打 `finished` 标记不移除，
 * 不清掉会越攒越多。建新标签时把它们从可见状态里拿掉，调用方再停掉其 shell。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkspaceTerminalTabsTest {

    @Test
    fun `successful tab removes finished tabs and keeps active ones`() {
        val finished = tab(id = 1, number = 1, finished = true)
        val active = tab(id = 2, number = 2)
        val state = WorkspaceTerminalTabsState(
            tabs = listOf(finished, active),
            selectedTabId = 1,
            isCreating = true,
            errorMessage = "start failed",
        )

        val next = tab(id = 3, number = 3)
        val result = state.withSuccessfulTab(next)

        assertEquals(listOf(active, next), result.tabs)
        assertEquals(3L, result.selectedTabId)
        assertEquals(WorkspaceTerminalReadiness.Ready, result.readiness)
        assertFalse(result.isCreating)
        assertNull(result.errorMessage)
        assertEquals(4, result.nextTabNumber)
    }

    @Test
    fun `successful tab keeps all tabs when none finished`() {
        val first = tab(id = 1, number = 1)
        val state = WorkspaceTerminalTabsState(tabs = listOf(first), selectedTabId = 1)

        val next = tab(id = 2, number = 2)
        val result = state.withSuccessfulTab(next)

        assertEquals(listOf(first, next), result.tabs)
        assertEquals(2L, result.selectedTabId)
        assertTrue(result.tabs.none { it.finished })
    }

    @Test
    fun `successful tab on empty state selects the new tab`() {
        val next = tab(id = 1, number = 1)
        val result = WorkspaceTerminalTabsState().withSuccessfulTab(next)

        assertEquals(listOf(next), result.tabs)
        assertEquals(1L, result.selectedTabId)
        assertEquals(2, result.nextTabNumber)
    }

    /**
     * TerminalSession 的构造器只存字段、不起进程（进程在 initializeEmulator 里才建），
     * 所以单测里可以直接造一个出来；WorkspaceTerminalSessionClient 只要 Context 与回调。
     */
    private fun tab(id: Long, number: Int, finished: Boolean = false): WorkspaceTerminalTab {
        val context = RuntimeEnvironment.getApplication()
        val client = WorkspaceTerminalSessionClient(
            context = context,
            onTitleUpdated = {},
            onFinished = {},
        )
        val session = TerminalSession("/bin/sh", "/", emptyArray(), emptyArray(), 100, client)
        return WorkspaceTerminalTab(
            id = id,
            number = number,
            session = session,
            client = client,
            finished = finished,
        )
    }
}
