package me.rerere.rikkahub.data.sync.webdav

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
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkahub.data.sync.BackupCorruptException
import me.rerere.rikkahub.data.sync.BackupJsonBudget
import me.rerere.rikkahub.data.sync.BoundedBackupZipInputStream
import me.rerere.rikkahub.data.sync.BackupEncryptionManager
import me.rerere.rikkahub.data.sync.BackupNeedsPasswordException
import me.rerere.rikkahub.data.sync.BackupProgress
import me.rerere.rikkahub.data.sync.BackupProgressStage
import me.rerere.rikkahub.data.sync.DatabaseBackup
import me.rerere.rikkahub.data.sync.LogicalBackup
import me.rerere.rikkahub.data.sync.LogicalDomains
import me.rerere.rikkahub.data.sync.LogicalExport
import me.rerere.rikkahub.data.sync.MigrationPackage
import me.rerere.rikkahub.data.sync.PendingDatabaseRestore
import me.rerere.rikkahub.data.sync.PendingLogicalApply
import me.rerere.rikkahub.data.sync.RestoreSnapshotStore
import me.rerere.rikkahub.data.sync.listZipEntryNames
import me.rerere.rikkahub.data.sync.restoreNeedsSnapshot
import me.rerere.rikkahub.data.sync.deleteTempOrLog
import me.rerere.rikkahub.data.sync.BackupStats
import me.rerere.rikkahub.data.sync.PreparedBackup
import me.rerere.rikkahub.data.sync.toStats
import me.rerere.rikkahub.data.sync.RestoreFileTransaction
import me.rerere.rikkahub.data.sync.cleanupStaleBackupTemps
import me.rerere.rikkahub.R
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import me.rerere.rikkahub.utils.fileSizeToString
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TAG = "WebDavSync"

