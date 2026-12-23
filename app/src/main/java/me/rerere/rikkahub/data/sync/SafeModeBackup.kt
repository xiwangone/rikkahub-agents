package me.rerere.rikkahub.data.sync

import android.content.Context
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 安全模式的数据救援包：应用崩到进不去主界面时，从安全模式导出/导入。
 *
 * 包结构对齐 [PendingDatabaseRestore] 的暂存约定：
 * - `rikka_hub.db`：库文件快照（[DatabaseBackup.createFileSnapshot]，不经 Room，库打不开也能导）；
 * - `payload/datastore/settings.preferences_pb`：设置文件原样打包。
 *
 * 导入走 [PendingDatabaseRestore] 暂存，下次启动生效；与网络备份共用同一套恢复校验。
 * 安全模式导出/导入备份，按本仓迁移包体系实现。
 */
internal object SafeModeBackup {
    private const val SETTINGS_ENTRY = "datastore/settings.preferences_pb"
    private const val SETTINGS_ENTRY_STAGED = "payload/$SETTINGS_ENTRY"
    private const val MAX_SETTINGS_BYTES = 16L * 1024 * 1024

    /** 导出库快照与设置文件到输出流。库打不开时抛错，由调用方提示。 */
    fun export(context: Context, output: OutputStream) {
        val temp = File.createTempFile("safe-mode-export", ".zip", context.cacheDir)
        try {
            ZipOutputStream(temp.outputStream().buffered()).use { zip ->
                val snapshot = File(context.cacheDir, "safe-mode-${DatabaseBackup.ARCHIVE_DATABASE}")
                // 上次导出中被杀会留下同名快照（createFileSnapshot 要求目标不存在），先清掉
                snapshot.delete()
                try {
                    DatabaseBackup.createFileSnapshot(context.getDatabasePath("rikka_hub"), snapshot)
                    zip.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
                    snapshot.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                } finally {
                    snapshot.delete()
                }

                val settings = File(context.filesDir, SETTINGS_ENTRY)
                if (settings.isFile) {
                    zip.putNextEntry(ZipEntry(SETTINGS_ENTRY_STAGED))
                    settings.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            temp.inputStream().use { it.copyTo(output) }
            output.flush()
        } finally {
            temp.delete()
        }
    }

    /** 导入救援包并暂存，下次启动生效。包里没有库快照时拒绝。 */
    fun import(context: Context, input: InputStream) {
        val stage = PendingDatabaseRestore.createStage(context)
        try {
            var hasDatabase = false
            // 救援包只有库与设置两个成员：条目数与展开总量按实际成员收紧，
            // 目录标记与跳过项同样计费。
            BoundedBackupZipInputStream(
                input.buffered(),
                maxExpandedBytes = MAX_BACKUP_ARCHIVE_BYTES,
                maxEntries = 16,
            ).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    when (entry.name) {
                        DatabaseBackup.ARCHIVE_DATABASE -> {
                            PendingDatabaseRestore.extractEntry(stage, entry.name, zip)
                            hasDatabase = true
                        }

                        SETTINGS_ENTRY_STAGED -> stageSettingsFile(stage, zip)

                        // ZIP 目录标记直接跳过
                        else -> require(entry.isDirectory) { "Unsupported safe-mode archive member: ${entry.name}" }
                    }
                    zip.closeEntry()
                }
            }
            check(hasDatabase) { "Safe-mode archive has no database snapshot" }
            PendingDatabaseRestore.prepareForPublish(context, stage)
            PendingDatabaseRestore.publish(context, stage)
        } catch (failure: Throwable) {
            PendingDatabaseRestore.discardStage(stage)
            throw failure
        }
    }

    // 设置文件按 stageSettings 的目标路径原样落盘；applyAtStartup 只认这个路径，
    // 版本差异由启动时的偏好迁移链处理。
    private fun stageSettingsFile(stage: File, input: InputStream) {
        val target = File(stage, SETTINGS_ENTRY_STAGED)
        require(!target.exists()) { "Duplicate restore member: ${target.name}" }
        target.parentFile?.let { check(it.isDirectory || it.mkdirs()) }
        java.io.FileOutputStream(target).use { stream ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= MAX_SETTINGS_BYTES) { "Safe-mode settings file exceeds size limit" }
                stream.write(buffer, 0, count)
            }
        }
    }
}
