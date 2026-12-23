package me.rerere.rikkahub.data.sync

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.ProviderCredentialCipher
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.SshHostEntity
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import java.io.File

@Serializable
private data class PendingLogicalPayload(
    val version: Int = 1,
    val entries: Map<String, String> = emptyMap(),
)

/**
 * 逻辑段挂起写回。
 *
 * 为什么不能恢复时立刻写：数据库恢复是把新库**挂起**到下次启动前安装（`PendingDatabaseRestore`），
 * 若此刻往当前库里写凭证，下次启动会被挂起的新库覆盖 —— 这正是「迁移包恢复后凭证全空」的根因。
 *
 * 因此逻辑段（凭证/提供商/SSH/定时任务）只**暂存**到这里，等 Application 安装完新库、Room 打开后，
 * 再用本机 Keystore 重新加密写回。暂存的也是 Keystore 密文，明文不落盘。
 */
object PendingLogicalApply {
    private const val TAG = "PendingLogicalApply"
    private const val ROOT = "pending-logical-apply"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 包内可应用的段名（MANIFEST 等元数据不参加暂存）。 */
    private val sectionNames: Set<String> =
        setOf(
            "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.PROVIDERS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.SSH_HOSTS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.SCHEDULED_JOBS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.TOOL_APPROVALS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}",
        )

    /** 恢复阶段调用：只暂存，不写库。 */
    fun stage(context: Context, entries: Map<String, String>) {
        val payloadEntries = entries.filterKeys { it in sectionNames }
        if (payloadEntries.isEmpty()) return
        val dir = File(context.noBackupFilesDir, ROOT)
        val target = File(dir, "payload.enc")
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create logical restore staging" }
        val encrypted =
            ProviderCredentialCipher.encrypt(
                json.encodeToString(PendingLogicalPayload(entries = payloadEntries)),
            )
        val temp = File(dir, "payload.tmp")
        temp.writeText(encrypted)
        // 先写好新暂存再覆盖旧的：加密/写盘失败时旧暂存仍在，不会把上一次成功暂存的逻辑段一起毁掉。
        // 连续两次导入时覆盖旧暂存（新包为准），而不是抛错 —— 抛错会留下「库已挂起、逻辑段未暂存」的半状态。
        // Android rename(2) 原子替换已存在目标；只有 rename 本身不支持覆盖时才删旧重试一次。
        if (!temp.renameTo(target)) {
            AppLog.w(TAG, "stage: replacing previously staged payload")
            target.delete()
            check(temp.renameTo(target)) { "Cannot stage logical restore" }
        }
        AppLog.i(TAG, "stage: ${payloadEntries.size} section(s)")
    }

    /** 丢弃已暂存的逻辑段（含写了一半的临时文件），恢复失败回滚时用。 */
    fun discardStaged(context: Context) {
        val dir = File(context.noBackupFilesDir, ROOT)
        File(dir, "payload.enc").takeIf { it.exists() }?.delete()
        File(dir, "payload.tmp").takeIf { it.exists() }?.delete()
    }

    /** 启动写回结果：区分「没有待写回」「写回失败（暂存仍在，下次重试）」与「解不开（已归档保留）」。 */
    enum class Outcome { NONE, APPLIED, FAILED, UNDECRYPTABLE }

