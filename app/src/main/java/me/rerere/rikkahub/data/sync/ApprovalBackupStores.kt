package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.automation.ExternalAutomationConfig
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.network.CleartextApprovalStore
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences

private const val TAG = "ApprovalBackupStores"

/**
 * 授权类独立 DataStore 的备份适配：工具授权、明文放行主机、外部自动化受信包。
 *
 * 三个存储同属「用户显式授予的信任」，导出/恢复口径一致，收在一处避免
 * 逻辑备份与启动写回各拼一遍字段、日后加授权存储时漏改一端。
 */
class ApprovalBackupStores(
    private val toolApprovalPreferences: ToolApprovalPreferences,
    private val cleartextApprovalStore: CleartextApprovalStore,
    private val externalAutomationConfig: ExternalAutomationConfig,
) {
    suspend fun collect(): ToolApprovalsBackup {
        val (alwaysAllow, globalYolo) = toolApprovalPreferences.snapshot()
        return ToolApprovalsBackup(
            alwaysAllowToolNames = alwaysAllow.toList(),
            globalAutoApproveYolo = globalYolo,
            cleartextAlwaysHosts = cleartextApprovalStore.currentAlways().toList(),
            externalAutomationEnabled = externalAutomationConfig.isEnabled(),
            externalAutomationTrustedPackages = externalAutomationConfig.trustedPackages().toList(),
        ).sanitized()
    }

    /** 整份替换三个授权存储（恢复语义：以包内授权为准，不与本机合并）。 */
    suspend fun restore(approvals: ToolApprovalsBackup) {
        toolApprovalPreferences.restoreAll(
            approvals.alwaysAllowToolNames.toSet(),
            approvals.globalAutoApproveYolo,
        )
        cleartextApprovalStore.restoreAlways(approvals.cleartextAlwaysHosts.toSet())
        externalAutomationConfig.restoreAll(
            approvals.externalAutomationEnabled,
            approvals.externalAutomationTrustedPackages.toSet(),
        )
        AppLog.i(
            TAG,
            "tool approvals restored: alwaysAllow=${approvals.alwaysAllowToolNames.size} " +
                "yolo=${approvals.globalAutoApproveYolo}",
        )
    }
}
