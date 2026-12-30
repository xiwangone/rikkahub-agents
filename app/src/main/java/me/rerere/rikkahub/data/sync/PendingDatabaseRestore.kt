@file:Suppress("TooGenericExceptionCaught", "TooManyFunctions") // 恢复编排集中一处：步骤顺序与清理口径强相关，拆散会丢顺序
package me.rerere.rikkahub.data.sync


import android.app.ActivityManager
import android.content.Context
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.workspace.deleteRecursivelyNoFollow

/** One durable staging transaction for a DB, portable settings, and selected app-private files. */
internal object PendingDatabaseRestore {
    private const val TAG = "PendingDatabaseRestore"
    private const val ROOT = "pending-db-restore"
    private const val FAILURE_MARKER = "restore-failed"
    // 暂存总量与归档展开预算共用同一上限：自己导出的包必须能完整暂存恢复。
    private const val MAX_TOTAL_BYTES = MAX_BACKUP_ARCHIVE_BYTES
    private const val STALE_STAGE_MAX_AGE_MS = 2L * 60 * 60 * 1000
    private val databaseNames = setOf("rikka_hub.db", "rikka_hub-wal", "rikka_hub-shm")
    private val allowedFileRoots = setOf("avatars", "upload", "skills", "fonts", "images", "tool_outputs", "workspaces", "AGENTS.md", "workspace", "media_creation")
    private val stageByteCounters = ConcurrentHashMap<String, AtomicLong>()
    private val processInstallLock = ReentrantLock()

