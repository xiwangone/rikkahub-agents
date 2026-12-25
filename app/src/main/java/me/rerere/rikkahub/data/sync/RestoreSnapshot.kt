package me.rerere.rikkahub.data.sync

import android.content.Context
import me.rerere.rikkahub.data.log.AppLog
import java.io.File
import java.security.SecureRandom
import java.util.Base64

private const val TAG = "RestoreSnapshot"

/** 快照目录（noBackupFilesDir 下：不进系统自动备份，也不像 cacheDir 会被系统回收）。 */
internal const val RESTORE_SNAPSHOT_DIR = "restore-snapshots"

/** 快照保留份数上限：含数据库时单份可达数十 MB，只留最近几份。 */
internal const val MAX_RESTORE_SNAPSHOTS = 3

/** 快照口令边车文件后缀：Keystore 包裹的一次性口令，与快照同删。 */
internal const val RESTORE_SNAPSHOT_PASSWORD_SUFFIX = ".pwd"

/** 由备份包文件名推导快照文件名（保留时间戳段，便于人工辨认先后）。 */
internal fun restoreSnapshotFileName(backupFileName: String): String {
    val suffix = if (backupFileName.endsWith(".enc")) ".enc" else ""
    val base = backupFileName.removeSuffix(".enc").removeSuffix(".zip").removePrefix("backup_")
    return "$MIGRATION_ROLLBACK_FILE_PREFIX$base.zip$suffix"
}

/** 是否为快照包文件（边车口令文件不是包本身，不参与匹配）。 */
internal fun isRestoreSnapshotFile(file: File): Boolean =
    file.isFile && file.name.startsWith(MIGRATION_ROLLBACK_FILE_PREFIX) &&
        (file.name.endsWith(".zip") || file.name.endsWith(".zip.enc"))

/**
 * 保留策略（纯函数）：按修改时间倒序留 [keep] 份，其余为待删。
 * 时间相同按文件名倒序，保证结果确定。
 */
internal fun restoreSnapshotsToPrune(snapshots: List<File>, keep: Int = MAX_RESTORE_SNAPSHOTS): List<File> =
    snapshots
        .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        .drop(keep.coerceAtLeast(0))

/**
 * 本次恢复是否会整份覆盖本机现状（设置 / 数据库 / 任一逻辑域），需要先快照。
 *
 * 按包内实际条目与勾选范围判定：只恢复头像等文件类、或包里根本没有对应条目时
 * 不生成快照，避免无谓的大文件写入与旧快照被挤掉。
 */
internal fun restoreNeedsSnapshot(
    entryNames: Collection<String>,
    selectedNames: Collection<String>,
    includeSettings: Boolean,
): Boolean {
    val entries = entryNames.map { it.trimStart('/') }.toSet()
    if (includeSettings && "settings.json" in entries) return true
    if ("DATABASE" in selectedNames && DatabaseBackup.ARCHIVE_DATABASE in entries) return true
    return entries.any { entry ->
        entry.startsWith(MigrationPackage.DIR + "/") &&
            LogicalDomains.shouldRestoreEntry(entry, selectedNames) &&
            MigrationPackage.hasLogicalPayload(listOf(entry))
    }
}

/**
 * 导入覆盖前的本机快照：恢复整份替换设置/数据库/逻辑域之前，先把现状打包一份
 * 可人工退回的加密备份。
 *
 * - 位置：noBackupFilesDir/restore-snapshots/，命名沿用 migration_rollback_ 前缀
 *   （旧版迁移回滚点在 cacheDir 同名前缀，[latest] 一并认，升级后仍可找回）；
 * - 保留最近 [MAX_RESTORE_SNAPSHOTS] 份，生成新快照后才清理旧的；
 * - 加密：一律用一次性随机口令，口令经 Keystore 包裹存边车（不用记住口令：恢复会整份
 *   替换设置里的加密开关与口令密文，回滚时记住口令可能已变或解不开）；
 * - 失败一律抛错：调用方必须中止恢复，不得假装有快照继续覆盖。
 */
