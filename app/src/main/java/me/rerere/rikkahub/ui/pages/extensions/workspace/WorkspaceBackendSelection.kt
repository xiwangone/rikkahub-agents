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

/**
 * chroot 回退提示的文案资源：按真实回退原因分档，不再写死「辅助脚本缺失」。
 *
 * 原因来自 WorkspaceManager.lastFallbackReason（保存失败时也可能是异常消息，
 * 见 WorkspaceDetailVM.setShellBackend 的 `?: it.message`）：
 * - su 不可用：`su_not_accessible`、`su_unavailable: …`、`probe_unavailable: …`、
 *   以及异常消息里的 "su not accessible"；
 * - 辅助脚本缺失：`helper_scripts_missing`、`runner_unavailable: …`；
 * - 探测失败：`probe_failed(…)`、异常消息里的 "probe failed"。
 * 其余原因（原因不明、尚无工作区等）沿用原通用文案
 * [R.string.workspace_detail_chroot_fallback]；辅助脚本缺失那档也用它，
 * 其文本本身就是这一档，不另立同文字符串。
 */
internal fun chrootFallbackTextRes(reason: String?): Int {
    if (reason.isNullOrBlank()) return R.string.workspace_detail_chroot_fallback
    return when {
        reason == "su_not_accessible" ||
            reason.startsWith("su_unavailable") ||
            reason.startsWith("probe_unavailable") ||
            reason.contains("su not accessible", ignoreCase = true) ->
            R.string.workspace_detail_chroot_fallback_no_root
        reason == "helper_scripts_missing" ||
            reason.startsWith("runner_unavailable") ->
            R.string.workspace_detail_chroot_fallback
        reason.startsWith("probe_failed") ||
            reason.contains("probe failed", ignoreCase = true) ->
            R.string.workspace_detail_chroot_fallback_probe_failed
        else -> R.string.workspace_detail_chroot_fallback
    }
}