    /** Application 启动时调用（Room 已打开）：重新加密写回，成功后清理暂存。 */
    suspend fun applyPending(
        context: Context,
        settingsStore: SettingsStore,
        vaultRepository: CredentialVaultRepository,
        sshHostRepository: SshHostRepository,
        scheduledJobRepository: ScheduledJobRepository,
        approvalBackupStores: ApprovalBackupStores,
        appConfigBackupStores: AppConfigBackupStores,
    ): Outcome {
        val dir = File(context.noBackupFilesDir, ROOT)
        val file = File(dir, "payload.enc")
        if (!file.isFile) return Outcome.NONE
        val payload =
            runCatching { ProviderCredentialCipher.decrypt(file.readText()) }
                .getOrNull()
                ?.let { plain -> runCatching { json.decodeFromString<PendingLogicalPayload>(plain) }.getOrNull() }
        if (payload == null) {
            // 解不开不等于可以丢：暂存是逻辑域恢复的唯一副本。改名归档保留（不删），
            // 并单独返回 UNDECRYPTABLE，让上层提示"已保留，请重新导入"，
            // 而不是弹"下次启动重试"（那份文件已经没了，不可能再重试）。
            val archive = File(dir, "payload.undecryptable-${System.currentTimeMillis()}.enc")
            val moved = runCatching { file.renameTo(archive) }.getOrDefault(false)
            AppLog.w(
                TAG,
                if (moved) {
                    "applyPending: cannot decrypt staged payload (Keystore lost?); kept at ${archive.name}"
                } else {
                    "applyPending: cannot decrypt staged payload (Keystore lost?); kept at ${file.name}"
                },
            )
            return Outcome.UNDECRYPTABLE
        }
        val result =
            runCatching {
                apply(
                    payload,
                    settingsStore,
                    vaultRepository,
                    sshHostRepository,
                    scheduledJobRepository,
                    approvalBackupStores,
                    appConfigBackupStores,
                )
            }
                .onFailure { if (it is CancellationException) throw it }
        // apply() returns the section keys that failed (empty = all applied).
        // A partial failure used to keep the whole payload, so every launch
        // re-applied the successful sections too: providers were reset to the
        // backup snapshot and deleted SSH hosts / scheduled jobs came back.
        // Only the failed sections are kept now; the applied ones stay applied.
        val failedKeys = result.getOrNull()?.first
        val replacements = result.getOrNull()?.second ?: emptyMap()
        return if (result.isSuccess && failedKeys != null) {
            if (failedKeys.isEmpty()) {
                // 只有全部写回成功才删暂存；失败时保留，下次启动再试（各段都是幂等 upsert）
                removeStagedPayload(dir, file)
                AppLog.i(TAG, "applyPending: applied ${payload.entries.size} section(s)")
                Outcome.APPLIED
            } else {
                val narrowed = rewriteFailedOnly(dir, file, payload, failedKeys, replacements)
                // Partial failure is a normal path (sections report failure by
                // returning their keys, not by throwing), so no throwable is logged.
                AppLog.w(
                    TAG,
                    "applyPending: ${failedKeys.size} section(s) failed, " +
                        if (narrowed) {
                            "keeping only failed sections for next launch"
                        } else {
                            "keeping staged payload for next launch"
                        },
                )
                Outcome.FAILED
            }
        } else {
            AppLog.w(
                TAG,
                "applyPending: failed, keeping staged payload for next launch",
                // exceptionOrNull() 是 Throwable?，而 AppLog.w 的三参数重载要非空 —— 显式兜底，
                // 避免「失败但没异常」这种理论上不成立的情况直接把日志调用变成编译错。
                result.exceptionOrNull() ?: IllegalStateException("applyPending failed (no exception recorded)"),
            )
            Outcome.FAILED
        }
    }

    /**
     * Rewrite the staged payload so it contains only the failed sections. The
     * replacement is written to a temp file first and renamed over the original,
     * so a failure mid-write leaves the original payload intact.
     */
    /**
     * Removes the staged payload after a successful apply. A failed delete must
     * not pass silently: a leftover staged payload is re-applied on next launch
     * (providers reset, deleted hosts back). When the directory cannot be removed,
     * deleting `payload.enc` alone still stops the replay — the entry point keys
     * off its existence (no file means [Outcome.NONE]).
     */
    private fun removeStagedPayload(dir: File, file: File) {
        if (dir.deleteRecursively()) return
        AppLog.e(TAG, "applyPending: could not remove staged payload dir ${dir.absolutePath}")
        if (file.exists() && !file.delete()) {
            AppLog.e(TAG, "applyPending: could not remove staged payload ${file.absolutePath}; it will be re-applied on next launch")
        }
    }

    private fun rewriteFailedOnly(
        dir: File,
        file: File,
        payload: PendingLogicalPayload,
        failedKeys: Set<String>,
        replacements: Map<String, String> = emptyMap(),
    ): Boolean {
        // A partially applied section keeps only its unapplied remainder
        // (replacement body), not the whole original section.
        val remaining = payload.entries.filterKeys { it in failedKeys }
            .mapValues { (key, raw) -> replacements[key] ?: raw }
        if (remaining.isEmpty()) return false
        return runCatching {
            val encrypted =
                ProviderCredentialCipher.encrypt(
                    json.encodeToString(payload.copy(entries = remaining)),
                )
            val temp = File(dir, "payload.tmp")
            temp.writeText(encrypted)
            check(temp.renameTo(file)) { "Cannot rewrite staged payload" }
            true
        }.onFailure {
            AppLog.w(TAG, "applyPending: failed to narrow staged payload to failed sections", it)
        }.getOrDefault(false)
    }

