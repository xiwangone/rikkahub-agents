package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.R
import me.rerere.workspace.WorkspaceShellBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [backendSwitchNeedsConfirmation] 与 [backendDescriptionRes] 的覆盖：
 * 分段按钮切后端时的确认规则与选中项说明映射。
 */
class WorkspaceBackendSelectionTest {

    @Test
    fun `each backend maps to its own description string`() {
        assertEquals(
            R.string.workspace_detail_backend_proot_desc,
            backendDescriptionRes(WorkspaceShellBackend.PROOT),
        )
        assertEquals(
            R.string.workspace_detail_backend_root_chroot_desc,
            backendDescriptionRes(WorkspaceShellBackend.ROOT_CHROOT),
        )
        assertEquals(
            R.string.workspace_detail_backend_disabled_desc,
            backendDescriptionRes(WorkspaceShellBackend.DISABLED),
        )
    }

    @Test
    fun `switching to root chroot from another backend needs confirmation`() {
        assertTrue(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.PROOT,
                WorkspaceShellBackend.ROOT_CHROOT,
            ),
        )
        assertTrue(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.DISABLED,
                WorkspaceShellBackend.ROOT_CHROOT,
            ),
        )
    }

    @Test
    fun `already on root chroot needs no confirmation`() {
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.ROOT_CHROOT,
                WorkspaceShellBackend.ROOT_CHROOT,
            ),
        )
    }

    @Test
    fun `switching to proot or disabled needs no confirmation`() {
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.ROOT_CHROOT,
                WorkspaceShellBackend.PROOT,
            ),
        )
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.ROOT_CHROOT,
                WorkspaceShellBackend.DISABLED,
            ),
        )
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.PROOT,
                WorkspaceShellBackend.DISABLED,
            ),
        )
        assertFalse(
            backendSwitchNeedsConfirmation(
                WorkspaceShellBackend.PROOT,
                WorkspaceShellBackend.PROOT,
            ),
        )
    }
}