class RestoreSnapshotStore(
    private val context: Context,
) {
    private val dir: File get() = File(context.noBackupFilesDir, RESTORE_SNAPSHOT_DIR)

    /**
     * 生成一份快照。[prepare] 负责按现状打包明文 zip（调用方传 requireEncryption=false，
     * 本类保证最终产物一定加密）；明文中间产物无论成败都删除。
     */
    suspend fun create(prepare: suspend () -> PreparedBackup): RestoreSnapshotResult {
        val prepared = prepare()
        val plainFile = prepared.file
        var encryptedFile: File? = null
        var completed = false
        try {
            // 一律用一次性随机口令 + Keystore 包裹边车：不依赖记住口令，
            // 恢复覆盖 settings（含加密开关与口令密文）后照样能回滚。
            val password = generatePassword()
            val encFile = File(plainFile.parentFile, plainFile.name + ".enc")
            encryptedFile = encFile
            BackupCrypto.encryptFile(plainFile, encFile, password)
            val target = moveIntoSnapshotDir(encFile, password)
            completed = true
            AppLog.i(TAG, "pre-restore snapshot created: ${target.name} (${target.length()} bytes)")
            prune()
            // 完整性统计随结果回传：有凭证没进逻辑段时调用方必须告知用户，
            // 不能把不完整快照记为完全成功。
            return RestoreSnapshotResult(
                file = target,
                undecryptableCredentials = prepared.undecryptableCredentials,
                excludedEntryCount = prepared.excludedEntryCount,
            )
        } finally {
            // 明文中间产物无论成败都删除；失败时加密半成品一并清掉，不留假快照。
            if (plainFile.exists()) plainFile.delete()
            if (!completed) encryptedFile?.takeIf { it.exists() }?.delete()
        }
    }

    /**
     * Stage the package and its password sidecar under temporary names in
     * the snapshot directory, then rename both into place. The target name
     * is never reused while a snapshot already sits there: a same-named
     * previous snapshot stays intact until the new pair is complete, and a
     * failure at any step removes only the staged files, never the previous
     * snapshot or its sidecar. Retention pruning removes the older copy.
     */
    private fun moveIntoSnapshotDir(encryptedFile: File, ephemeralPassword: String?): File {
        val targetDir = dir
        check(targetDir.isDirectory || targetDir.mkdirs()) { "Cannot create restore snapshot directory" }
        val target = uniqueSnapshotTarget(targetDir, restoreSnapshotFileName(encryptedFile.name))
        val sidecar = File(target.path + RESTORE_SNAPSHOT_PASSWORD_SUFFIX)
        val stagedPackage = File(targetDir, ".${target.name}.tmp-${java.util.UUID.randomUUID()}")
        val stagedSidecar = File(targetDir, ".${sidecar.name}.tmp-${java.util.UUID.randomUUID()}")
        var packageMoved = false
        var completed = false
        try {
            if (!encryptedFile.renameTo(stagedPackage)) {
                // Cross-directory rename can fail; copy into the staging name
                // (never straight onto the target) and remove the source.
                encryptedFile.copyTo(stagedPackage, overwrite = false)
                if (!encryptedFile.delete()) {
                    AppLog.w(TAG, "snapshot source copy left behind: ${encryptedFile.name}")
                }
            }
            ephemeralPassword?.let {
                stagedSidecar.writeText(BackupPasswordCipher.encrypt(it))
            }
            check(stagedPackage.renameTo(target)) {
                "Cannot move restore snapshot into place: ${target.name}"
            }
            packageMoved = true
            if (ephemeralPassword != null) {
                check(stagedSidecar.renameTo(sidecar)) {
                    "Cannot move restore snapshot password into place: ${sidecar.name}"
                }
            }
            completed = true
            return target
        } finally {
            if (!completed) {
                if (stagedPackage.exists()) stagedPackage.delete()
                if (stagedSidecar.exists()) stagedSidecar.delete()
                // The target name was unique to this attempt, so removing a
                // half-installed pair cannot touch an earlier snapshot.
                if (packageMoved && target.exists()) target.delete()
                if (sidecar.exists()) sidecar.delete()
            }
        }
    }

    /** First free snapshot name derived from [preferred], suffixing on collision. */
    private fun uniqueSnapshotTarget(targetDir: File, preferred: String): File {
        val first = File(targetDir, preferred)
        if (!first.exists() &&
            !File(first.path + RESTORE_SNAPSHOT_PASSWORD_SUFFIX).exists()
        ) {
            return first
        }
        val suffix = if (preferred.endsWith(".zip.enc")) ".zip.enc" else ".zip"
        val stem = preferred.removeSuffix(suffix)
        var n = 2
        while (true) {
            val candidate = File(targetDir, "$stem-$n$suffix")
            if (!candidate.exists() &&
                !File(candidate.path + RESTORE_SNAPSHOT_PASSWORD_SUFFIX).exists()
            ) {
                return candidate
            }
            n++
        }
    }

    /** 全部快照（新目录 + 旧版 cacheDir 回滚点），最新在前。 */
    fun list(): List<File> =
        listOf(dir, context.cacheDir)
            .flatMap { it.listFiles().orEmpty().filter(::isRestoreSnapshotFile) }
            .distinctBy { it.absolutePath }
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })

    fun latest(): File? = list().firstOrNull()

    /** 清理超出保留份数的旧快照（含边车）；删不掉只记日志，不阻断已生成的快照。 */
    fun prune(keep: Int = MAX_RESTORE_SNAPSHOTS) {
        restoreSnapshotsToPrune(list(), keep).forEach { file ->
            if (!delete(file)) {
                AppLog.w(TAG, "failed to prune old restore snapshot: ${file.name}")
            }
        }
    }

    /** 删除一份快照及其边车；返回包文件是否已不存在。 */
    fun delete(file: File): Boolean {
        val sidecar = File(file.path + RESTORE_SNAPSHOT_PASSWORD_SUFFIX)
        if (sidecar.exists() && !sidecar.delete()) {
            AppLog.w(TAG, "failed to delete snapshot password sidecar: ${sidecar.name}")
        }
        return !file.exists() || file.delete()
    }

    /** 读边车里的一次性口令；无边车返回 null（旧版快照，走记住口令），解不开抛错不静默。 */
    fun readPassword(file: File): String? {
        val sidecar = File(file.path + RESTORE_SNAPSHOT_PASSWORD_SUFFIX)
        if (!sidecar.isFile) return null
        val wrapped = runCatching { sidecar.readText() }.getOrNull()?.trim().orEmpty()
        if (wrapped.isBlank()) return null
        return BackupPasswordCipher.decrypt(wrapped)
            ?: throw IllegalStateException("Cannot unlock the restore snapshot (device key unavailable)")
    }

    private fun generatePassword(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
