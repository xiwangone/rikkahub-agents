package me.rerere.rikkahub.data.sync

import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.log.AppLog
import android.content.Context
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.sync.s3.S3Client
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.R
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TAG = "S3Sync"

/** 备份列表最多展示的条数：桶内更多时只取最近 N 个，UI 提示截断。 */
private const val MAX_LISTED_BACKUP_FILES = 1000
private const val MAX_LIST_PAGES = 1000

// 7 个构造依赖 = 既有 6 个 + 新增的逻辑备份段；
// 拆成参数对象只会引入一层不必要的间接 —— 所有字段都是本类直接使用的稳定依赖。
@Suppress("TooManyFunctions", "LongParameterList")
class S3Sync(
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val context: Context,
    private val httpClient: HttpClient,
    private val appDatabase: AppDatabase,
    private val backupEncryptionManager: BackupEncryptionManager,
    private val logicalBackup: LogicalBackup,
    private val restoreSnapshotStore: RestoreSnapshotStore,
) {
    private fun getS3Client(config: S3Config): S3Client {
        // 没写协议的 endpoint 默认补 https，避免签名头与备份元数据走明文 http。
        return S3Client(config.withHttpsByDefault(), httpClient)
    }

    suspend fun testS3(config: S3Config) = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        // Test by listing objects with max 1 result
        client.listObjects(maxKeys = 1).getOrThrow()
        AppLog.i(TAG, "testS3: Connection successful")
    }

    suspend fun backupToS3(
        config: S3Config,
        onProgress: ((BackupProgress) -> Unit)? = null,
    ): BackupStats = withContext(Dispatchers.IO) {
        ensureActive()
        // 展开交给 prepareBackupFile：它需要先看**原始勾选**做旧配置兼容判断。
        // 网络备份按迁移包逻辑：含明文密钥（settings apiKey / 逻辑域凭据）→ 必须整包口令加密。
        // 口令在任务开始时冻结，打包期间关开关也不降级为明文上传。
        val backupPassword = requireBackupEncryption()
        onProgress?.invoke(BackupProgress(BackupProgressStage.PACKAGING))
        val prepared = prepareBackupFile(config)
        val plainFile = prepared.file
        // The plaintext zip exists from here on: cancellation or failure at
        // any later step must still remove it (and the encrypted artifact).
        var uploadFile: File? = null
        try {
            ensureActive()
            onProgress?.invoke(BackupProgress(BackupProgressStage.ENCRYPTING, 0L, plainFile.length()))
            // 加密失败时明文包不能留在 cacheDir
            val file = runCatching { backupEncryptionManager.encryptRequired(plainFile, backupPassword) }
                .onFailure { if (plainFile.exists()) plainFile.delete() }
                .getOrThrow()
            uploadFile = file
            ensureActive()
            val client = getS3Client(config)
            val key = "rikkahub_backups/${file.name}"

            try {
                val total = file.length()
                onProgress?.invoke(BackupProgress(BackupProgressStage.UPLOADING, 0L, total))
                AppLog.i(TAG, "backupToS3: uploading ${file.name} (${total.fileSizeToString()})")
                client.putObject(
                    key = key,
                    file = file,
                    contentType = "application/zip"
                ).getOrThrow()
                onProgress?.invoke(BackupProgress(BackupProgressStage.UPLOADING, total, total))

                AppLog.i(TAG, "backupToS3: Uploaded ${file.name} (${file.length().fileSizeToString()})")
                // 统计随返回值交给 UI：有解不开的凭证必须让用户知道
                prepared.toStats()
            } finally {
                if (plainFile.exists()) plainFile.delete()
                if (file != plainFile && file.exists()) file.delete()
            }
        } finally {
            if (plainFile.exists()) plainFile.delete()
            uploadFile?.let { if (it != plainFile && it.exists()) it.delete() }
            // A partially written encrypted artifact from a cancelled encrypt
            // step is not returned, so remove it by its deterministic name.
            val partialEnc = java.io.File(plainFile.parentFile, plainFile.name + ".enc")
            if (partialEnc.exists()) partialEnc.delete()
        }
    }

    /** 分页拉取全部备份对象，按时间倒序只返回最近 [MAX_LISTED_BACKUP_FILES] 个。 */
    suspend fun listBackupFiles(config: S3Config): S3BackupFileList = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        // 固定容量容器保留最近项：桶内对象再多也不全量累积进内存。
        val recent = java.util.PriorityQueue<S3BackupItem>(
            MAX_LISTED_BACKUP_FILES,
            compareBy { it.lastModified },
        )
        var totalCount = 0
        var continuationToken: String? = null
        val seenTokens = mutableSetOf<String>()
        var pages = 0
        do {
            check(++pages <= MAX_LIST_PAGES) { "S3 listing exceeded $MAX_LIST_PAGES pages" }
            val result = client.listObjects(
                prefix = "rikkahub_backups/",
                maxKeys = 1000,
                continuationToken = continuationToken,
            ).getOrThrow()
            result.objects
                .filter {
                    it.key.startsWith("rikkahub_backups/backup_") &&
                        (it.key.endsWith(".zip") || it.key.endsWith(".enc"))
                }
                .forEach { obj ->
                    totalCount++
                    val item = S3BackupItem(
                        key = obj.key,
                        displayName = obj.key.substringAfterLast("/"),
                        size = obj.size,
                        lastModified = obj.lastModified ?: Instant.EPOCH,
                    )
                    if (recent.size < MAX_LISTED_BACKUP_FILES) {
                        recent.add(item)
                    } else if (item.lastModified > recent.peek().lastModified) {
                        recent.poll()
                        recent.add(item)
                    }
                }
            continuationToken = if (result.isTruncated) {
                val next = result.nextContinuationToken
                check(!next.isNullOrBlank()) {
                    "S3 listing is truncated but returned no continuation token"
                }
                check(seenTokens.add(next)) { "S3 listing repeated a continuation token" }
                next
            } else {
                null
            }
        } while (continuationToken != null)

        val sorted = recent.sortedByDescending { it.lastModified }
        if (totalCount > MAX_LISTED_BACKUP_FILES) {
            AppLog.w(TAG, "listBackupFiles: $totalCount backups found, showing only the most recent $MAX_LISTED_BACKUP_FILES")
        }
        S3BackupFileList(items = sorted, totalCount = totalCount)
    }

    suspend fun restoreFromS3(
        config: S3Config,
        item: S3BackupItem,
        onProgress: ((BackupProgress) -> Unit)? = null,
    ): RestoreOutcome = withContext(Dispatchers.IO) {
        ensureActive()
        // 旧配置兼容判断必须在展开前取：展开会把旧 FILES 抹掉，之后就认不出旧配置了。
        val includeSettings = config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        val client = getS3Client(config)
        val backupFile = uniqueRestoreCacheFile(context.cacheDir, item.displayName)
            ?: throw IllegalArgumentException("Unsafe backup file name: ${item.displayName}")
        var keepForPassword = false
        var outcome: RestoreOutcome? = null

        try {
            // Download backup file directly to file to avoid OOM
            onProgress?.invoke(BackupProgress(BackupProgressStage.DOWNLOADING))
            AppLog.i(TAG, "restoreFromS3: Downloading ${item.displayName}")
            client.downloadObjectToFile(item.key, backupFile).getOrThrow()
            ensureActive()
            onProgress?.invoke(BackupProgress(BackupProgressStage.DECRYPTING, 0L, backupFile.length()))

            AppLog.i(TAG, "restoreFromS3: Downloaded ${backupFile.length().fileSizeToString()}")

            // 若为加密容器则用记住口令解密；缺口令/口令错 → 保留文件并抛 NeedsPassword。
            // 结构损坏（BackupCorruptException）与口令无关：直接失败，不要转成
            // "需输口令"让用户反复试口令。
            val plainFile =
                try {
                    backupEncryptionManager.maybeDecrypt(backupFile)
                } catch (e: BackupCorruptException) {
                    throw e
                } catch (e: IllegalStateException) {
                    throw BackupNeedsPasswordException(
                        message = e.message ?: "Backup is encrypted",
                        encFile = backupFile,
                        cause = e,
                    )
                } catch (e: IllegalArgumentException) {
                    throw BackupNeedsPasswordException(
                        message = e.message ?: "Backup is encrypted",
                        encFile = backupFile,
                        cause = e,
                    )
                }
            try {
                outcome = restoreFromBackupFile(plainFile, config, includeSettings)
            } finally {
                if (plainFile != backupFile) {
                    deleteTempOrLog(TAG, plainFile, "decrypted backup")
                }
            }
            // 恢复成功后才清理下载文件（NeedsPassword 场景保留供输口令后解密）
            if (backupFile.exists()) {
                if (deleteTempOrLog(TAG, backupFile, "downloaded backup")) {
                    AppLog.i(TAG, "restoreFromS3: Cleaned up temporary backup file")
                }
            }
            return@withContext requireNotNull(outcome)
        } catch (e: BackupNeedsPasswordException) {
            keepForPassword = true
            throw e
        } finally {
            // 其余失败重试时都会重新下载，残留文件无用，清理掉
            if (!keepForPassword && backupFile.exists()) backupFile.delete()
        }
    }

    /**
     * 用显式口令恢复 S3 加密备份。[cachedEncFile] 为之前 restoreFromS3 抛
     * [BackupNeedsPasswordException] 时保留的已下载文件；为空则重新下载。
     */
    suspend fun restoreFromS3WithPassword(
        config: S3Config,
        item: S3BackupItem,
        password: String,
        cachedEncFile: File? = null,
    ): RestoreOutcome = withContext(Dispatchers.IO) {
        // 旧配置兼容判断必须在展开前取：展开会把旧 FILES 抹掉，之后就认不出旧配置了。
        val includeSettings = config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        val client = getS3Client(config)
        val backupFile = cachedEncFile?.takeIf { it.exists() }
            ?: (uniqueRestoreCacheFile(context.cacheDir, item.displayName)
                ?: throw IllegalArgumentException("Unsafe backup file name: ${item.displayName}"))

        try {
            if (!backupFile.exists() || cachedEncFile == null) {
                AppLog.i(TAG, "restoreFromS3WithPassword: Downloading ${item.displayName}")
                client.downloadObjectToFile(item.key, backupFile).getOrThrow()
            }

            val plainFile = backupEncryptionManager.maybeDecrypt(backupFile, password = password)
            val outcome = try {
                restoreFromBackupFile(plainFile, config, includeSettings)
            } finally {
                if (plainFile != backupFile) {
                    deleteTempOrLog(TAG, plainFile, "decrypted backup")
                }
            }
            // 解密/恢复成功后才清理已下载的加密包：口令输错时保留文件供重试，
            // 否则每次输错都要把整个备份重新下载一遍。
            if (backupFile.exists()) {
                if (deleteTempOrLog(TAG, backupFile, "downloaded backup")) {
                    AppLog.i(TAG, "restoreFromS3WithPassword: Cleaned up temporary backup file")
                }
            }
            outcome
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackupCorruptException) {
            AppLog.w(TAG, "restoreFromS3WithPassword: backup file is damaged, keeping it for inspection: ${backupFile.absolutePath}")
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "restoreFromS3WithPassword: Keeping downloaded backup file for retry: ${backupFile.absolutePath}")
            throw e
        }
    }

    suspend fun deleteS3BackupFile(config: S3Config, item: S3BackupItem) = withContext(Dispatchers.IO) {
        val client = getS3Client(config)
        client.deleteObject(item.key).getOrThrow()
        AppLog.i(TAG, "deleteS3BackupFile: Deleted ${item.key}")
    }

    /**
     * @param requireEncryption 含明文密钥的包是否要求记住口令加密。恢复前快照传 false：
     * 快照最终一定加密（记住口令或一次性随机口令），明文中间产物加密后立即删除。
     */
    suspend fun prepareBackupFile(
        config: S3Config,
        requireEncryption: Boolean = true,
        includeSettingsOverride: Boolean? = null,
    ): PreparedBackup = withContext(Dispatchers.IO) {
        cleanupStaleBackupTemps(context.cacheDir)
        // 兼容判断在入口先取一次；withLegacyExpanded 保留 FILES 标记，展开后再判也成立。
        // （3.0.3 发布包在 activeS3Config() 里提前展开且抹掉了 FILES，导致 settings.json 被静默丢弃。）
        val wantSettings = includeSettingsOverride ?: config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
        val backupFile = File(context.cacheDir, "backup_$timestamp-${java.util.UUID.randomUUID().toString().take(8)}.zip")

        if (backupFile.exists()) {
            backupFile.delete()
        }

        val itemNames = config.items.map { it.name }
        // settings.json 含 provider apiKey；逻辑域是明文 JSON —— 任一被选中都必须整包加密。
        // 旧配置默认带 settings.json（wantSettings），同样必须加密。校验时冻结本次口令
        // 并随产物返回，加密步骤只认快照；不含敏感段时按开关状态决定是否加密。
        // requireEncryption=false 的快照路径自带加密逻辑，这里不冻结口令。
        val encryptionPassword = when {
            !requireEncryption -> null
            LogicalDomains.anySelected(itemNames) || wantSettings -> requireBackupEncryption()
            else -> backupEncryptionManager.snapshotOptionalPassword()
        }

        var logical = LogicalExport()
        var excludedEntryCount = 0
        // 逻辑域展开与加密口令同一时刻冻结，打包期间开关变化不改变归档项。
        val effectiveLogicalItems =
            if (!requireEncryption || encryptionPassword != null) {
                LogicalDomains.expandImpliedForEncryptedBackup(itemNames)
            } else {
                itemNames
            }

        // Create zip file and backup data
        var zipSucceeded = false
        try {
            BoundedBackupZipOutputStream(BufferedOutputStream(FileOutputStream(backupFile), 64 * 1024)).use { zipOut ->
                // 只有勾了 SETTINGS（或旧式配置）才带 settings.json，否则「只勾提供商/凭证」
                // 会顺带备份并恢复整份设置，粒度形同虚设。
                if (wantSettings) {
                    val redactedSettings =
                        me.rerere.rikkahub.data.datastore.withRedactedProviderSecretsForBackup(
                            settingsStore.settingsFlow.value,
                        )
                    addVirtualFileToZip(
                        zipOut = zipOut,
                        name = "settings.json",
                        content = json.encodeToString(redactedSettings)
                    )
                }

                // Backup database files
                if (config.items.contains(S3Config.BackupItem.DATABASE)) {
                    val snapshot = File.createTempFile("backup-db-", ".sqlite", context.cacheDir)
                    try {
                        check(snapshot.delete()) { "Cannot prepare database snapshot destination" }
                        DatabaseBackup.createSnapshot(appDatabase.openHelper.writableDatabase, snapshot)
                        // Preserve the historic archive member name for existing ZIP/Zip4j readers.
                        addFileToZip(zipOut, snapshot, DatabaseBackup.ARCHIVE_DATABASE)
                    } finally {
                        deleteTempOrLog(TAG, snapshot, "database snapshot")
                    }
                }

                excludedEntryCount = addSelectedFoldersToZip(zipOut, config)

                // 按域逻辑备份：明文 JSON 写进 migration/ 段（整包随后由口令加密）
                logical = logicalBackup.writeTo(zipOut, effectiveLogicalItems)
            }
            zipSucceeded = true
        } finally {
            // 半成品含明文密钥，不能留在 cacheDir 等过期清理
            if (!zipSucceeded && backupFile.exists()) backupFile.delete()
        }

        if (requireEncryption && !logical.isEmpty && encryptionPassword == null) {
            backupFile.delete()
            error("Backup contains plaintext logical sections but no encryption passphrase was frozen")
        }
        AppLog.i(
            TAG,
            "prepareBackupFile: Created backup file ${backupFile.name} (${backupFile.length().fileSizeToString()})"
        )
        PreparedBackup(
            file = backupFile,
            credentialCount = logical.credentialCount,
            undecryptableCredentials = logical.undecryptableCredentials,
            keyboardSettingsError = logical.keyboardSettingsError,
            providersIncluded = logical.providersIncluded,
            encryptionPassword = encryptionPassword,
            excludedEntryCount = excludedEntryCount,
        )
    }


    /** 源文件是否可安全打包：从 filesDir 根校验目录链与文件本身，拒绝符号链接逃逸。 */
    private fun isSafeSource(file: File): Boolean =
        RestoreFileTransaction.isSafeTreeEntry(context.filesDir, file)

    /** 按勾选项把各文件目录写入备份包；返回因符号链接被排除的条目数。 */
    private suspend fun addSelectedFoldersToZip(zipOut: ZipOutputStream, config: S3Config): Int {
        var excluded = 0
        if (config.wants(S3Config.BackupItem.AVATARS)) {
            excluded += addFolderFilesToZip(zipOut, FileFolders.AVATARS)
        }
        if (config.wants(S3Config.BackupItem.CHAT_FILES)) {
            excluded += addFolderFilesToZip(zipOut, FileFolders.UPLOAD)
        }
        if (config.wants(S3Config.BackupItem.SKILLS)) {
            excluded += addFolderRecursiveToZip(zipOut, FileFolders.SKILLS)
        }
        if (config.wants(S3Config.BackupItem.FONTS_IMAGES)) {
            excluded += addFolderFilesToZip(zipOut, FileFolders.FONTS)
            excluded += addFolderFilesToZip(zipOut, FileFolders.IMAGES)
        }
        if (config.items.contains(S3Config.BackupItem.TOOL_OUTPUTS)) {
            excluded += addFolderRecursiveToZip(zipOut, FileFolders.TOOL_OUTPUTS)
        }
        if (config.wants(S3Config.BackupItem.MEDIA_CREATION)) {
            excluded += addFolderRecursiveToZip(zipOut, FileFolders.MEDIA_CREATION)
        }
        if (config.items.contains(S3Config.BackupItem.WORKSPACE_DOCS)) {
            excluded += backupWorkspaceDocs(zipOut)
            excluded += addSingleRootFileToZip(zipOut, "AGENTS.md")
        }
        if (excluded > 0) {
            AppLog.w(TAG, "prepareBackupFile: excluded $excluded symlinked or escaping source entries")
        }
        return excluded
    }

    private fun addSingleRootFileToZip(zipOut: ZipOutputStream, relativePath: String): Int {
        val file = File(context.filesDir, relativePath)
        if (!file.isFile) return 0
        if (!isSafeSource(file)) return 1
        zipOut.putNextEntry(ZipEntry(relativePath))
        file.inputStream().use { it.copyTo(zipOut) }
        zipOut.closeEntry()
        return 0
    }

    private fun backupWorkspaceDocs(zipOut: ZipOutputStream): Int {
        var excluded = 0
        val workspacesRoot = File(context.filesDir, "workspaces")
        if (!workspacesRoot.isDirectory) return 0
        if (!isSafeSource(workspacesRoot)) return 1
        val excludeDirs = setOf("node_modules", "local-models", "cache", ".gradle", "build", ".git", "dist", ".next", ".venv")
        workspacesRoot.listFiles().orEmpty().forEach { wsDir ->
            val filesLayer = File(wsDir, "files")
            if (!wsDir.isDirectory || !filesLayer.isDirectory) return@forEach
            if (!isSafeSource(wsDir) || !isSafeSource(filesLayer)) { excluded++; return@forEach }
            val wsName = wsDir.name
            filesLayer.listFiles().orEmpty().forEach { top ->
                val name = top.name
                if (name in excludeDirs || name == "tmp" || name == "linux") return@forEach
                if (!isSafeSource(top)) { excluded++; return@forEach }
                if (top.isFile) {
                    addFileToZip(zipOut, top, "workspaces/$wsName/files/$name")
                } else if (top.isDirectory) {
                    excluded += addDirectoryToZip(zipOut, top, top, "workspaces/$wsName/files/$name/")
                }
            }
        }
        return excluded
    }

    /** 校验并返回本次任务冻结使用的口令。 */
    private fun requireBackupEncryption(): String =
        backupEncryptionManager.requireUsablePassphrase(
            context.getString(R.string.backup_encryption_required),
        )

    // 参数化后分支增多触发 detekt 阈值（与仓内既有先例同口径）
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun restoreFromBackupFile(
        backupFile: File,
        config: S3Config,
        includeSettings: Boolean,
    ): RestoreOutcome = withContext(Dispatchers.IO) {
        AppLog.i(TAG, "restoreFromBackupFile: Starting restore from ${backupFile.absolutePath}")
        val snapshot = createPreRestoreSnapshot(backupFile, config, includeSettings)

        // 恢复条目计数：逐条 i 行收敛为结束时的一条汇总行（"Processing entry"
        // 每条 1 行、跳过条目每条 1 行是恢复 N 个文件 = O(N) 条的主因）。
        // 数据库/设置类条目经 extractFile 静默处理，不单独计数，故
        // processed - skipped 为其余静默处理条目数。
        val counts = RestoreEntryCounts()

        // Do not replace a live database in this process. Database members are validated in a
        // private staging directory and installed by Application before Room starts next launch.
        var databaseStage: File? = null
        fun stage(): File = databaseStage ?: PendingDatabaseRestore.createStage(context).also { databaseStage = it }
        // 逻辑段（明文，整包口令加密）只暂存，等新库安装、Room 打开后写回。
        val logicalEntries = mutableMapOf<String, String>()
        val jsonBudget = BackupJsonBudget()
        var stagedLogicalId: String? = null
        var logicalCommitted = false

        @Suppress("TooGenericExceptionCaught")
        try {
            BoundedBackupZipInputStream(BufferedInputStream(FileInputStream(backupFile), 64 * 1024)).use { zipIn ->
                var entry: ZipEntry?
                while (zipIn.nextEntry.also { entry = it } != null) {
                    ensureActive()
                    entry?.let { zipEntry ->
                        counts.processed++

                        when (zipEntry.name) {
                            "settings.json" -> {
                                // includeSettings 是**展开前**算好的；展开后 items 里已没有 FILES。
                                if (includeSettings) {
                                    val settingsJson = jsonBudget.readText(zipIn)
                                    AppLog.i(TAG, "restoreFromBackupFile: Restoring settings")
                                    try {
                                        val migratedJson = SettingsJsonMigrator.migrate(settingsJson)
                                        val settings = me.rerere.rikkahub.data.datastore.withSanitizedProvidersFromBackup(
                                            json.decodeFromString<Settings>(migratedJson),
                                        )
                                        PendingDatabaseRestore.stageSettings(context, stage(), settings)
                                        AppLog.i(TAG, "restoreFromBackupFile: Settings restored successfully")
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        AppLog.e(TAG, "restoreFromBackupFile: Failed to restore settings", e)
                                        throw Exception("Failed to restore settings: ${e.message}", e)
                                    }
                                } else {
                                    skipEntry(zipEntry, counts)
                                }
                            }

                        "rikka_hub.db", "rikka_hub-wal", "rikka_hub-shm" -> {
                            if (config.items.contains(S3Config.BackupItem.DATABASE)) {
                                PendingDatabaseRestore.extractEntry(stage(), zipEntry.name, zipIn)
                            } else {
                                skipEntry(zipEntry, counts)
                            }
                        }

                        // migration/ 段（按域逻辑备份）→ 暂存，启动后写回
                        else -> {
                            if (zipEntry.name.trimStart('/').startsWith(MigrationPackage.DIR + "/")) {
                                val normalizedName = zipEntry.name.trimStart('/')
                                val selectedNames = config.items.map { it.name }.toSet()
                                if (LogicalDomains.shouldRestoreEntry(normalizedName, selectedNames)) {
                                    logicalEntries[normalizedName] =
                                        jsonBudget.readText(zipIn)
                                } else {
                                    skipEntry(zipEntry, counts)
                                }
                            } else if (zipEntry.name == "AGENTS.md") {
                                // 根文件没有目录段，先按完整成员名处理。
                                if (config.items.contains(S3Config.BackupItem.WORKSPACE_DOCS)) {
                                    PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                } else {
                                    skipEntry(zipEntry, counts)
                                }
                            } else {
                                // 逐项还原：条目落在哪个目录，就要求本次勾了对应项
                                val folder = zipEntry.name.substringBefore('/', "")
                                when (folder) {
                                    FileFolders.AVATARS -> if (config.wants(S3Config.BackupItem.AVATARS)) {
                                        if (zipEntry.name.removePrefix("${FileFolders.AVATARS}/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                    } else skipEntry(zipEntry, counts)

                                    FileFolders.UPLOAD -> if (config.wants(S3Config.BackupItem.CHAT_FILES)) {
                                        if (zipEntry.name.removePrefix("${FileFolders.UPLOAD}/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                    } else skipEntry(zipEntry, counts)

                                    FileFolders.SKILLS -> if (config.wants(S3Config.BackupItem.SKILLS)) {
                                        PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                    } else skipEntry(zipEntry, counts)

                                    FileFolders.TOOL_OUTPUTS -> if (config.items.contains(S3Config.BackupItem.TOOL_OUTPUTS)) {
                                        PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                    } else skipEntry(zipEntry, counts)

                                    "workspaces" -> if (config.items.contains(S3Config.BackupItem.WORKSPACE_DOCS)) {
                                        PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                    } else skipEntry(zipEntry, counts)

                                    FileFolders.MEDIA_CREATION -> if (config.wants(S3Config.BackupItem.MEDIA_CREATION)) {
                                        PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                    } else {
                                        skipEntry(zipEntry, counts)
                                    }

                                    FileFolders.FONTS, FileFolders.IMAGES ->
                                        if (config.wants(S3Config.BackupItem.FONTS_IMAGES)) {
                                            if (zipEntry.name.removePrefix("$folder/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                                        } else skipEntry(zipEntry, counts)

                                    else -> skipEntry(zipEntry, counts)
                                }
                            }
                        }
                    }

                    zipIn.closeEntry()
                }
            }
        }

            val logicalSectionCount = logicalEntries.keys.count {
                it != "${MigrationPackage.DIR}/${MigrationPackage.MANIFEST_NAME}"
            }
            val stagedContent = databaseStage?.let { PendingDatabaseRestore.hasStagedContent(it) } == true
            if (!stagedContent && logicalSectionCount == 0) {
                throw BackupCorruptException(
                    "Restore archive contains no selected content " +
                        "(processed ${counts.processed} entries, skipped ${counts.skipped}" +
                        (if (counts.skippedNames.isEmpty()) "" else ": ${counts.skippedNames.joinToString()}") +
                        ")",
                )
            }
            if (logicalEntries.isNotEmpty()) {
                stagedLogicalId = PendingLogicalApply.stage(context, logicalEntries)
            }
            val stage = databaseStage
            if (stage != null && stagedContent) {
                PendingDatabaseRestore.prepareForPublish(context, stage)
                PendingDatabaseRestore.publish(context, stage, logicalId = stagedLogicalId)
            } else if (stage != null) {
                PendingDatabaseRestore.discardStage(stage)
                databaseStage = null
            }
            stagedLogicalId?.let { id ->
                PendingLogicalApply.commitStaged(context, id)
                logicalCommitted = true
            }
            val pendingDir = File(context.noBackupFilesDir, "pending-db-restore/pending")
            AppLog.i(
                TAG,
                "restoreFromBackupFile: Restore staged " +
                    "(processed ${counts.processed} entries, skipped ${counts.skipped}, " +
                    "logical sections $logicalSectionCount)",
            )
            RestoreOutcome(
                stagedDatabase = stagedContent &&
                    File(pendingDir, DatabaseBackup.ARCHIVE_DATABASE).isFile,
                stagedFileCount = if (stagedContent) {
                    File(pendingDir, "payload").walkTopDown().count { it.isFile }
                } else {
                    0
                },
                logicalSectionCount = logicalSectionCount,
                skippedEntryCount = counts.skipped,
                skippedEntryNames = counts.skippedNames.toList(),
                snapshotCreated = snapshot != null,
                snapshotUndecryptableCredentials = snapshot?.undecryptableCredentials ?: 0,
            )
        } catch (failure: Throwable) {
            val publishedThisCall = databaseStage?.exists() == false
            databaseStage?.let { PendingDatabaseRestore.discardStage(it) }
            if (publishedThisCall && !logicalCommitted) PendingDatabaseRestore.discardPending(context)
            if (!logicalCommitted) {
                stagedLogicalId?.let { PendingLogicalApply.discardStaged(context, it) }
            }
            throw failure
        }
    }

    /**
     * 整份覆盖（设置/数据库/逻辑域）前先快照本机现状；快照失败抛错中止恢复，
     * 不得在没有退回点的情况下继续覆盖。快照范围 = 本次勾选 + 全部逻辑域。
     */
    private suspend fun createPreRestoreSnapshot(
        backupFile: File,
        config: S3Config,
        includeSettings: Boolean,
    ): RestoreSnapshotResult? {
        val selectedNames = config.items.map { it.name }
        if (!restoreNeedsSnapshot(listZipEntryNames(backupFile), selectedNames, includeSettings)) return null
        val snapshotItems =
            (config.items + S3Config.BackupItem.entries.filter { it.name in LogicalDomains.ALL })
                .distinct()
        return restoreSnapshotStore.create {
            prepareBackupFile(
                config.copy(items = snapshotItems),
                requireEncryption = false,
                includeSettingsOverride = includeSettings,
            )
        }
    }

    private fun addFileToZip(zipOut: ZipOutputStream, file: File, entryName: String) {
        FileInputStream(file).use { fis ->
            val zipEntry = ZipEntry(entryName)
            zipOut.putNextEntry(zipEntry)
            fis.copyTo(zipOut, bufferSize = 64 * 1024)
            zipOut.closeEntry()
            // 每文件 1 条 d：一次备份 N 个文件 = O(N) 条，release 下只在 debug 开时记。
            if (Logging.isDebugLoggingEnabled()) {
                AppLog.d(TAG, "addFileToZip: Added $entryName (${file.length()} bytes) to zip")
            }
        }
    }

    private fun addDirectoryToZip(
        zipOut: ZipOutputStream,
        rootDir: File,
        currentDir: File,
        entryPrefix: String,
    ): Int {
        var excluded = 0
        currentDir.listFiles()?.forEach { file ->
            if (!isSafeSource(file) || !RestoreFileTransaction.isSafeTreeEntry(rootDir, file)) {
                excluded++
                return@forEach
            }
            if (file.isDirectory) {
                excluded += addDirectoryToZip(
                    zipOut = zipOut,
                    rootDir = rootDir,
                    currentDir = file,
                    entryPrefix = entryPrefix,
                )
            } else if (file.isFile) {
                val relativePath = file.relativeTo(rootDir).invariantSeparatorsPath
                addFileToZip(zipOut, file, "$entryPrefix$relativePath")
            }
        }
        return excluded
    }

    /** 本次备份是否需要 [item] 对应的内容（旧聚合项 FILES 视为"全量"）。 */
    private fun S3Config.wants(item: S3Config.BackupItem): Boolean =
        items.any { it == item || it == S3Config.BackupItem.FILES }

    /** 只打包目录顶层文件（avatars/upload/fonts/images 的旧打包语义）。 */
    private fun addFolderFilesToZip(zipOut: ZipOutputStream, folder: String): Int {
        var excluded = 0
        val dir = File(context.filesDir, folder)
        if (!dir.exists() || !dir.isDirectory) {
            AppLog.w(TAG, "addFolderFilesToZip: $folder does not exist or is not a directory")
            return 0
        }
        if (!isSafeSource(dir)) return 1
        AppLog.i(TAG, "addFolderFilesToZip: Backing up $folder from ${dir.absolutePath}")
        dir.listFiles().orEmpty().forEach { file ->
            if (!isSafeSource(file)) { excluded++; return@forEach }
            if (file.isFile) {
                addFileToZip(zipOut, file, "$folder/${file.name}")
            }
        }
        return excluded
    }

    /** 递归打包整个目录（skills 等带子结构的目录）。 */
    private fun addFolderRecursiveToZip(zipOut: ZipOutputStream, folder: String): Int {
        val dir = File(context.filesDir, folder)
        if (!dir.exists() || !dir.isDirectory) {
            AppLog.w(TAG, "addFolderRecursiveToZip: $folder does not exist or is not a directory")
            return 0
        }
        AppLog.i(TAG, "addFolderRecursiveToZip: Backing up $folder from ${dir.absolutePath}")
        if (!isSafeSource(dir)) return 1
        return addDirectoryToZip(
            zipOut = zipOut,
            rootDir = dir,
            currentDir = dir,
            entryPrefix = "$folder/",
        )
    }

    // 恢复时跳过一个条目：计数并保留有界名单，供结果如实报告部分恢复。
    private fun skipEntry(zipEntry: ZipEntry, counts: RestoreEntryCounts) {
        if (zipEntry.isDirectory) return
        counts.skipped++
        if (counts.skippedNames.size < 20) counts.skippedNames += zipEntry.name
    }

    private fun addVirtualFileToZip(zipOut: ZipOutputStream, name: String, content: String) {
        val zipEntry = ZipEntry(name)
        zipOut.putNextEntry(zipEntry)
        zipOut.write(content.toByteArray())
        zipOut.closeEntry()
        AppLog.i(TAG, "addVirtualFileToZip: $name (${content.length} bytes)")
    }
}

data class S3BackupItem(
    val key: String,
    val displayName: String,
    val size: Long,
    val lastModified: Instant,
)

/** S3 备份列表：[items] 为按时间倒序的最近 N 个，[totalCount] 为桶内备份总数。 */
data class S3BackupFileList(
    val items: List<S3BackupItem>,
    val totalCount: Int,
) {
    /** 桶内备份多于展示上限时为 true，UI 据此提示“仅显示最近 N 个”。 */
    val truncated: Boolean get() = totalCount > items.size
}

/** 未勾选的备份项或嵌套目录条目：不解包，遍历由下一次 nextEntry 推进。 */
@Suppress("UNUSED_PARAMETER")
private fun skipEntry(entry: ZipEntry) = Unit

/**
 * 恢复循环的条目计数：逐条日志收敛为结束时的一条汇总行。
 * 与 WebDavSync.kt 里的同名类形状一致（两文件恢复流程互为镜像，见各自 restoreFromBackupFile）。
 */
private class RestoreEntryCounts {
    var processed = 0
    var skipped = 0
    val skippedNames = mutableListOf<String>()
}