// 7 个构造依赖同 S3Sync（既有 6 + 逻辑备份段）
@Suppress("TooManyFunctions", "LongParameterList")
class WebDavSync(
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val context: Context,
    private val httpClient: HttpClient,
    private val appDatabase: AppDatabase,
    private val backupEncryptionManager: BackupEncryptionManager,
    private val logicalBackup: LogicalBackup,
    private val restoreSnapshotStore: RestoreSnapshotStore,
) {
    private fun getClient(config: WebDavConfig): WebDavClient {
        return WebDavClient(config, httpClient)
    }

    suspend fun testConnection(config: WebDavConfig) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        // 备份/列表都会先建目录：测试也先建，否则“目录尚不存在”会被误报成配置错误。
        client.ensureCollectionExists().getOrThrow()
        // Test by listing the root directory
        client.propfind(depth = 0).getOrThrow()
        AppLog.i(TAG, "testConnection: Connection successful")
    }

    suspend fun backup(
        config: WebDavConfig,
        onProgress: ((BackupProgress) -> Unit)? = null,
    ): BackupStats = withContext(Dispatchers.IO) {
        ensureActive()
        // 展开交给 prepareBackupFile：它需要先看**原始勾选**做旧配置兼容判断。
        // 网络备份按迁移包逻辑：包里含明文密钥（settings 的 apiKey、逻辑域凭据），
        // 未开启口令加密时明确拒绝，绝不静默上传明文。口令在任务开始时冻结，
        // 打包期间关开关也不降级为明文上传。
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
            val client = getClient(config)

            try {
                // Ensure the backup directory exists
                AppLog.i(TAG, "backup: ensuring collection exists for ${file.name}")
                client.ensureCollectionExists().getOrThrow()
                val total = file.length()
                onProgress?.invoke(BackupProgress(BackupProgressStage.UPLOADING, 0L, total))
                AppLog.i(TAG, "backup: collection ready, uploading ${file.name} (${total.fileSizeToString()})")

                // Upload the backup file (加密时为 .zip.enc，明文时为原 .zip)
                client.put(
                    path = file.name,
                    file = file,
                    contentType = "application/zip"
                ).getOrThrow()
                onProgress?.invoke(BackupProgress(BackupProgressStage.UPLOADING, total, total))

                AppLog.i(TAG, "backup: Uploaded ${file.name} (${file.length().fileSizeToString()})")
                // 统计随返回值交给 UI：有解不开的凭证必须让用户知道，不能只报“成功”
                prepared.toStats()
            } finally {
                // Clean up temp files（明文 zip 与加密产物都清）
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

    suspend fun listBackupFiles(config: WebDavConfig): List<WebDavBackupItem> = withContext(Dispatchers.IO) {
        val client = getClient(config)

        // Ensure the backup directory exists
        client.ensureCollectionExists().getOrThrow()

        val resources = client.list().getOrThrow()

        resources
            .filter {
                !it.isCollection && it.displayName.startsWith("backup_") &&
                    (it.displayName.endsWith(".zip") || it.displayName.endsWith(".enc"))
            }
            .map { resource ->
                WebDavBackupItem(
                    href = resource.href,
                    displayName = resource.displayName,
                    size = resource.contentLength,
                    lastModified = resource.lastModified ?: Instant.EPOCH
                )
            }
            .sortedByDescending { it.lastModified }
    }

    /** 迁移包：云端上传（文件由 MigrationExporter 产出，内含 migration/ 段，强制加密形态） */
    suspend fun uploadMigrationPackage(config: WebDavConfig, file: File) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        client.ensureCollectionExists().getOrThrow()
        client.put(path = file.name, file = file, contentType = "application/zip").getOrThrow()
        AppLog.i(TAG, "uploadMigrationPackage: Uploaded ${file.name} (${file.length().fileSizeToString()})")
    }

    /** 迁移包：云端列表（migration_ 前缀，强制加密形态 .enc） */
    suspend fun listMigrationFiles(config: WebDavConfig): List<WebDavBackupItem> = withContext(Dispatchers.IO) {
        val client = getClient(config)
        client.ensureCollectionExists().getOrThrow()
        client.list().getOrThrow()
            .filter {
                !it.isCollection && it.displayName.startsWith("migration_") &&
                    it.displayName.endsWith(".enc")
            }
            .map { resource ->
                WebDavBackupItem(
                    href = resource.href,
                    displayName = resource.displayName,
                    size = resource.contentLength,
                    lastModified = resource.lastModified ?: Instant.EPOCH,
                )
            }
            .sortedByDescending { it.lastModified }
    }

    /** 迁移包：下载到缓存（调用方交给 MigrationImporter 恢复，用后即删） */
    suspend fun downloadMigrationPackage(config: WebDavConfig, item: WebDavBackupItem): File = withContext(Dispatchers.IO) {
        val client = getClient(config)
        val target = resolveCacheFile(item.displayName)
            ?: throw IllegalArgumentException("Unsafe migration file name: ${item.displayName}")
        client.downloadToFile(item.displayName, target).getOrThrow()
        target
    }

    suspend fun restore(
        config: WebDavConfig,
        item: WebDavBackupItem,
        onProgress: ((BackupProgress) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        ensureActive()
        // 旧配置兼容判断在入口先取一次；withLegacyExpanded 保留 FILES 标记，展开后再判也成立。
        val includeSettings = config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        val client = getClient(config)
        // item.displayName is server-supplied (WebDavClient already reduces it to a bare
        // basename, but a malicious/misbehaving server is the whole point of not trusting
        // that alone): confirm the resolved path still lands inside cacheDir before using it
        // to build a local file, so a traversal segment can never cause a write elsewhere.
        val backupFile = resolveCacheFile(item.displayName)
            ?: throw Exception("Unsafe backup file name: ${item.displayName}")
        var keepForPassword = false

        try {
            // Download backup file directly to file to avoid OOM
            onProgress?.invoke(BackupProgress(BackupProgressStage.DOWNLOADING))
            AppLog.i(TAG, "restore: Downloading ${item.displayName}")
            client.downloadToFile(item.displayName, backupFile).getOrThrow()
            ensureActive()
            onProgress?.invoke(BackupProgress(BackupProgressStage.DECRYPTING, 0L, backupFile.length()))

            AppLog.i(TAG, "restore: Downloaded ${backupFile.length().fileSizeToString()}")

            // 若为加密容器则用记住口令解密；缺口令/口令错 → 保留已下载文件并抛 NeedsPassword。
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
                // Restore from backup file
                restoreFromBackupFile(plainFile, config, includeSettings)
            } finally {
                // 解密产生的临时明文 zip 清理
                if (plainFile != backupFile) {
                    deleteTempOrLog(TAG, plainFile, "decrypted backup")
                }
            }
            // 恢复成功后才清理下载的备份文件（NeedsPassword 场景保留供输口令后解密）
            if (backupFile.exists()) {
                if (deleteTempOrLog(TAG, backupFile, "downloaded backup")) {
                    AppLog.i(TAG, "restore: Cleaned up temporary backup file")
                }
            }
        } catch (e: BackupNeedsPasswordException) {
            // 保留 backupFile（调用方输口令后用 restoreWithPassword 复用）；本处不再清理
            keepForPassword = true
            throw e
        } finally {
            // 其余失败重试时都会重新下载，残留文件无用，清理掉
            if (!keepForPassword && backupFile.exists()) backupFile.delete()
        }
    }

    /**
     * Confine [displayName] to a bare basename inside [context]'s cacheDir. Returns null if
     * the resolved canonical path would land outside cacheDir (e.g. a server-supplied
     * displayname smuggling "../" segments) or the name is blank/"."/"..".
     */
    private fun resolveCacheFile(displayName: String): File? {
        val baseName = File(displayName).name
        if (baseName.isBlank() || baseName == "." || baseName == "..") return null

        val canonicalCacheDir = context.cacheDir.canonicalFile
        val candidate = File(canonicalCacheDir, baseName).canonicalFile
        return candidate.takeIf { it.parentFile == canonicalCacheDir }
    }

    /**
     * 用显式口令恢复加密备份。
     * [cachedEncFile] 为之前 restore() 抛 [BackupNeedsPasswordException] 时保留的已下载文件；
     * 为空则重新走完整下载→解密。
     */
    suspend fun restoreWithPassword(
        config: WebDavConfig,
        item: WebDavBackupItem,
        password: String,
        cachedEncFile: File? = null,
    ) = withContext(Dispatchers.IO) {
        // 旧配置兼容判断在入口先取一次；withLegacyExpanded 保留 FILES 标记，展开后再判也成立。
        val includeSettings = config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        val client = getClient(config)
        val backupFile =
            cachedEncFile?.takeIf { it.exists() }
                ?: (resolveCacheFile(item.displayName)
                    ?: throw Exception("Unsafe backup file name: ${item.displayName}"))

        try {
            if (!backupFile.exists() || cachedEncFile == null) {
                AppLog.i(TAG, "restoreWithPassword: Downloading ${item.displayName}")
                client.downloadToFile(item.displayName, backupFile).getOrThrow()
            }

            val plainFile = backupEncryptionManager.maybeDecrypt(backupFile, password = password)
            try {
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
                    AppLog.i(TAG, "restoreWithPassword: Cleaned up temporary backup file")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackupCorruptException) {
            AppLog.w(TAG, "restoreWithPassword: backup file is damaged, keeping it for inspection: ${backupFile.absolutePath}")
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "restoreWithPassword: Keeping downloaded backup file for retry: ${backupFile.absolutePath}")
            throw e
        }
    }

    suspend fun deleteBackupFile(config: WebDavConfig, item: WebDavBackupItem) = withContext(Dispatchers.IO) {
        val client = getClient(config)
        client.delete(item.displayName).getOrThrow()
        AppLog.i(TAG, "deleteBackupFile: Deleted ${item.displayName}")
    }

    suspend fun restoreFromLocalFile(
        file: File,
        config: WebDavConfig,
        password: String? = null,
    ) = withContext(Dispatchers.IO) {
        // 旧配置兼容判断在入口先取一次；withLegacyExpanded 保留 FILES 标记，展开后再判也成立。
        val includeSettings = config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        AppLog.i(TAG, "restoreFromLocalFile: Starting restore from ${file.absolutePath}")

        if (!file.exists()) {
            throw Exception("Backup file does not exist")
        }

        if (!file.canRead()) {
            throw Exception("Cannot read backup file")
        }

        try {
            val plainFile =
                try {
                    backupEncryptionManager.maybeDecrypt(file, password = password)
                } catch (e: BackupCorruptException) {
                    // 结构损坏与口令无关：直接失败，不要转成"需输口令"。
                    throw e
                } catch (e: IllegalStateException) {
                    throw BackupNeedsPasswordException(
                        message = e.message ?: "Backup is encrypted",
                        encFile = file,
                        cause = e,
                    )
                } catch (e: IllegalArgumentException) {
                    throw BackupNeedsPasswordException(
                        message = e.message ?: "Backup is encrypted",
                        encFile = file,
                        cause = e,
                    )
                }
            try {
                restoreFromBackupFile(plainFile, config, includeSettings)
                AppLog.i(TAG, "restoreFromLocalFile: Restore completed successfully")
            } finally {
                if (plainFile != file) {
                    deleteTempOrLog(TAG, plainFile, "decrypted backup")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: BackupNeedsPasswordException) {
            throw e
        } catch (e: BackupCorruptException) {
            // 结构损坏已有 restoreFailureMessage 的友好文案：不要包成普通 Exception，
            // 否则友好文案不可达，只剩 "Restore failed: ..." + 原始异常消息。
            throw e
        } catch (e: Exception) {
            AppLog.e(TAG, "restoreFromLocalFile: Failed to restore from local file", e)
            throw Exception("Restore failed: ${e.message}", e)
        }
    }

    /**
     * @param requireEncryption 含明文密钥的包是否要求记住口令加密。回滚点传 false：
     * 回滚包最终一定加密（记住口令或一次性随机口令），明文中间产物
     * 加密后立即删除；要求记住口令会让加密关闭的默认态下迁移导入在覆盖前就失败。
     */
    suspend fun prepareBackupFile(
        config: WebDavConfig,
        requireEncryption: Boolean = true,
    ): PreparedBackup = withContext(Dispatchers.IO) {
        cleanupStaleBackupTemps(context.cacheDir)
        // 兼容判断在入口先取一次；withLegacyExpanded 保留 FILES 标记，展开后再判也成立。
        // （3.0.3 发布包在 activeWebDavConfig() 里提前展开且抹掉了 FILES，导致 settings.json 被静默丢弃。）
        val wantSettings = config.includesSettingsByLegacyCompat()
        val config = config.withLegacyExpanded()
        val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS"))
        val backupFile = File(context.cacheDir, "backup_$timestamp.zip")

        if (backupFile.exists()) {
            backupFile.delete()
        }

        // 逻辑域（提供商/凭证库/SSH/定时任务）与 settings.json（含 provider apiKey）在包里都是明文：
        // 选中任一即必须整包加密，否则明文密钥会落进本地文件或云端。
        // 旧配置（只含 DATABASE/FILES）默认带 settings.json，同样必须加密。校验时冻结
        // 本次口令并随产物返回，加密步骤只认快照；不含敏感段时按开关状态决定是否加密。
        // requireEncryption=false 的回滚路径自带加密逻辑，这里不冻结口令。
        val itemNames = config.items.map { it.name }
        val encryptionPassword = when {
            !requireEncryption -> null
            LogicalDomains.anySelected(itemNames) || wantSettings -> requireBackupEncryption()
            else -> backupEncryptionManager.snapshotOptionalPassword()
        }

        var logical = LogicalExport()

        // Create zip file and backup data
        var zipSucceeded = false
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(backupFile), 64 * 1024)).use { zipOut ->
                // settings.json —— 仅在勾选 SETTINGS（或兼容旧行为：未显式排除 SETTINGS 的老配置）时打包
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
                if (config.items.contains(WebDavConfig.BackupItem.DATABASE)) {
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

                addSelectedFoldersToZip(zipOut, config)

                // 按域逻辑备份：明文 JSON 写进 migration/ 段（整包随后由口令加密）。
                // 放在最后：MANIFEST 会记录本次勾选项，便于恢复侧核对。
                val effectiveLogicalItems =
                    if (backupEncryptionManager.isEnabled && backupEncryptionManager.rememberedPassword != null) {
                        LogicalDomains.expandImpliedForEncryptedBackup(itemNames)
                    } else {
                        itemNames
                    }
                logical = logicalBackup.writeTo(zipOut, effectiveLogicalItems)
            }
            zipSucceeded = true
        } finally {
            // 半成品含明文密钥，不能留在 cacheDir 等过期清理
            if (!zipSucceeded && backupFile.exists()) backupFile.delete()
        }

        AppLog.i(
            TAG,
            "prepareBackupFile: Created backup file ${backupFile.name} (${backupFile.length().fileSizeToString()})"
        )
        PreparedBackup(
            file = backupFile,
            credentialCount = logical.credentialCount,
            undecryptableCredentials = logical.undecryptableCredentials,
            providersIncluded = logical.providersIncluded,
            encryptionPassword = encryptionPassword,
        )
    }

    /**
     * 含明文密钥的包必须整包口令加密；未开启时给出可操作的提示，而不是静默降级。
     * @return 本次任务冻结使用的口令。
     */
    private fun requireBackupEncryption(): String =
        backupEncryptionManager.requireUsablePassphrase(
            context.getString(R.string.backup_encryption_required),
        )

    /** 按勾选项把各文件目录写入备份包。 */
    private suspend fun addSelectedFoldersToZip(zipOut: ZipOutputStream, config: WebDavConfig) {
        // 头像（独立小目录，与聊天图分离）——勾选 AVATARS 或旧 FILES 时都带（体积小）
        if (WebDavConfig.BackupItem.AVATARS in config.items) {
            addFolderFilesToZip(zipOut, FileFolders.AVATARS, flat = true)
        }

        // 聊天图片/附件 upload/（大头，仅显式勾 CHAT_FILES；FILES 兼容旧聚合也带）
        if (WebDavConfig.BackupItem.CHAT_FILES in config.items) {
            addFolderFilesToZip(zipOut, FileFolders.UPLOAD, flat = true)
        }

        // 技能（递归）
        if (WebDavConfig.BackupItem.SKILLS in config.items) {
            addFolderRecursiveToZip(zipOut, FileFolders.SKILLS)
        }

        // 字体/贴图（顶层）
        if (WebDavConfig.BackupItem.FONTS_IMAGES in config.items) {
            addFolderFilesToZip(zipOut, FileFolders.FONTS, flat = true)
            addFolderFilesToZip(zipOut, FileFolders.IMAGES, flat = true)
        }

        // 工具输出缓存
        if (config.items.contains(WebDavConfig.BackupItem.TOOL_OUTPUTS)) {
            addFolderRecursiveToZip(zipOut, FileFolders.TOOL_OUTPUTS)
        }

        // Media sessions retain their authoritative relativePath files under 06's directory.
        // 与其他文件目录同口径：仅勾选 MEDIA_CREATION（或旧 FILES 聚合项）时打包。
        if (WebDavConfig.BackupItem.MEDIA_CREATION in config.items) {
            addFolderRecursiveToZip(zipOut, FileFolders.MEDIA_CREATION)
        }

        // 工作区文档层：files/workspaces/<root>/files/ 下排除 linux/tmp/.git/大件，递归打包
        if (config.items.contains(WebDavConfig.BackupItem.WORKSPACE_DOCS)) {
            backupWorkspaceDocs(zipOut)
            addSingleRootFileToZip(zipOut, "AGENTS.md")
        }
    }

    private fun addSingleRootFileToZip(zipOut: ZipOutputStream, relativePath: String) {
        val file = File(context.filesDir, relativePath)
        if (!file.isFile) return
        zipOut.putNextEntry(ZipEntry(relativePath))
        file.inputStream().use { it.copyTo(zipOut) }
        zipOut.closeEntry()
    }

    private suspend fun backupWorkspaceDocs(zipOut: ZipOutputStream) {
        val workspacesRoot = File(context.filesDir, "workspaces")
        if (!workspacesRoot.exists() || !workspacesRoot.isDirectory) {
            AppLog.w(TAG, "backupWorkspaceDocs: workspaces root missing: ${workspacesRoot.absolutePath}")
            return
        }
        workspacesRoot.listFiles().orEmpty().forEach { wsDir ->
            if (!wsDir.isDirectory) return@forEach
            val filesLayer = File(wsDir, "files")
            if (!filesLayer.exists() || !filesLayer.isDirectory) return@forEach
            val wsName = wsDir.name
            filesLayer.listFiles().orEmpty().forEach { top ->
                if (!top.exists()) return@forEach
                val name = top.name
                // 排除：系统层/临时/仓库对象库/体积过大目录
                if (name == "tmp" || name == "linux" || name == ".git" || name == "node_modules" ||
                    name == "local-models" || name == "cache" || name == ".gradle" || name == "build"
                ) {
                    AppLog.i(TAG, "backupWorkspaceDocs: skip workspace top-level $wsName/$name")
                    return@forEach
                }
                if (top.isFile) {
                    addFileToZip(zipOut, top, "workspaces/$wsName/files/$name")
                } else {
                    addDirectoryToZipWithExcludes(
                        zipOut = zipOut,
                        rootDir = top,
                        currentDir = top,
                        entryPrefix = "workspaces/$wsName/files/$name/",
                        excludeNames = WORKSPACE_EXCLUDE_DIRS,
                    )
                }
            }
        }
    }

    private fun addFolderFilesToZip(zipOut: ZipOutputStream, folder: String, flat: Boolean) {
        val dir = File(context.filesDir, folder)
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles().orEmpty().forEach { file ->
            if (file.isFile) {
                addFileToZip(zipOut, file, "$folder/${file.name}")
            } else if (!flat && file.isDirectory) {
                addDirectoryToZip(
                    zipOut = zipOut,
                    rootDir = file,
                    currentDir = file,
                    entryPrefix = "$folder/${file.name}/",
                )
            }
        }
    }

    private fun addFolderRecursiveToZip(zipOut: ZipOutputStream, folder: String) {
        val dir = File(context.filesDir, folder)
        if (!dir.exists() || !dir.isDirectory || !RestoreFileTransaction.isSafeTreeEntry(dir, dir)) return
        addDirectoryToZip(
            zipOut = zipOut,
            rootDir = dir,
            currentDir = dir,
            entryPrefix = "$folder/",
        )
    }

    private fun addDirectoryToZipWithExcludes(
        zipOut: ZipOutputStream,
        rootDir: File,
        currentDir: File,
        entryPrefix: String,
        excludeNames: Set<String>,
    ) {
        currentDir.listFiles().orEmpty().forEach { file ->
            val name = file.name
            if (name in excludeNames || !RestoreFileTransaction.isSafeTreeEntry(rootDir, file)) return@forEach
            if (file.isDirectory) {
                addDirectoryToZipWithExcludes(
                    zipOut = zipOut,
                    rootDir = rootDir,
                    currentDir = file,
                    entryPrefix = entryPrefix + name + "/",
                    excludeNames = excludeNames,
                )
            } else if (file.isFile) {
                addFileToZip(zipOut, file, entryPrefix + name)
            }
        }
    }

    companion object {
        /** workspace files 层递归打包时排除的目录名（可重建/巨大/敏感） */
        private val WORKSPACE_EXCLUDE_DIRS = setOf(
            "node_modules", "local-models", "cache", ".gradle", "build",
            ".git", "dist", ".next", ".venv",
        )
    }

    // 参数化后分支增多触发 detekt 阈值（与仓内既有先例同口径）
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    private suspend fun restoreFromBackupFile(
        backupFile: File,
        config: WebDavConfig,
        includeSettings: Boolean,
    ) = withContext(Dispatchers.IO) {
        AppLog.i(TAG, "restoreFromBackupFile: Starting restore from ${backupFile.absolutePath}")
        createPreRestoreSnapshot(backupFile, config, includeSettings)

        // 恢复条目计数：逐条 i 行收敛为结束时的一条汇总行（"Processing entry"
        // 每条 1 行、跳过条目每条 1 行是恢复 N 个文件 = O(N) 条的主因）。
        // 数据库/设置类条目经 extractFile 静默处理，不单独计数，故
        // processed - skipped 为其余静默处理条目数。
        val counts = RestoreEntryCounts()

        // Do not replace a live database in this process. Database members are validated in a
        // private staging directory and installed by Application before Room starts next launch.
        var databaseStage: File? = null
        fun stage(): File = databaseStage ?: PendingDatabaseRestore.createStage(context).also { databaseStage = it }
        // 逻辑段（凭证/提供商/SSH/定时任务）先收集，恢复结束后暂存到启动期写回。
        // 不能在这里写库：新库要等下次启动才安装，现在写会被覆盖（迁移包凭证"消失"的根因）。
        val logicalEntries = mutableMapOf<String, String>()
        val jsonBudget = BackupJsonBudget()
        // 本次调用是否已成功暂存逻辑段（失败回滚时只丢本次的暂存，见 catch）
        var stagedLogicalThisCall = false

        @Suppress("TooGenericExceptionCaught")
        try {
            BoundedBackupZipInputStream(BufferedInputStream(FileInputStream(backupFile), 64 * 1024)).use { zipIn ->
            var entry: ZipEntry?
            while (zipIn.nextEntry.also { entry = it } != null) {
                ensureActive()
                entry?.let { zipEntry ->
                    counts.processed++

                    when {
                        zipEntry.name == "settings.json" -> {
                            // settings 恢复受 SETTINGS 控制；兼容旧包（老备份总是带 settings.json）。
                            // includeSettings 是**展开前**算好的，展开后 items 里已没有 FILES。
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
                                AppLog.i(TAG, "restoreFromBackupFile: Skipping settings.json (SETTINGS not selected)")
                            }
                        }

                        zipEntry.name == "rikka_hub.db" ||
                            zipEntry.name == "rikka_hub-wal" ||
                            zipEntry.name == "rikka_hub-shm" -> {
                            if (config.items.contains(WebDavConfig.BackupItem.DATABASE)) {
                                PendingDatabaseRestore.extractEntry(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // avatars/ —— AVATARS 或旧 FILES
                        zipEntry.name.startsWith("${FileFolders.AVATARS}/") -> {
                            if (config.items.any {
                                    it == WebDavConfig.BackupItem.AVATARS ||
                                        it == WebDavConfig.BackupItem.FILES
                                }
                            ) {
                                if (zipEntry.name.removePrefix("${FileFolders.AVATARS}/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // upload/ —— CHAT_FILES 或旧 FILES
                        zipEntry.name.startsWith("${FileFolders.UPLOAD}/") -> {
                            if (config.items.any {
                                    it == WebDavConfig.BackupItem.CHAT_FILES ||
                                        it == WebDavConfig.BackupItem.FILES
                                }
                            ) {
                                if (zipEntry.name.removePrefix("${FileFolders.UPLOAD}/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // skills/ —— SKILLS 或旧 FILES
                        zipEntry.name.startsWith("${FileFolders.SKILLS}/") -> {
                            if (config.items.any {
                                    it == WebDavConfig.BackupItem.SKILLS ||
                                        it == WebDavConfig.BackupItem.FILES
                                }
                            ) {
                                PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // fonts/ —— FONTS_IMAGES 或旧 FILES
                        zipEntry.name.startsWith("${FileFolders.FONTS}/") -> {
                            if (config.items.any {
                                    it == WebDavConfig.BackupItem.FONTS_IMAGES ||
                                        it == WebDavConfig.BackupItem.FILES
                                }
                            ) {
                                if (zipEntry.name.removePrefix("${FileFolders.FONTS}/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // images/ —— FONTS_IMAGES 或旧 FILES
                        zipEntry.name.startsWith("${FileFolders.IMAGES}/") -> {
                            if (config.items.any {
                                    it == WebDavConfig.BackupItem.FONTS_IMAGES ||
                                        it == WebDavConfig.BackupItem.FILES
                                }
                            ) {
                                if (zipEntry.name.removePrefix("${FileFolders.IMAGES}/").contains('/')) skipEntry(zipEntry, counts) else PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // tool_outputs/ —— TOOL_OUTPUTS（递归）
                        zipEntry.name.startsWith("${FileFolders.TOOL_OUTPUTS}/") -> {
                            if (config.items.contains(WebDavConfig.BackupItem.TOOL_OUTPUTS)) {
                                PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        zipEntry.name.startsWith("${FileFolders.MEDIA_CREATION}/") -> {
                            // 仅本次勾选 MEDIA_CREATION（或旧 FILES 聚合项）时恢复，避免“只想恢复设置却覆盖本地媒体文件”
                            if (config.items.any {
                                    it == WebDavConfig.BackupItem.MEDIA_CREATION ||
                                        it == WebDavConfig.BackupItem.FILES
                                }
                            ) {
                                PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // workspaces/<root>/files/... —— WORKSPACE_DOCS
                        zipEntry.name == "AGENTS.md" || zipEntry.name.startsWith("workspaces/") -> {
                            if (config.items.contains(WebDavConfig.BackupItem.WORKSPACE_DOCS)) {
                                PendingDatabaseRestore.extractFile(stage(), zipEntry.name, zipIn)
                            }
                        }

                        // migration/ 段（明文 → 整包口令加密）——按勾选项过滤后暂存，启动后再写回
                        zipEntry.name.trimStart('/').startsWith(MigrationPackage.DIR + "/") -> {
                            val normalizedName = zipEntry.name.trimStart('/')
                            val selectedNames = config.items.map { it.name }.toSet()
                            if (LogicalDomains.shouldRestoreEntry(normalizedName, selectedNames)) {
                                logicalEntries[normalizedName] =
                                    jsonBudget.readText(zipIn)
                            } else {
                                skipEntry(zipEntry, counts)
                            }
                        }

                        else -> {
                            counts.skipped++
                        }
                    }

                    zipIn.closeEntry()
                }
            }
        }

            // 逻辑段暂存（Keystore 密文），由 Application 在新库安装且 Room 打开后写回。
            // 先暂存再发布数据库：暂存失败时数据库尚未发布，重试仍可进行，
            // 也不会在下次启动装一个「库已换、逻辑段丢了」的半成品。
            if (logicalEntries.isNotEmpty()) {
                PendingLogicalApply.stage(context, logicalEntries)
                stagedLogicalThisCall = true
            }
            databaseStage?.let { stage ->
                PendingDatabaseRestore.prepareForPublish(context, stage)
                PendingDatabaseRestore.publish(context, stage)
            }
        } catch (failure: Throwable) {
            // 只清理本次调用自己产生的东西：上一次已成功、等重启生效的 pending/ 与逻辑段暂存不能删。
            // 暂存目录已不存在 = 已被 publish 移成 pending/（publish 内移动之后的步骤失败），才算本次发布。
            val publishedThisCall = databaseStage?.exists() == false
            databaseStage?.let { PendingDatabaseRestore.discardStage(it) }
            if (publishedThisCall) PendingDatabaseRestore.discardPending(context)
            if (stagedLogicalThisCall) PendingLogicalApply.discardStaged(context)
            throw failure
        }

        AppLog.i(
            TAG,
            "restoreFromBackupFile: Restore completed successfully " +
                "(processed ${counts.processed} entries, skipped ${counts.skipped})",
        )
    }

    /**
     * 整份覆盖（设置/数据库/逻辑域）前先快照本机现状；快照失败抛错中止恢复，
     * 不得在没有退回点的情况下继续覆盖。快照范围 = 本次勾选 + 全部逻辑域，
     * 保证退回时授权/凭证等独立存储也一并还原。
     */
    private suspend fun createPreRestoreSnapshot(
        backupFile: File,
        config: WebDavConfig,
        includeSettings: Boolean,
    ) {
        val selectedNames = config.items.map { it.name }
        if (!restoreNeedsSnapshot(listZipEntryNames(backupFile), selectedNames, includeSettings)) return
        val snapshotItems =
            (config.items + WebDavConfig.BackupItem.entries.filter { it.name in LogicalDomains.ALL })
                .distinct()
        // 快照失败不捕获：原异常直接上抛中止恢复，UI 如实报失败原因。
        restoreSnapshotStore.create {
            prepareBackupFile(config.copy(items = snapshotItems), requireEncryption = false)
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
    ) {
        currentDir.listFiles()?.forEach { file ->
            if (!RestoreFileTransaction.isSafeTreeEntry(rootDir, file)) return@forEach
            if (file.isDirectory) {
                addDirectoryToZip(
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
    }

    private fun addVirtualFileToZip(zipOut: ZipOutputStream, name: String, content: String) {
        val zipEntry = ZipEntry(name)
        zipOut.putNextEntry(zipEntry)
        zipOut.write(content.toByteArray())
        zipOut.closeEntry()
        AppLog.i(TAG, "addVirtualFileToZip: $name (${content.length} bytes)")
    }
}

data class WebDavBackupItem(
    val href: String,
    val displayName: String,
    val size: Long,
    val lastModified: Instant,
)

/** 未勾选的备份项或嵌套目录条目：不解包，遍历由下一次 nextEntry 推进。 */
@Suppress("UNUSED_PARAMETER")
/**
 * 恢复时跳过一个条目：只计数，不记行（原先是空操作；跳过原因由调用方的分支条件决定）。
 * 计数汇总在 restoreFromBackupFile 结束时的一条 i 行里。
 */
private fun skipEntry(entry: ZipEntry, counts: RestoreEntryCounts) {
    counts.skipped++
}

/**
 * 恢复循环的条目计数：逐条日志收敛为结束时的一条汇总行。
 * 与 S3Sync.kt 里的同名类形状一致（两文件恢复流程互为镜像，见各自 restoreFromBackupFile）。
 */
private class RestoreEntryCounts {
    var processed = 0
    var skipped = 0



}
