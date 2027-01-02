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
import me.rerere.rikkahub.data.keyboard.KeyboardApiClient
import me.rerere.rikkahub.data.keyboard.importSettings
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import java.io.File

private const val TAG = "PendingLogicalApply"

private val json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
private data class PendingLogicalPayload(
    val version: Int = 2,
    val id: String = "",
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
    private const val ROOT = "pending-logical-apply"

    /** 包内可应用的段名（MANIFEST 等元数据不参加暂存）。 */
    private val sectionNames: Set<String> =
        setOf(
            "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.PROVIDERS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.SSH_HOSTS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.SCHEDULED_JOBS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.TOOL_APPROVALS_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}",
            "${MigrationPackage.DIR}/${MigrationPackage.KEYBOARD_SETTINGS_NAME}",
        )

    /**
     * 恢复阶段调用：只暂存，不写库。暂存先落为未提交的 `payload-<id>.enc`，
     * 不触碰已提交的 `payload.enc`；调用方在同批数据库发布成功后（或无数据库
     * 时立即）调 [commitStaged] 才生效。这样数据库准备失败或进程退出时，
     * 旧的已接受任务仍在、新逻辑段也不会写进旧库。
     * @return 本次暂存 id；没有可暂存段时返回 null。
     */
    fun stage(context: Context, entries: Map<String, String>): String? {
        val payloadEntries = entries.filterKeys { it in sectionNames }
        if (payloadEntries.isEmpty()) return null
        val dir = File(context.noBackupFilesDir, ROOT)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create logical restore staging" }
        cleanupStaleUncommitted(dir)
        val id = java.util.UUID.randomUUID().toString()
        val encrypted =
            ProviderCredentialCipher.encrypt(
                json.encodeToString(PendingLogicalPayload(id = id, entries = payloadEntries)),
            )
        val temp = File(dir, "payload-$id.tmp")
        temp.writeText(encrypted)
        check(temp.renameTo(File(dir, "payload-$id.enc"))) { "Cannot stage logical restore" }
        AppLog.i(TAG, "stage: ${payloadEntries.size} section(s), uncommitted")
        return id
    }

    /** 提交一次暂存：原子替换已提交载荷，旧任务在此刻才被新任务取代。 */
    fun commitStaged(context: Context, id: String) {
        val dir = File(context.noBackupFilesDir, ROOT)
        val source = File(dir, "payload-$id.enc")
        if (!source.isFile) {
            // 已提交过（payload.enc 即本 id）时重复提交是空操作。
            val committed = File(dir, "payload.enc")
            val committedId = committed.takeIf { it.isFile }?.let { file ->
                runCatching {
                    ProviderCredentialCipher.decrypt(file.readText())
                        ?.let { json.decodeFromString<PendingLogicalPayload>(it).id }
                }.getOrNull()
            }
            check(committedId == id) { "Staged logical payload is missing: $id" }
            return
        }
        val target = File(dir, "payload.enc")
        replaceStagedLogicalPayload(source, target)
        File(dir, "adopt").delete()
        AppLog.i(TAG, "commitStaged: logical payload committed")
    }

    /** Replace the committed payload without deleting the only recoverable copy first. */
    internal fun replaceStagedLogicalPayload(
        source: File,
        target: File,
        atomicMove: (File, File) -> Unit = { from, to ->
            java.nio.file.Files.move(
                from.toPath(),
                to.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        },
        rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
        delete: (File) -> Boolean = { it.delete() },
    ) {
        try {
            atomicMove(source, target)
            return
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            // Continue with a same-directory backup/replace/rollback sequence.
        }
        val backup = if (target.exists()) {
            File(target.parentFile, "payload-backup-${java.util.UUID.randomUUID()}.enc")
        } else {
            null
        }
        if (backup != null && !rename(target, backup)) {
            throw java.io.IOException("Cannot preserve existing staged logical payload")
        }
        try {
            if (!rename(source, target)) {
                throw java.io.IOException("Cannot install staged logical payload")
            }
        } catch (failure: java.io.IOException) {
            rollbackStagedReplacement(backup, target, rename, failure)
            throw failure
        } catch (failure: SecurityException) {
            rollbackStagedReplacement(backup, target, rename, failure)
            throw failure
        }
        if (backup != null && backup.exists() && !delete(backup)) {
            AppLog.w(TAG, "commitStaged: previous payload remains at ${backup.name}")
        }
    }

    /** 记录「数据库已安装、逻辑段待补提交」，写回阶段据此先提交再应用。 */
    fun recordAdoption(context: Context, id: String) {
        val dir = File(context.noBackupFilesDir, ROOT)
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create logical restore staging" }
        val temp = File(dir, "adopt.tmp-${java.util.UUID.randomUUID()}")
        temp.writeText(id)
        check(temp.renameTo(File(dir, "adopt"))) { "Cannot record logical adoption" }
    }

    /** 丢弃本次未提交暂存；已提交载荷不受影响。 */
    fun discardStaged(context: Context, id: String) {
        val dir = File(context.noBackupFilesDir, ROOT)
        File(dir, "payload-$id.enc").takeIf { it.exists() }?.delete()
        File(dir, "payload-$id.tmp").takeIf { it.exists() }?.delete()
    }

    /** 丢弃已暂存的逻辑段（含写了一半的临时文件），恢复失败回滚时用。 */
    fun discardStaged(context: Context) {
        val dir = File(context.noBackupFilesDir, ROOT)
        File(dir, "payload.enc").takeIf { it.exists() }?.delete()
        File(dir, "payload.tmp").takeIf { it.exists() }?.delete()
    }

    /** 启动写回结果：区分「没有待写回」「写回失败（暂存仍在，下次重试）」与「解不开（已归档保留）」。 */
    enum class Outcome { NONE, APPLIED, APPLIED_CLEANUP_PENDING, FAILED, UNDECRYPTABLE }

    /** Application 启动时调用（Room 已打开）：重新加密写回，成功后清理暂存。 */
    suspend fun applyPending(
        context: Context,
        settingsStore: SettingsStore,
        vaultRepository: CredentialVaultRepository,
        sshHostRepository: SshHostRepository,
        scheduledJobRepository: ScheduledJobRepository,
        approvalBackupStores: ApprovalBackupStores,
        appConfigBackupStores: AppConfigBackupStores,
        keyboardApiClient: KeyboardApiClient? = null,
    ): Outcome {
        val dir = File(context.noBackupFilesDir, ROOT)
        adoptStagedIfNeeded(context, dir)
        val file = File(dir, "payload.enc")
        if (!file.isFile) return Outcome.NONE
        // 已应用墓碑：上次写回成功但清理失败时，只重试清理、不重放内容，
        // 避免覆盖用户在两次启动之间做的修改。
        val tombstone = File(dir, "applied")
        if (tombstone.isFile && tombstone.readText().trim() == payloadIdentity(file)) {
            removeStagedPayload(dir, file)
            if (!file.exists()) tombstone.delete()
            return if (file.exists()) Outcome.APPLIED_CLEANUP_PENDING else Outcome.NONE
        }
        val decodedPayload =
            runCatching { ProviderCredentialCipher.decrypt(file.readText()) }
                .getOrNull()
                ?.let { plain -> runCatching { json.decodeFromString<PendingLogicalPayload>(plain) }.getOrNull() }
        if (decodedPayload == null) {
            archiveUndecryptablePayload(dir, file)
            return Outcome.UNDECRYPTABLE
        }
        val payload = decodedPayload.copy(id = decodedPayload.id.ifBlank { payloadIdentity(file) })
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
                    keyboardApiClient,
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
                // 先持久化已应用墓碑再清理暂存：清理失败时下次启动只重试
                // 清理，不把旧内容重放一遍覆盖期间的修改。
                val identity = payload.id.ifBlank { payloadIdentity(file) }
                val cleanupOutcome = finishAppliedPayload(dir, file, identity)
                AppLog.i(TAG, "applyPending: applied ${payload.entries.size} section(s)")
                cleanupOutcome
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

    /** Mark an applied payload before cleanup; if marking fails, quarantine/delete it to prevent replay. */
    internal fun finishAppliedPayload(
        dir: File,
        file: File,
        identity: String,
        tombstoneWriter: (File, String) -> Boolean = ::writeAppliedTombstone,
        deleteFile: (File) -> Boolean = { it.delete() },
        renameFile: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    ): Outcome {
        val tombstoneWritten = runCatching { tombstoneWriter(dir, identity) }
            .onFailure { AppLog.e(TAG, "applyPending: cannot record applied tombstone", it) }
            .getOrDefault(false)
        if (tombstoneWritten) {
            removeStagedPayload(dir, file)
            if (!file.exists()) File(dir, "applied").delete()
            return if (file.exists()) Outcome.APPLIED_CLEANUP_PENDING else Outcome.APPLIED
        }
        val quarantine = File(dir, "applied-payload-${java.util.UUID.randomUUID()}.enc")
        val quarantined = runCatching { renameFile(file, quarantine) }.getOrDefault(false)
        if (quarantined) {
            AppLog.w(TAG, "applyPending: applied payload quarantined as ${quarantine.name}")
            return Outcome.APPLIED_CLEANUP_PENDING
        }
        val deleted = runCatching { deleteFile(file) }.getOrDefault(false)
        if (deleted || !file.exists()) {
            File(dir, "applied").delete()
            return Outcome.APPLIED
        }
        AppLog.e(TAG, "applyPending: applied payload remains active and may be replayed")
        return Outcome.FAILED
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
        keyboardApiClient: KeyboardApiClient?,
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
            appConfigBackupStores.restore(config, payload.id)
        }

        // 旧包没有键盘设置段时 section 直接跳过：本机键盘配置保持不变。
        // 键盘未装/版本旧/写回失败时该段记失败并保留暂存，下次启动重试
        // （装好或升级键盘后自动写回），其余段不受影响。
        section(MigrationPackage.KEYBOARD_SETTINGS_NAME) { raw ->
            val settingsJson = parseKeyboardSettingsBackup(raw)
                ?: error("invalid keyboard_settings.json")
            val client = keyboardApiClient
                ?: error("keyboard client not wired; keyboard settings kept staged")
            when (val result = client.importSettings(settingsJson)) {
                is KeyboardApiClient.Result.Ok ->
                    AppLog.i(TAG, "keyboard settings: restored")
                is KeyboardApiClient.Result.Err -> error(
                    "keyboard settings import failed: ${result.failure.name} " +
                        (result.detail ?: ""),
                )
            }
        }

        section(MigrationPackage.SCHEDULED_JOBS_NAME) { raw ->
            val jobs = json.decodeFromString<List<ScheduledJobEntity>>(raw)
            jobs.forEach { scheduledJobRepository.upsert(it) }
            AppLog.i(TAG, "scheduled jobs: restored ${jobs.size}")
        }

        return failedKeys to replacements
    }
}

/** Restore the previous committed payload after a failed install, or fail loudly naming it. */
private fun rollbackStagedReplacement(
    backup: File?,
    target: File,
    rename: (File, File) -> Boolean,
    failure: Throwable,
) {
    if (backup == null || !backup.exists()) return
    val restored = runCatching { rename(backup, target) }.getOrDefault(false)
    if (!restored) {
        throw java.io.IOException(
            "Cannot commit staged logical payload; previous payload preserved as ${backup.name}",
            failure,
        )
    }
}

private fun cleanupStaleUncommitted(dir: File) {
    val cutoff = System.currentTimeMillis() - 2L * 60 * 60 * 1000
    dir.listFiles().orEmpty().forEach { file ->
        if (file.name.startsWith("payload-") && file.lastModified() < cutoff) {
            file.delete()
        }
    }
}

/**
 * Rewrite the staged payload so it contains only the failed sections. The
 * replacement is written to a temp file first and renamed over the original,
 * so a failure mid-write leaves the original payload intact.
 */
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
        val temp = File(dir, "payload.tmp-${java.util.UUID.randomUUID()}")
        temp.writeText(encrypted)
        check(temp.renameTo(file)) { "Cannot rewrite staged payload" }
        true
    }.onFailure {
        AppLog.w(TAG, "applyPending: failed to narrow staged payload to failed sections", it)
    }.getOrDefault(false)
}

