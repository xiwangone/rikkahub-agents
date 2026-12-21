package me.rerere.rikkahub.data.vault

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.db.entity.VaultAuditDefaults
import me.rerere.rikkahub.data.db.entity.VaultAuditLogEntity
import me.rerere.rikkahub.data.log.AppLog

/**
 * Audit-log extensions of the credential repository: recording use,
 * retention trimming, and read-only audit queries.
 */

// ── 密钥使用审计 ──────────────────────────────────────────────

/**
 * 记录一次密钥调用（查看/导出/备份）。
 * 写入后执行双上限清理：超 30 天先删，仍超 500 条则 trim。
 *
 * 审计写是尽力而为：审计库 / DataStore 出错不能把一次本已成功的取凭证
 * 变成失败（解析器只关心解析结果）。失败记一条警告日志，不抛异常；
 * 取消（[CancellationException]）原样上抛。
 */
suspend fun CredentialVaultRepository.logAccess(credentialName: String, caller: String, action: String, outcome: String? = null) {
    val action = VaultFinalHelpers.encodeAction(action, outcome)
    runCatching {
        // 归属维度：生成链路经协程上下文透传（AuditContext），零调用方变更；后台任务无会话则为空
        val ctx = coroutineContext[AuditContext]
        val now = System.currentTimeMillis()
        // 聚合：**机械取用**（provider 取 key 等，见 [VaultAuditDefaults.ROLLUP_ACTIONS]）在窗口内重复
        // 只计次、不插新行 —— 否则每次请求一条，会把审计表刷满并挤掉事件性记录（导出/注入/删除…）。
        // 事件性动作不聚合：必须能回答“哪一次、什么时候”。
        val rollupMinutes =
            if ("$caller/$action" in VaultAuditDefaults.ROLLUP_ACTIONS) vaultPreferences.auditRollupMinutes.first() else 0
        auditWriteMutex.withLock {
            val target = if (rollupMinutes > 0) {
                auditDao.findRollupTarget(
                    credentialName = credentialName,
                    caller = caller,
                    action = action,
                    conversationId = ctx?.conversationId,
                    sinceMs = now - rollupMinutes * 60_000L,
                )
            } else {
                null
            }
            if (target != null) {
                auditDao.bumpCount(target.id, now)
            } else {
                auditDao.insert(
                    VaultAuditLogEntity(
                        credentialName = credentialName,
                        caller = caller,
                        action = action,
                        conversationId = ctx?.conversationId,
                        modelId = ctx?.modelId,
                        assistantId = ctx?.assistantId,
                        source = ctx?.source,
                        tsMs = now,
                    )
                )
            }
        }
        val retentionDays = vaultPreferences.auditRetentionDays.first()
        val cutoff = System.currentTimeMillis() - retentionDays * 24L * 60 * 60 * 1000
        auditDao.deleteOlderThan(cutoff, VaultAuditDefaults.PROTECTED_ACTIONS)
        val cap = vaultPreferences.auditCap.first()
        if (auditDao.count() > cap) {
            auditDao.trimTo(cap, VaultAuditDefaults.PROTECTED_ACTIONS)
        }
    }.onFailure { e ->
        if (e is CancellationException) throw e
        AppLog.w("VaultAudit", "logAccess failed for $credentialName/$action", e)
    }
}

/** 最近审计记录（默认 100 条）。 */
suspend fun CredentialVaultRepository.recentAudit(limit: Int = 100): List<VaultAuditLogEntity> =
    auditDao.getRecent(limit)

/**
 * 只读查询（`diagnostics kind=audit` 用）：按凭证/动作/时间窗口过滤。
 *
 * 只回**元数据行**（凭证名/caller/action/次数/时间/归属），**永不回凭证明文或密文**。
 */
suspend fun CredentialVaultRepository.queryAudit(
    credential: String = "",
    action: String = "",
    sinceMs: Long = 0L,
    limit: Int = 50,
): List<VaultAuditLogEntity> =
    auditDao.queryAudit(credential.trim(), action.trim(), sinceMs, limit.coerceIn(1, 200))

/**
 * 清空审计记录，并留下一条**回执**。
 *
 * 清空这个动作本身必须留痕：否则“谁在什么时候抹掉了记录”无从查起，
 * 审计就成了可一键销毁的形式。回执以 [AUDIT_CLEAR_RECEIPT] 作占位名，
 * 不与真实凭证混同。
 */
suspend fun CredentialVaultRepository.clearAudit() {
    auditDao.clearAll()
    auditDao.insert(
        VaultAuditLogEntity(
            credentialName = AUDIT_CLEAR_RECEIPT,
            caller = "manual",
            action = "audit_cleared",
        )
    )
}
