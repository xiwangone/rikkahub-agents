package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.R
import me.rerere.workspace.WorkspaceShellBackend

/**
 * 切换 Shell 后端前是否需要先弹确认：仅从非 chroot 切到 root chroot 时弹确认，
 * 其余切换直接执行。
 */
internal fun backendSwitchNeedsConfirmation(
    current: WorkspaceShellBackend,
    target: WorkspaceShellBackend,
): Boolean = target == WorkspaceShellBackend.ROOT_CHROOT && current != WorkspaceShellBackend.ROOT_CHROOT

/** 后端对应的说明文案资源。 */
internal fun backendDescriptionRes(backend: WorkspaceShellBackend): Int =
    when (backend) {
        WorkspaceShellBackend.PROOT -> R.string.workspace_detail_backend_proot_desc
        WorkspaceShellBackend.ROOT_CHROOT -> R.string.workspace_detail_backend_root_chroot_desc
        WorkspaceShellBackend.DISABLED -> R.string.workspace_detail_backend_disabled_desc
    }