    fun createStage(context: Context): File {
        val root = root(context)
        return withInstallLock(root) {
            check(!Files.exists(File(root, "pending").toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Another restore is pending"
            }
            cleanupStaleStages(root)
            File(root, "incoming-${UUID.randomUUID()}").also {
                check(it.mkdirs())
                stageByteCounters[it.absolutePath] = AtomicLong(0L)
            }
        }
    }

    private fun cleanupStaleStages(root: File) {
        // 根目录或暂存目录本身是软链时跳过：列目录会穿过链接删到目标内容。
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val cutoff = System.currentTimeMillis() - STALE_STAGE_MAX_AGE_MS
        val directories = root.listFiles()
            ?: throw IllegalStateException("Cannot list restore staging root: ${root.path}")
        directories.forEach { dir ->
            if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@forEach
            if (!dir.name.startsWith("incoming-")) return@forEach
            if (dir.lastModified() >= cutoff || stageByteCounters.containsKey(dir.absolutePath)) return@forEach
            stageByteCounters.remove(dir.absolutePath)
            runCatching { deleteRecursivelyNoFollow(dir) }
        }
    }

    fun discardStage(stage: File) {
        val root = stage.parentFile ?: return
        withInstallLock(root) {
            check(stage.name.startsWith("incoming-") && stage.parentFile?.canonicalFile == root.canonicalFile) {
                "Invalid restore stage"
            }
            stageByteCounters.remove(stage.absolutePath)
            if (Files.exists(stage.toPath(), LinkOption.NOFOLLOW_LINKS)) deleteRecursivelyNoFollow(stage)
        }
    }

    /**
     * 发布暂存库之前做最后的数据库侧准备（仅当暂存里真有库文件时）：
     * ① 先把当前 live 库另存一份恢复前副本（启动探针回滚的安全网）；
     * ② 对暂存库做导入协调（2.4.x 旧库重打戳到 v27，否则 Room 首次打开会重放 24→27 迁移报
     * duplicate column）。
     * 任一步失败即抛错，调用方丢弃暂存、恢复明确失败、可重试。
     */
    fun prepareForPublish(context: Context, stage: File) {
        val db = File(stage, DatabaseBackup.ARCHIVE_DATABASE)
        if (!db.isFile) return
        ImportedDatabaseReconciler.backupBeforeRestore(context)
        ImportedDatabaseReconciler.reconcileDatabaseFile(db).getOrThrow()
    }

    /** 丢弃已发布的挂起恢复（发布后、安装前失败时用，保证重试不受阻）。 */
    fun discardPending(context: Context) {
        val root = root(context)
        withInstallLock(root) {
            val pending = File(root, "pending")
            if (Files.exists(pending.toPath(), LinkOption.NOFOLLOW_LINKS)) deleteRecursivelyNoFollow(pending)
        }
    }

    fun extractEntry(stage: File, entryName: String, input: InputStream) {
        require(entryName in databaseNames) { "Unsupported database archive member: $entryName" }
        extractTo(File(stage, entryName), input, stage)
    }

    /** Stage an archive file under the corresponding filesDir path; reject traversal and unknown roots. */
    fun extractFile(stage: File, archivePath: String, input: InputStream) {
        if (archivePath.endsWith('/')) return // ZIP directory marker; never a payload file.
        val relative = safeArchivePath(archivePath)
        val filesRoot = File(stage, "payload/files")
        val target = RestoreFileTransaction.resolveUnderRoot(filesRoot, relative)
        extractTo(target, input, stage)
    }

    /** Settings are decoded from portable JSON, then written through SettingsStore's shared encoder. */
    suspend fun stageSettings(context: Context, stage: File, settings: me.rerere.rikkahub.data.datastore.Settings) {
        val file = File(stage, "payload/datastore/settings.preferences_pb")
        me.rerere.rikkahub.data.datastore.SettingsStore.writeColdSettings(context, settings, file)
    }

    private fun extractTo(out: File, input: InputStream, stage: File) {
        require(!out.exists()) { "Duplicate restore member: ${out.name}" }
        val counter =
            stageByteCounters.computeIfAbsent(stage.absolutePath) {
                AtomicLong(stage.walkTopDown().filter { it.isFile }.sumOf { it.length() })
            }
        out.parentFile?.let { check(it.isDirectory || it.mkdirs()) }
        FileOutputStream(out).use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                val total = counter.addAndGet(count.toLong())
                require(total <= MAX_TOTAL_BYTES) { "Restore archive exceeds uncompressed size limit" }
                stream.write(buffer, 0, count)
            }
            stream.fd.sync()
        }
    }

    /** 暂存里是否真有可发布内容（库或文件段）；只有逻辑段时不发布空暂存。 */
    fun hasStagedContent(stage: File): Boolean {
        if (File(stage, DatabaseBackup.ARCHIVE_DATABASE).isFile) return true
        val payloadRoot = File(stage, "payload")
        return payloadRoot.walkTopDown().any { it.isFile }
    }

    fun publish(context: Context, stage: File, logicalId: String? = null) {
        val root = root(context)
        withInstallLock(root) {
            check(stage.name.startsWith("incoming-") && stage.parentFile?.canonicalFile == root.canonicalFile) {
                "Invalid restore stage"
            }
            check(!Files.isSymbolicLink(stage.toPath()) && Files.isDirectory(stage.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Restore stage is not a regular directory"
            }
            val database = File(stage, DatabaseBackup.ARCHIVE_DATABASE)
            if (database.exists()) DatabaseBackup.validate(database)
            val payloadRoot = File(stage, "payload")
            val payload = payloadRoot.walkTopDown().filter { it.isFile }.map {
                it.relativeTo(payloadRoot).invariantSeparatorsPath
            }.sorted().toList()
            require(database.exists() || payload.isNotEmpty()) { "Restore archive has no selected payload" }
            // 清单 v2：路径 Base64url 编码，含换行/制表符的合法文件名无损往返；
            // logical 记录同批逻辑段暂存 id，启动安装后据此提交逻辑段。
            durableWrite(File(stage, "manifest"), buildString {
                append("v2\n")
                append("database=").append(database.exists()).append('\n')
                append("logical=").append(logicalId ?: "-").append('\n')
                payload.forEach { append("file=").append(encodeManifestPath(it)).append('\n') }
            })
            // 发布前用启动端同一解析器复核刚写出的清单，解析不了就不发布。
            val verified = readManifest(stage)
            check(verified.database == database.exists() && verified.files == payload &&
                verified.logicalId == logicalId) { "Staged restore manifest does not round-trip" }
            syncDirectory(stage)
            val pending = File(root, "pending")
            check(!Files.exists(pending.toPath(), LinkOption.NOFOLLOW_LINKS)) { "Another restore is pending" }
            moveNew(stage, pending)
            stageByteCounters.remove(stage.absolutePath)
            syncDirectory(root)
        }
    }

    /** Must be invoked synchronously in Application.attachBaseContext, before providers/Koin/Room. */
    fun applyAtStartup(context: Context): Boolean {
        val root = root(context)
        if (!Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        return withInstallLock(root) {
            refuseIfOtherAppProcess(context)
            recoverInterruptedInstall(context, root)
            val pending = File(root, "pending")
            if (!Files.exists(pending.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withInstallLock false
            check(!Files.isSymbolicLink(pending.toPath()) &&
                Files.isDirectory(pending.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "Pending restore is not a regular directory"
            }
            // 安装前的校验失败（坏清单/暂存库损坏）时原件尚未动过：隔离
            // pending 保留数据、按现状启动，而不是每次启动都在同一份坏
            // 暂存上崩溃。安装事务本身的失败仍走回滚并上抛。
            val manifest = try {
                readManifest(pending).also { parsed ->
                    if (parsed.database) {
                        DatabaseBackup.validate(File(pending, DatabaseBackup.ARCHIVE_DATABASE))
                    }
                    parsed.files.filter { it.startsWith("datastore/") }.forEach {
                        check(it == "datastore/settings.preferences_pb" &&
                            File(pending, "payload/$it").isFile) {
                            "Unsupported staged settings target"
                        }
                    }
                }
            } catch (failure: Throwable) {
                quarantinePending(root, pending, failure)
                return@withInstallLock false
            }
            installWithRollback(context, root, pending, manifest)
            // 库与文件已安装，同批逻辑段此刻才提交：此前进程退出时逻辑段
            // 保持未提交，不会写进旧库；提交失败留 adopt 记录供写回阶段补提交。
            manifest.logicalId?.let { logicalId ->
                runCatching { PendingLogicalApply.commitStaged(context, logicalId) }
                    .onFailure { failure ->
                        AppLog.e(TAG, "applyAtStartup: cannot commit staged logical payload", failure)
                        runCatching { PendingLogicalApply.recordAdoption(context, logicalId) }
                            .onFailure {
                                // 提交与补提交记录都失败：逻辑段不会再被应用，
                                // 落失败标记让启动后明示，不能按恢复成功报。
                                AppLog.e(TAG, "applyAtStartup: cannot record logical adoption", it)
                                recordRestoreFailure(root)
                            }
                    }
            }
            true
        }
    }

    /** Commit only after Application has opened the restored Room database successfully. */
    fun confirmStartup(context: Context) {
        val root = root(context)
        withInstallLock(root) {
            refuseIfOtherAppProcess(context)
            RestoreFileTransaction.confirm(File(root, "installing"), File(root, "pending"))
            syncDirectory(root)
        }
    }

    private data class Manifest(val database: Boolean, val files: List<String>, val logicalId: String? = null)

    private fun readManifest(pending: File): Manifest {
        val manifest = File(pending, "manifest")
        check(manifest.isFile) { "Pending restore has no manifest; refusing startup" }
        val lines = manifest.readLines()
        val version = lines.firstOrNull()
        check(version == "v1" || version == "v2") { "Unsupported restore manifest" }
        val databaseLines = lines.filter { it.startsWith("database=") }
        check(databaseLines.size == 1 && databaseLines.single() in setOf("database=true", "database=false")) {
            "Invalid database manifest entry"
        }
        val logicalLines = lines.filter { it.startsWith("logical=") }
        check(logicalLines.size <= 1) { "Invalid logical manifest entry" }
        val logicalId = logicalLines.singleOrNull()?.removePrefix("logical=")
            ?.takeIf { it != "-" && it.isNotBlank() }
        check(lines.drop(1).all {
            it.startsWith("database=") || it.startsWith("logical=") || it.startsWith("file=")
        }) { "Unknown restore manifest record" }
        val database = databaseLines.single() == "database=true"
        val files = lines.filter { it.startsWith("file=") }.map { line ->
            val rawPath = line.removePrefix("file=")
            val path = if (version == "v2") decodeManifestPath(rawPath) else rawPath
            if (path.startsWith("datastore/")) {
                require(path == "datastore/settings.preferences_pb")
            } else require(path.startsWith("files/") && safeArchivePath(path.removePrefix("files/")) == path.removePrefix("files/"))
            check(File(pending, "payload/$path").isFile) { "Missing staged restore payload: $path" }
            path
        }
        check(files.distinct().size == files.size) { "Duplicate restore manifest path" }
        check(database || files.isNotEmpty()) { "Empty restore manifest" }
        return Manifest(database, files, logicalId)
    }

    private fun installWithRollback(context: Context, root: File, pending: File, manifest: Manifest) {
        val transaction = File(root, "installing")
        val db = context.getDatabasePath("rikka_hub")
        val dbDir = requireNotNull(db.parentFile)
        check(dbDir.isDirectory || dbDir.mkdirs())
        val targets = mutableListOf<File>()
        if (manifest.database) targets += listOf(db, File(dbDir, "rikka_hub-wal"), File(dbDir, "rikka_hub-shm"), File(dbDir, "rikka_hub-journal"))
        manifest.files.forEach { relative ->
            targets += if (relative.startsWith("datastore/")) appFilesTarget(context, relative)
                else appFilesTarget(context, relative.removePrefix("files/"))
        }
        val staged = mutableListOf<Pair<File, File>>()
        if (manifest.database) {
            // 归档成员名与线上目标名显式映射：包内主库是 rikka_hub.db，
            // 线上目标是 rikka_hub，两者不能按同名查找。
            val archiveToTarget = listOf(
                DatabaseBackup.ARCHIVE_DATABASE to db,
                "rikka_hub-wal" to File(dbDir, "rikka_hub-wal"),
                "rikka_hub-shm" to File(dbDir, "rikka_hub-shm"),
            )
            check(File(pending, DatabaseBackup.ARCHIVE_DATABASE).isFile) {
                "Manifest declares a database but the staged main database is missing"
            }
            archiveToTarget.forEach { (archiveName, target) ->
                val source = File(pending, archiveName)
                if (source.isFile) staged += source to target
            }
        }
        manifest.files.forEach { relative ->
            val target = if (relative.startsWith("datastore/")) appFilesTarget(context, relative)
                else appFilesTarget(context, relative.removePrefix("files/"))
            staged += File(pending, "payload/$relative") to target
        }
        try {
            RestoreFileTransaction.install(
                transaction = transaction,
                targets = targets,
                stagedToTargets = staged,
                identifyTarget = { targetRelative(context, it) },
                resolveTarget = { resolveTarget(context, it) },
                validateInstalledState = { if (manifest.database) DatabaseBackup.validate(db) },
            )
        } catch (failure: Throwable) {
            if (pending.exists() && !deleteRecursivelyNoFollow(pending)) {
                failure.addSuppressed(IllegalStateException("Cannot discard failed staged restore"))
            }
            throw failure
        }
    }

    private fun appFilesTarget(context: Context, relative: String): File {
        return RestoreFileTransaction.resolveUnderRoot(context.filesDir, relative)
    }

    private fun targetRelative(context: Context, file: File): String {
        // 按目标所属根目录明确编码：filesDir 下用相对路径，数据库目录下用
        // db/ 前缀。兄弟目录之间 relativeTo 会得到 ../databases/...，回滚
        // 时会被目录边界校验拒绝，原库就取不回来。
        val canonical = file.canonicalFile
        val filesRoot = context.filesDir.canonicalFile
        if (canonical.path.startsWith(filesRoot.path + File.separator)) {
            return canonical.relativeTo(filesRoot).invariantSeparatorsPath
        }
        val dbDir = requireNotNull(context.getDatabasePath("rikka_hub").parentFile).canonicalFile
        if (canonical.parentFile == dbDir) return "db/${canonical.name}"
        error("Restore target is outside files and database directories: $file")
    }

    private fun recoverInterruptedInstall(context: Context, root: File) {
        val transaction = File(root, "installing")
        if (!transaction.exists()) return
        if (File(transaction, "COMMITTED").isFile) {
            RestoreFileTransaction.finalizeCommitted(transaction, File(root, "pending"))
        } else {
            rollback(context, transaction)
            // 回滚后暂存区已失效：留下 `pending/` 会让下次启动再读 manifest、
            // 去校验一份已经不存在的库，而这个路径在 attachBaseContext 里 —— 抛异常就是启动即崩。
            // 改名保留数据（可人工取回），但不再参与启动逻辑。改名删都失败时再换
            // 一个时间戳改名一次；仍失败必须记日志——`pending/` 留着就是下次启动即崩。
            val pending = File(root, "pending")
            if (pending.exists() &&
                !pending.renameTo(File(root, "pending.failed-${System.currentTimeMillis()}"))
            ) {
                if (deleteRecursivelyNoFollow(pending)) {
                    AppLog.w(TAG, "recoverInterruptedInstall: removed un-renamable pending dir")
                } else if (!pending.renameTo(File(root, "pending.failed-${System.currentTimeMillis()}-retry"))) {
                    AppLog.e(TAG, "recoverInterruptedInstall: cannot remove pending dir ${pending.absolutePath}; next launch will read its manifest and crash")
                }
            }
        }
    }

    private fun rollback(context: Context, transaction: File) {
        RestoreFileTransaction.rollback(transaction) { resolveTarget(context, it) }
    }

    private fun resolveTarget(context: Context, path: String): File {
        if (path.startsWith("db/")) {
            return RestoreFileTransaction.resolveUnderRoot(
                requireNotNull(context.getDatabasePath("rikka_hub").parentFile),
                path.removePrefix("db/"),
            )
        }
        if (path.startsWith("../")) {
            // 旧版日志把数据库路径编码成相对 filesDir 的 ../databases/...：
            // 规范化后只接受落在 filesDir 或数据库目录内的目标，使已写出的
            // 旧日志仍能把原库取回来，其余逃逸路径一律拒绝。
            val canonical = File(context.filesDir, path).canonicalFile
            val filesRoot = context.filesDir.canonicalFile
            val dbDir = requireNotNull(context.getDatabasePath("rikka_hub").parentFile).canonicalFile
            check(canonical.path.startsWith(filesRoot.path + File.separator) ||
                canonical.parentFile == dbDir) {
                "Legacy restore target escaped directory boundary: $path"
            }
            check(!java.nio.file.Files.isSymbolicLink(canonical.toPath())) {
                "Restore target is a symbolic link"
            }
            return canonical
        }
        return appFilesTarget(context, path)
    }

    /**
     * 落一条恢复失败标记：安装校验失败被隔离、或逻辑段提交与补提交都失败时，
     * 恢复实际上没有生效。标记由启动后 [consumeRestoreFailure] 取走并明示用户，
     * 避免此前「恢复已暂存、重启生效」的成功提示与实际结果对不上还无人告知。
     */
    private fun recordRestoreFailure(root: File) {
        runCatching {
            root.mkdirs()
            File(root, FAILURE_MARKER).writeText(System.currentTimeMillis().toString())
        }.onFailure { AppLog.e(TAG, "cannot record restore failure marker", it) }
    }

    /** 取走恢复失败标记（有标记返回 true 并删除，只提示一次）。 */
    fun consumeRestoreFailure(context: Context): Boolean {
        val marker = File(root(context), FAILURE_MARKER)
        if (!marker.isFile) return false
        marker.delete()
        return true
    }

    private fun quarantinePending(root: File, pending: File, failure: Throwable) {
        val quarantined = File(root, "pending.failed-${System.currentTimeMillis()}")
        if (pending.renameTo(quarantined)) {
            AppLog.e(TAG, "applyAtStartup: staged restore failed validation; quarantined as ${quarantined.name}", failure)
            recordRestoreFailure(root)
        } else if (deleteRecursivelyNoFollow(pending)) {
            AppLog.e(TAG, "applyAtStartup: staged restore failed validation and could not be quarantined; removed", failure)
            recordRestoreFailure(root)
        } else {
            AppLog.e(TAG, "applyAtStartup: cannot quarantine invalid staged restore ${pending.absolutePath}", failure)
            throw failure
        }
    }

    private fun encodeManifestPath(path: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(path.toByteArray(Charsets.UTF_8))

    private fun decodeManifestPath(value: String): String =
        String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)

    internal fun safeArchivePath(path: String): String {
        require(path.isNotBlank() && '\\' !in path && !path.startsWith('/') && '\u0000' !in path)
        val segments = path.split('/')
        require(segments.none { it.isBlank() || it == "." || it == ".." }) { "Unsafe archive path: $path" }
        require(segments.first() in allowedFileRoots) { "Unsupported attachment path: $path" }
        return segments.joinToString("/")
    }

    private fun refuseIfOtherAppProcess(context: Context) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val prefix = context.packageName
        check(manager.runningAppProcesses.orEmpty().none { it.pid != Process.myPid() &&
            (it.processName == prefix || it.processName.startsWith("$prefix:")) }) {
            "Another app process is active; refusing restore"
        }
    }

    private inline fun <T> withInstallLock(root: File, action: () -> T): T =
        processInstallLock.withLock {
            check(!Files.isSymbolicLink(root.toPath())) { "Restore root is a symbolic link" }
            check(root.isDirectory || root.mkdirs()) { "Cannot create restore staging root" }
            val lockFile = File(root, "install.lock")
            check(!Files.isSymbolicLink(lockFile.toPath())) { "Restore install lock is a symbolic link" }
            RandomAccessFile(lockFile, "rw").channel.use { channel ->
                channel.lock().use { action() }
            }
        }

    private fun root(context: Context) = File(context.noBackupFilesDir, ROOT)

    private fun durableWrite(file: File, text: String) {
        val temp = File(file.parentFile, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        FileOutputStream(temp).use { it.write(text.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        move(temp, file)
    }

    private fun move(source: File, target: File) {
        val parent = requireNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        try { Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { error("Filesystem does not support atomic restore rename") }
    }

    private fun moveNew(source: File, target: File) {
        val parent = requireNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        try { Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { error("Filesystem does not support atomic restore rename") }
    }
}