private fun writeAppliedTombstone(dir: File, identity: String): Boolean = runCatching {
    val temp = File(dir, "applied.tmp-${java.util.UUID.randomUUID()}")
    temp.writeText(identity)
    check(temp.renameTo(File(dir, "applied"))) { "Cannot record applied logical payload" }
}.onFailure {
    AppLog.e(TAG, "applyPending: cannot record applied tombstone", it)
}.isSuccess

/**
 * Removes the staged payload after a successful apply. A failed delete must
 * not pass silently: a leftover staged payload is re-applied on next launch
 * (providers reset, deleted hosts back). When the directory cannot be removed,
 * deleting `payload.enc` alone still stops the replay — the entry point keys
 * off its existence (no file means [Outcome.NONE]).
 */
private fun removeStagedPayload(dir: File, file: File) {
    if (file.exists() && !file.delete()) {
        AppLog.e(TAG, "applyPending: could not remove staged payload ${file.absolutePath}; tombstone prevents replay")
    }
    File(dir, "payload.tmp").takeIf { it.exists() }?.delete()
}

/** 载荷身份：新格式用内嵌 id，旧格式用密文摘要。 */
private fun payloadIdentity(file: File): String {
    val text = runCatching { file.readText() }.getOrNull().orEmpty()
    val embeddedId = runCatching {
        ProviderCredentialCipher.decrypt(text)
            ?.let { json.decodeFromString<PendingLogicalPayload>(it).id }
    }.getOrNull()
    if (!embeddedId.isNullOrBlank()) return embeddedId
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
    return "legacy-" + digest.joinToString("") { "%02x".format(it) }
}

/** 数据库已安装但提交逻辑段时失败过：先补提交，再走正常写回。 */
private fun adoptStagedIfNeeded(context: Context, dir: File) {
    File(dir, "adopt").takeIf { it.isFile }?.let { adopt ->
        val adoptId = runCatching { adopt.readText().trim() }.getOrNull().orEmpty()
        if (adoptId.isNotEmpty()) {
            runCatching { PendingLogicalApply.commitStaged(context, adoptId) }
                .onFailure { AppLog.e(TAG, "applyPending: cannot adopt staged logical payload", it) }
        }
    }
}

/**
 * 解不开不等于可以丢：暂存是逻辑域恢复的唯一副本。改名归档保留（不删），
 * 上层据 UNDECRYPTABLE 提示"已保留，请重新导入"，而不是弹"下次启动重试"。
 */
private fun archiveUndecryptablePayload(dir: File, file: File) {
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
}
