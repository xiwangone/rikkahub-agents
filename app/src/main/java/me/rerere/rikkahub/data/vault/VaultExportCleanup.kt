package me.rerere.rikkahub.data.vault

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.java.KoinJavaComponent.getKoin

/**
 * 明文导出文件的到期清理：`vault_export_env` / `vault_export_loadcreds` 写出的
 * 明文文件在 TTL 到期后自动删除（默认 4 小时；`ttl_hours=0` = 保留，不登记）。
 *
 * 只在本进程内计时：进程结束/被杀后计时器丢失，文件留到下一次导出覆盖同一路径
 * 或用户手动删。删除失败写日志（路径 + 原因），不静默当作删掉。
 */
internal object VaultExportCleanup {
    private const val TAG = "VaultExportCleanup"
    private const val DEFAULT_TTL_HOURS = 4

    private data class Entry(
        val workspaceId: String,
        val relativePath: String,
        val expiresAtMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 未传 ttl_hours 时使用的默认存活小时数。 */
    fun defaultTtlHours(): Int = DEFAULT_TTL_HOURS

    /**
     * 登记到期清理；只在给了正 TTL（有 expiresAtMs）时生效。
     * 抽成函数让调用方少两个分支（工具函数已经接近圈复杂度上限）。
     */
    fun registerIfTtl(workspaceId: String, relativePath: String, ttlHours: Int, expiresAtMs: Long?) {
        if (ttlHours > 0 && expiresAtMs != null) register(workspaceId, relativePath, expiresAtMs)
    }

    private fun register(workspaceId: String, relativePath: String, expiresAtMs: Long) {
        val key = "$workspaceId::$relativePath"
        entries[key] = Entry(workspaceId, relativePath, expiresAtMs)
        scope.launch {
            delay((expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0))
            val current = entries[key] ?: return@launch
            // 同一路径被重新导出后旧计时器作废（新到期时间不同）。
            if (current.expiresAtMs != expiresAtMs) return@launch
            entries.remove(key)
            deleteExport(current)
        }
    }

    /**
     * 会话结束 / 清空会话上下文时调用：未到期的导出也立即删除（TTL 只是兜底）。
     * 这里不区分会话：会话结束就是「不再用它了」，剩下的靠 TTL 也守不住。
     */
    fun clearAll() {
        val snapshot = entries.values.toList()
        entries.clear()
        if (snapshot.isEmpty()) return
        scope.launch { snapshot.forEach { deleteExport(it) } }
    }

    private suspend fun deleteExport(entry: Entry) {
        val repository = runCatching { getKoin().get<WorkspaceRepository>() }.getOrNull()
        if (repository == null) {
            AppLog.w(TAG, "cleanup skipped (repository unavailable): ${entry.relativePath}")
            return
        }
        val deleted =
            runCatching {
                repository.deleteFile(
                    entry.workspaceId,
                    WorkspaceStorageArea.FILES,
                    entry.relativePath,
                    recursive = false,
                )
            }.onFailure {
                if (it is CancellationException) throw it
                AppLog.w(TAG, "cleanup error for ${entry.relativePath}", it)
            }.getOrNull()
        if (deleted != true) {
            AppLog.w(
                TAG,
                "plaintext export cleanup failed: ${entry.relativePath} (workspace ${entry.workspaceId})",
            )
        }
    }
}