    /**
     * 逐段写回；返回（写回失败的段 key, 段的剩余内容）。空失败集 = 全部成功。
     * 单段失败只记日志，不让一条坏数据把其余段的有效数据一起丢掉；段内部分
     * 跳过（如不合规的凭证名）同样算未完成，剩余内容只含跳过条目，暂存保留
     * 供改名/重试，已成功条目不重放。
     */
    private suspend fun apply(
        payload: PendingLogicalPayload,
        settingsStore: SettingsStore,
        vaultRepository: CredentialVaultRepository,
        sshHostRepository: SshHostRepository,
        scheduledJobRepository: ScheduledJobRepository,
        approvalBackupStores: ApprovalBackupStores,
        appConfigBackupStores: AppConfigBackupStores,
    ): Pair<Set<String>, Map<String, String>> {
        val failedKeys = mutableSetOf<String>()
        val replacements = mutableMapOf<String, String>()

        // best-effort：单段失败不应中断整包恢复（其余段照常应用），所以这里**有意**宽 catch。
        // CancellationException 已由上一个 catch 重抛，不会把取消吞掉。
        @Suppress("TooGenericExceptionCaught")
        suspend fun section(name: String, block: suspend (String) -> Unit) {
            val key = "${MigrationPackage.DIR}/$name"
            val raw = payload.entries[key] ?: return
            try {
                block(raw)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedKeys += key
                AppLog.w(TAG, "apply section $name failed", e)
            }
        }

        section(MigrationPackage.CREDENTIALS_NAME) { raw ->
            val credentials = MigrationPackage.parseCredentials(raw) ?: error("invalid credentials.json")
            // Migration restore is not an explicit user restore: entries
            // trashed on either side stay in the recycle bin.
            val outcome = vaultRepository.importEntries(
                credentials.map { it.toParsedEntry() },
                preserveTrashState = true,
            )
            AppLog.i(TAG, "credentials: imported=${outcome.imported} skipped=${outcome.skipped}")
            if (outcome.skippedNames.isNotEmpty()) {
                val key = "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}"
                failedKeys += key
                replacements[key] = MigrationPackage.encodeCredentials(
                    credentials.filter { it.name in outcome.skippedNames.toSet() },
                )
                AppLog.w(
                    TAG,
                    "credentials: skipped ${outcome.skippedNames} kept staged for rename/retry",
                )
            }
        }

        section(MigrationPackage.PROVIDERS_NAME) { raw ->
            // 逐条容忍：一个坏条目不该让整段永远失败重试、其余好的提供商永不恢复。
            // 但整段解析失败 / 全部条目失败要抛错：段落记失败、暂存保留，不能把本机提供商清空。
            val providers = me.rerere.rikkahub.data.datastore.decodeProvidersLenientOrThrow(raw)
            // updateOrThrow：Keystore 不可用时写入作废要上抛，段落记失败、暂存保留（update 会静默回滚）。
            settingsStore.updateOrThrow { current -> current.copy(providers = providers) }
            AppLog.i(TAG, "providers: restored ${providers.size}")
        }

        section(MigrationPackage.SSH_HOSTS_NAME) { raw ->
            val hosts = json.decodeFromString<List<SshHostEntity>>(raw)
            hosts.forEach { sshHostRepository.upsert(it) }
            AppLog.i(TAG, "ssh hosts: restored ${hosts.size}")
        }

        // 旧包没有授权段时 section 直接跳过：本机授权保持不变，不回落成空集。
        section(MigrationPackage.TOOL_APPROVALS_NAME) { raw ->
            val approvals = MigrationPackage.parseToolApprovals(raw) ?: error("invalid tool_approvals.json")
            approvalBackupStores.restore(approvals)
        }

        // 旧包没有独立配置段时 section 直接跳过：本机配置保持不变，不回落成默认值。
        section(MigrationPackage.APP_CONFIG_NAME) { raw ->
            val config = parseAppConfigBackup(raw) ?: error("invalid app_config.json")
            appConfigBackupStores.restore(config)
        }

        section(MigrationPackage.SCHEDULED_JOBS_NAME) { raw ->
            val jobs = json.decodeFromString<List<ScheduledJobEntity>>(raw)
            jobs.forEach { scheduledJobRepository.upsert(it) }
            AppLog.i(TAG, "scheduled jobs: restored ${jobs.size}")
        }

        return failedKeys to replacements
    }
}
