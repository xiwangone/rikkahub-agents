package me.rerere.rikkahub.ui.pages.backup

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.sync.BackupCorruptException
import me.rerere.rikkahub.data.sync.BackupProgress
import me.rerere.rikkahub.data.sync.BackupEncryptionManager
import me.rerere.rikkahub.data.sync.BackupEncryptionNotEnabledException
import me.rerere.rikkahub.data.sync.BackupMissingPassphraseException
import me.rerere.rikkahub.data.sync.BackupNeedsPasswordException
import me.rerere.rikkahub.data.sync.BackupPasswordCipher
import me.rerere.rikkahub.data.sync.BackupStats
import me.rerere.rikkahub.data.sync.toStats
import me.rerere.rikkahub.data.sync.S3BackupFileList
import me.rerere.rikkahub.data.sync.S3BackupItem
import me.rerere.rikkahub.data.sync.MigrationImportResult
import me.rerere.rikkahub.data.sync.MigrationImporter
import me.rerere.rikkahub.data.sync.RestoreOutcome
import me.rerere.rikkahub.data.sync.RestoreSnapshotStore
import me.rerere.rikkahub.data.sync.MigrationExportResult
import me.rerere.rikkahub.data.sync.MigrationExporter
import me.rerere.rikkahub.data.sync.S3Sync
import me.rerere.rikkahub.data.sync.deleteTempOrLog
import me.rerere.rikkahub.data.sync.importer.ChatboxImporter
import me.rerere.rikkahub.data.sync.importer.CherryStudioProviderImporter
import me.rerere.rikkahub.data.sync.webdav.WebDavBackupItem
import me.rerere.rikkahub.data.sync.webdav.WebDavSync
import me.rerere.rikkahub.utils.UiState
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

private const val TAG = "BackupVM"

// 依赖注入的扁平参数：比自造 holder 更直白（Koin 按类型解析），故豁免参数个数门限。
@Suppress("LongParameterList")
class BackupVM(
    private val settingsStore: SettingsStore,
    private val webDavSync: WebDavSync,
    private val s3Sync: S3Sync,
    private val conversationRepository: ConversationRepository,
    private val filesManager: FilesManager,
    private val appScope: AppScope,
    private val backupEncryptionManager: BackupEncryptionManager,
    private val migrationExporter: MigrationExporter,
    private val migrationImporter: MigrationImporter,
    private val restoreSnapshotStore: RestoreSnapshotStore,
) : ViewModel() {
    val settings = settingsStore.settingsFlow

    val webDavBackupItems = MutableStateFlow<UiState<List<WebDavBackupItem>>>(UiState.Idle)

    /** 云端迁移包列表（migration_ 前缀，跨机可解形态） */
    val migrationCloudItems = MutableStateFlow<UiState<List<WebDavBackupItem>>>(UiState.Idle)
    val s3BackupItems = MutableStateFlow<UiState<S3BackupFileList>>(UiState.Idle)
    val localBackupItems =
        MutableStateFlow(
            // 默认勾选全部常用主区项（设置、头像、提供商、凭证库、SSH 主机）：
            // SETTINGS 本就要求开启备份加密，默认勾上逻辑域可确保本地备份导出后换机/重装也能完整恢复凭证与密钥。
            listOf(
                WebDavConfig.BackupItem.SETTINGS,
                WebDavConfig.BackupItem.AVATARS,
                WebDavConfig.BackupItem.PROVIDERS,
                WebDavConfig.BackupItem.VAULT_CREDENTIALS,
                WebDavConfig.BackupItem.SSH_HOSTS,
                WebDavConfig.BackupItem.TOOL_APPROVALS,
                WebDavConfig.BackupItem.APP_CONFIG,
                WebDavConfig.BackupItem.KEYBOARD_SETTINGS,
            ),
        )

    /**
     * 最近一次导入前生成的**回滚包**（同机备份），供 UI 告诉用户到哪里去找回退。
     *
     * 必须在 init 之前声明：init 会起一条 Dispatchers.IO 协程写它，而属性按声明顺序初始化；
     * 声明在 init 之后时，协程可能抢在字段初始化之前跑到，对 null 的 StateFlow 调 setValue 闪退。
     */
    val lastMigrationRollback = MutableStateFlow<File?>(null)

    /** Progress of the running backup/restore, for display and the cancel entry point. */
    val activeProgress = MutableStateFlow<BackupProgress?>(null)
    @Volatile private var activeBackupJob: Job? = null

    /** Cancels the running backup/restore job. */
    fun cancelActiveBackup() {
        activeBackupJob?.cancel()
        activeBackupJob = null
        activeProgress.value = null
    }

    /** Runs a cancellable local import/export on AppScope (page switches do not silently interrupt it). */
    fun launchLocalTransfer(
        onCancelled: () -> Unit = {},
        block: suspend (onProgress: (BackupProgress) -> Unit) -> Unit,
    ): Job {
        val job = appScope.launch {
            try {
                block { activeProgress.value = it }
            } catch (_: CancellationException) {
                withContext(Dispatchers.Main) { onCancelled() }
            } finally {
                activeProgress.value = null
                activeBackupJob = null
            }
        }
        activeBackupJob = job
        return job
    }

    init {
        loadBackupFileItems()
        loadS3BackupFileItems()
        // 恢复后要重启才写回，快照必须跨重启可找回：VM 重建时找回最新一份。
        viewModelScope.launch(Dispatchers.IO) {
            lastMigrationRollback.value = restoreSnapshotStore.latest()
        }
    }

    /** 恢复成功后刷新最新快照入口（快照在恢复漏斗内生成，VM 侧只重新找回）。 */
    private suspend fun refreshLatestSnapshot() {
        withContext(Dispatchers.IO) {
            lastMigrationRollback.value = restoreSnapshotStore.latest()
        }
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch { settingsStore.update(transform) }
    }

    // ── 备份加密（口令管理，全局开关）──

    /** 当前是否开启备份加密。 */
    val backupEncryptionEnabled: Boolean
        get() = settings.value.backupEncryptionEnabled

    /** 本机是否有可用的记住口令（密文可解；仅密文非空不算）。 */
    val hasUsableBackupEncryptionPassword: Boolean
        get() = backupEncryptionManager.hasUsablePassword

    /** 设置/修改口令并开启加密。明文口令仅在此方法内出现，随即加密入 Settings。 */
    fun setBackupEncryptionPassword(password: String) {
        viewModelScope.launch {
            // 密钥不可用时不写加密口令、不开启加密：S3Tab 侧已有「5 秒内没落盘就放弃重试」
            // 的兜底，行为自然降级为未加密；崩应用比静默开一个假加密更糟。
            try {
                val enc = BackupPasswordCipher.encrypt(password)
                settingsStore.update { s -> s.copy(backupEncryptionEnabled = true, backupEncryptionPasswordEnc = enc) }
            } catch (e: GeneralSecurityException) {
                AppLog.e(TAG, "failed to set backup encryption password: keystore unavailable", e)
            } catch (e: ProviderException) {
                AppLog.e(TAG, "failed to set backup encryption password: keystore provider failure", e)
            } catch (e: IOException) {
                AppLog.e(TAG, "failed to set backup encryption password: keystore io failure", e)
            }
        }
    }

    /** 开启/关闭加密开关（关闭不清口令，重开即恢复自动加密）。 */
    fun setBackupEncryptionEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.update { s -> s.copy(backupEncryptionEnabled = enabled) }
        }
    }

    /** 关闭加密并清除记住的口令。 */
    fun clearBackupEncryption() {
        viewModelScope.launch {
            settingsStore.update { s -> s.copy(backupEncryptionEnabled = false, backupEncryptionPasswordEnc = "") }
        }
    }

    fun updateLocalBackupItems(items: List<WebDavConfig.BackupItem>) {
        localBackupItems.value = items
    }

    fun loadBackupFileItems() {
        viewModelScope.launch {
            runCatching {
                webDavBackupItems.emit(UiState.Loading)
                webDavBackupItems.emit(
                    value =
                        UiState.Success(
                            data =
                                webDavSync
                                    .listBackupFiles(
                                        config = settings.value.activeWebDavConfig(),
                                    ).sortedByDescending { it.lastModified },
                        ),
                )
            }.onFailure {
                if (it is CancellationException) throw it
                webDavBackupItems.emit(UiState.Error(it))
            }
        }
    }

    suspend fun testWebDav() {
        webDavSync.testConnection(settings.value.activeWebDavConfig())
    }

    // ── WebDAV 自驱动执行（AppScope，退页/切后台不取消，进程杀才停）──

    // AppScope 默认跑 Dispatchers.Default：备份/恢复的网络与磁盘 IO 不再占主线程。
    // 但 onState/onResult 是 UI 传进来的回调（调用方直接写 Compose snapshot state、
    // 弹 toast），必须回到主线程再调，否则回调会在 Default 线程上写 UI 状态。
    private suspend fun postBackupState(onState: (BackupRunState) -> Unit, state: BackupRunState) {
        withContext(Dispatchers.Main) { onState(state) }
    }

    private suspend fun postBackupResult(onResult: (Result<Unit>) -> Unit, result: Result<Unit>) {
        withContext(Dispatchers.Main) { onResult(result) }
    }

    /** 测试 WebDAV 连接。返回 Result 供 UI 展示。 */
    fun runTestWebDav(onResult: (Result<Unit>) -> Unit) {
        appScope.launch {
            val r = runCatching {
                webDavSync.testConnection(settings.value.activeWebDavConfig())
                Unit
            }.onFailure { if (it is CancellationException) throw it }
            postBackupResult(onResult, r)
        }
    }

    /** Runs a cloud backup in the background with progress and cancellation support. */
    fun runBackup(onState: (BackupRunState) -> Unit) {
        activeBackupJob = appScope.launch {
            postBackupState(onState, BackupRunState.Running)
            try {
                val r = runCatching {
                    val stats = webDavSync.backup(settings.value.activeWebDavConfig()) { activeProgress.value = it }
                    recordBackupTime()
                    loadBackupFileItems()
                    stats
                }.onFailure { if (it is CancellationException) throw it }
                val ex = r.exceptionOrNull()
                if (ex != null) AppLog.w(TAG, "runBackup failed", ex)
                postBackupState(
                    onState,
                    when {
                        r.isSuccess -> BackupRunState.BackupSucceeded(r.getOrThrow())
                        // 缺记住口令/未开启加密不是普通失败：弹框让用户开启并设口令后
                        // 自动重试（此前未开启只弹 toast，错过时看起来像静默无事发生）。
                        ex is BackupMissingPassphraseException || ex is BackupEncryptionNotEnabledException -> BackupRunState.NeedsPassword(null)
                        else -> BackupRunState.Failed(ex)
                    },
                )
            } catch (_: CancellationException) {
                postBackupState(onState, BackupRunState.Cancelled)
            } finally {
                activeProgress.value = null
                activeBackupJob = null
            }
        }
    }

    /** Runs a cloud restore (restart required afterwards) with progress and cancellation support. */
    fun runRestore(item: WebDavBackupItem, onState: (BackupRunState) -> Unit) {
        activeBackupJob = appScope.launch {
            postBackupState(onState, BackupRunState.Running)
            try {
                val r = runCatching {
                    val outcome = webDavSync.restore(config = settings.value.activeWebDavConfig(), item = item) { activeProgress.value = it }
                    refreshLatestSnapshot()
                    outcome
                }.onFailure { if (it is CancellationException) throw it }
                val ex = r.exceptionOrNull()
                postBackupState(
                    onState,
                    when {
                        r.isSuccess -> BackupRunState.RestoreSucceeded(r.getOrThrow())
                        ex is BackupNeedsPasswordException -> BackupRunState.NeedsPassword(ex.encFile)
                        else -> BackupRunState.Failed(ex)
                    },
                )
            } catch (_: CancellationException) {
                postBackupState(onState, BackupRunState.Cancelled)
            } finally {
                activeProgress.value = null
                activeBackupJob = null
            }
        }
    }

    /** 用用户输入的口令恢复加密备份（[encFile] 为已下载 .enc，可空=重新下载）。 */
    fun runRestoreWithPassword(
        item: WebDavBackupItem,
        password: String,
        encFile: java.io.File? = null,
        onState: (BackupRunState) -> Unit,
    ) {
        appScope.launch {
            postBackupState(onState, BackupRunState.Running)
            val r = runCatching {
                val outcome = webDavSync.restoreWithPassword(
                    config = settings.value.activeWebDavConfig(),
                    item = item,
                    password = password,
                    cachedEncFile = encFile,
                )
                refreshLatestSnapshot()
                outcome
            }.onFailure { if (it is CancellationException) throw it }
            val ex = r.exceptionOrNull()
            postBackupState(
                onState,
                when {
                    r.isSuccess -> BackupRunState.RestoreSucceeded(r.getOrThrow())
                    // 包结构损坏与口令无关：直接失败，不要弹口令框让用户反复试口令。
                    ex is BackupCorruptException -> BackupRunState.Failed(ex)
                    // 口令错误（GCM 校验失败）→ 保持弹框提示重输
                    ex is IllegalArgumentException -> BackupRunState.NeedsPassword(encFile)
                    ex is BackupNeedsPasswordException -> BackupRunState.NeedsPassword(ex.encFile)
                    else -> BackupRunState.Failed(ex)
                },
            )
        }
    }

    /** 删除云端备份文件。 */
    fun runDeleteBackupFile(item: WebDavBackupItem, onState: (BackupRunState) -> Unit) {
        appScope.launch {
            val r = runCatching {
                webDavSync.deleteBackupFile(settings.value.activeWebDavConfig(), item)
                loadBackupFileItems()
            }.onFailure { if (it is CancellationException) throw it }
            postBackupState(onState, if (r.isSuccess) BackupRunState.Success else BackupRunState.Failed(r.exceptionOrNull()))
        }
    }

    suspend fun backup() {
        webDavSync.backup(settings.value.activeWebDavConfig())
        recordBackupTime()
    }

    suspend fun restore(item: WebDavBackupItem) {
        webDavSync.restore(config = settings.value.activeWebDavConfig(), item = item)
    }

    suspend fun deleteWebDavBackupFile(item: WebDavBackupItem) {
        webDavSync.deleteBackupFile(settings.value.activeWebDavConfig(), item)
    }

    suspend fun exportToFile(
        items: List<WebDavConfig.BackupItem> = localBackupItems.value,
    ): LocalExportResult = withContext(Dispatchers.IO) {
        val prepared =
            webDavSync.prepareBackupFile(
                settings.value.activeWebDavConfig().copy(items = items),
            )
        val plainFile = prepared.file
        // 按打包入口冻结的口令快照加密：打包期间关开关不降级为明文。
        // 加密失败时明文包不能留在 cacheDir。
        val file = runCatching {
            backupEncryptionManager.encryptWithSnapshot(plainFile, prepared.encryptionPassword)
        }
            .onFailure { if (plainFile.exists()) plainFile.delete() }
            .getOrThrow()
        // 加密时清理明文中间产物（调用方负责删返回的 .enc；明文模式返回原文件由调用方删）
        if (file != plainFile) {
            deleteTempOrLog(TAG, plainFile, "plaintext backup")
        }
        recordBackupTime()
        LocalExportResult(file = file, stats = prepared.toStats())
    }

    /**
     * 导出「迁移包」：换机可用（凭证与 provider 配置在包内是口令加密的明文形态）。
     * 范围由 [MigrationExporter] 固定为「把人带走」的全套；未开启备份加密时**拒绝导出**。
     */
    suspend fun exportMigrationPackage(): MigrationExportResult = withContext(Dispatchers.IO) {
        migrationExporter.export(config = settings.value.activeWebDavConfig())
    }

    /**
     * 导入「迁移包」：**全量覆盖**，但导入前会先自动做一次同机备份（回滚点）。
     * 不是迁移包 / 清单版本不兼容时直接失败，不会改到一半。
     */
    suspend fun importMigrationPackage(
        file: File,
        password: String? = null,
    ): MigrationImportResult = withContext(Dispatchers.IO) {
        migrationImporter.import(
            config = settings.value.activeWebDavConfig().copy(items = localBackupItems.value),
            file = file,
            password = password,
        ).also { refreshLatestSnapshot() }
    }

    /**
     * 恢复最近一次导入覆盖前的快照；成功后消费掉该快照。
     * 恢复本身也会先给当前现状生成一份新快照，退回操作同样可再退回。
     */
    suspend fun restoreMigrationRollback() {
        val file = lastMigrationRollback.value
            ?: throw IllegalStateException("No migration rollback point")
        if (!file.exists()) throw IllegalStateException("Migration rollback point is gone: ${file.name}")
        val password = restoreSnapshotStore.readPassword(file)
        restoreFromLocalFile(file, password = password)
        restoreSnapshotStore.delete(file)
        refreshLatestSnapshot()
    }

    /** 删掉最新快照（文件与口令边车），不再提供退回；更旧的快照随之成为最新。 */
    fun deleteMigrationRollback() {
        viewModelScope.launch(Dispatchers.IO) {
            lastMigrationRollback.value?.let { restoreSnapshotStore.delete(it) }
            lastMigrationRollback.value = restoreSnapshotStore.latest()
        }
    }

    /** 导出迁移包并上传云端（WebDAV）。返回结果供 UI 提示凭证数；本地临时包上传后清理。 */
    suspend fun exportMigrationToWebDav(): MigrationExportResult = withContext(Dispatchers.IO) {
        val result = exportMigrationPackage()
        try {
            webDavSync.uploadMigrationPackage(
                settings.value.activeWebDavConfig().copy(items = localBackupItems.value),
                result.file,
            )
            result
        } finally {
            if (result.file.exists()) result.file.delete()
        }
    }

    /** 从云端取迁移包并导入（凭证合并导入，含回滚点；缺口令时保留缓存供输口令后重试）。 */
    suspend fun importMigrationFromWebDav(
        item: WebDavBackupItem,
        password: String? = null,
        cachedEncFile: File? = null,
    ): MigrationImportResult = withContext(Dispatchers.IO) {
        val file =
            cachedEncFile?.takeIf { it.exists() }
                ?: webDavSync.downloadMigrationPackage(
                    settings.value.activeWebDavConfig().copy(items = localBackupItems.value),
                    item,
                )
        var keepForPassword = false
        try {
            importMigrationPackage(file, password = password)
        } catch (e: BackupNeedsPasswordException) {
            keepForPassword = true
            throw e
        } finally {
            if (!keepForPassword && file.exists()) file.delete()
        }
    }

    fun loadMigrationCloudItems() {
        viewModelScope.launch {
            migrationCloudItems.emit(UiState.Loading)
            runCatching {
                webDavSync.listMigrationFiles(
                    settings.value.activeWebDavConfig().copy(items = localBackupItems.value),
                )
            }.onSuccess { migrationCloudItems.emit(UiState.Success(it)) }
                .onFailure {
                    if (it is CancellationException) throw it
                    migrationCloudItems.emit(UiState.Error(it))
                }
        }
    }

    suspend fun restoreFromLocalFile(file: File, password: String? = null): RestoreOutcome {
        // 本地文件导入时按包内实际存在的条目全量恢复，避免因导出区未勾选高级项（如 DATABASE/SKILLS）而静默丢数据
        val outcome = webDavSync.restoreFromLocalFile(
            file = file,
            config = settings.value.activeWebDavConfig().copy(items = WebDavConfig.BackupItem.entries),
            password = password,
        )
        refreshLatestSnapshot()
        return outcome
    }

    suspend fun restoreFromChatBox(file: File): ChatboxRestoreResult = withContext(Dispatchers.IO) {
        val currentSettings = settings.value
        var importedConversations = 0
        var skippedExistingConversations = 0
        var settingsApplied = false
        val result = ChatboxImporter.importStreaming(
            file = file,
            assistantId = currentSettings.assistantId,
            providers = currentSettings.providers,
            shouldImportConversation = { conversationId ->
                val exists = conversationRepository.existsConversationById(conversationId)
                if (exists) skippedExistingConversations++
                !exists
            },
            saveImage = { resource ->
                val entity = filesManager.saveUploadFromBytes(
                    bytes = resource.bytes,
                    displayName = resource.fileName,
                    mimeType = resource.mimeType,
                )
                filesManager.getFile(entity).toUri().toString()
            },
            rollbackImage = { imageUrl ->
                filesManager.deleteChatFiles(listOf(android.net.Uri.parse(imageUrl)))
            },
            onConversations = { conversations ->
                // 整批同事务插入：失败时整批回滚，附件由导入器回调回滚。
                conversationRepository.insertConversationsAtomically(conversations)
                importedConversations += conversations.size
            },
            onBeforeCommit = { importedProviders, hasSystemPrompt ->
                // 设置先于会话提交并确认落盘：失败则整批未导入可重试，
                // 不再出现会话已落库、引用提供商却不存在的半状态。
                val targetAssistantId = currentSettings.assistantId
                settingsStore.updateOrThrow { latestSettings ->
                    latestSettings.copy(
                        providers = importedProviders + latestSettings.providers.filterNot { existing ->
                            importedProviders.any { imported -> imported.id == existing.id }
                        },
                        assistants = latestSettings.assistants.map { assistant ->
                            if (hasSystemPrompt && assistant.id == targetAssistantId) {
                                assistant.copy(allowConversationSystemPrompt = true)
                            } else {
                                assistant
                            }
                        },
                    )
                }
                settingsApplied = true
            },
        )

        AppLog.i(
            TAG,
            "restoreFromChatBox: import ${result.providers.size} providers, " +
                "$importedConversations conversations, skip $skippedExistingConversations existing, " +
                "import ${result.importedImageParts} images, drop ${result.skippedImageParts} images, " +
                "skip ${result.skippedForkMessages} fork messages and ${result.skippedSessions} sessions"
        )
        ChatboxRestoreResult(
            importedProviders = result.providers.size,
            importedConversations = importedConversations,
            skippedExistingConversations = skippedExistingConversations,
            importedImageParts = result.importedImageParts,
            skippedImageParts = result.skippedImageParts,
            skippedEmptyMessages = result.skippedEmptyMessages,
            skippedForkMessages = result.skippedForkMessages,
            skippedSessions = result.skippedSessions,
            settingsApplied = settingsApplied,
        )
    }

    /**
     * Import providers and wait until the settings write is durable.
     * The caller reports success as soon as this returns, so a fire-and-forget
     * update would claim success before (or without) anything being stored;
     * a failed write now propagates and the caller shows the failure.
     */
    suspend fun restoreFromCherryStudio(file: File) {
        val importProviders = CherryStudioProviderImporter.importProviders(file)

        if (importProviders.isEmpty()) {
            throw IllegalArgumentException("No importable providers found in Cherry Studio backup")
        }

        // 只记数量：provider 数据类字符串表示含明文 apiKey，不得进日志。
        AppLog.i(TAG, "restoreFromCherryStudio: import ${importProviders.size} providers")

        settingsStore.updateOrThrow { current ->
            current.copy(
                providers = importProviders + current.providers.filterNot { existing ->
                    importProviders.any { imported -> imported.id == existing.id }
                },
            )
        }
    }

    // S3 Backup methods
    fun loadS3BackupFileItems() {
        viewModelScope.launch {
            runCatching {
                s3BackupItems.emit(UiState.Loading)
                s3BackupItems.emit(
                    value =
                        UiState.Success(
                            data =
                                s3Sync.listBackupFiles(
                                    config = settings.value.activeS3Config(),
                                ),
                        ),
                )
            }.onFailure {
                if (it is CancellationException) throw it
                s3BackupItems.emit(UiState.Error(it))
            }
        }
    }

    suspend fun testS3() {
        s3Sync.testS3(settings.value.activeS3Config())
    }

    // ── S3 自驱动执行（AppScope，退页/切后台不取消）──

    fun runTestS3(onResult: (Result<Unit>) -> Unit) {
        appScope.launch {
            val r = runCatching {
                s3Sync.testS3(settings.value.activeS3Config())
                Unit
            }.onFailure { if (it is CancellationException) throw it }
            postBackupResult(onResult, r)
        }
    }

    fun runBackupToS3(onState: (BackupRunState) -> Unit) {
        activeBackupJob = appScope.launch {
            postBackupState(onState, BackupRunState.Running)
            try {
                val r = runCatching {
                    val stats = s3Sync.backupToS3(settings.value.activeS3Config()) { activeProgress.value = it }
                    recordBackupTime()
                    loadS3BackupFileItems()
                    stats
                }.onFailure { if (it is CancellationException) throw it }
                val ex = r.exceptionOrNull()
                if (ex != null) AppLog.w(TAG, "runBackupToS3 failed", ex)
                postBackupState(
                    onState,
                    when {
                        r.isSuccess -> BackupRunState.BackupSucceeded(r.getOrThrow())
                        ex is BackupMissingPassphraseException || ex is BackupEncryptionNotEnabledException -> BackupRunState.NeedsPassword(null)
                        else -> BackupRunState.Failed(ex)
                    },
                )
            } catch (_: CancellationException) {
                postBackupState(onState, BackupRunState.Cancelled)
            } finally {
                activeProgress.value = null
                activeBackupJob = null
            }
        }
    }

    fun runRestoreFromS3(item: S3BackupItem, onState: (BackupRunState) -> Unit) {
        activeBackupJob = appScope.launch {
            postBackupState(onState, BackupRunState.Running)
            try {
                val r = runCatching {
                    val outcome = s3Sync.restoreFromS3(config = settings.value.activeS3Config(), item = item) { activeProgress.value = it }
                    refreshLatestSnapshot()
                    outcome
                }.onFailure { if (it is CancellationException) throw it }
                val ex = r.exceptionOrNull()
                postBackupState(
                    onState,
                    when {
                        r.isSuccess -> BackupRunState.RestoreSucceeded(r.getOrThrow())
                        ex is BackupNeedsPasswordException -> BackupRunState.NeedsPassword(ex.encFile)
                        else -> BackupRunState.Failed(ex)
                    },
                )
            } catch (_: CancellationException) {
                postBackupState(onState, BackupRunState.Cancelled)
            } finally {
                activeProgress.value = null
                activeBackupJob = null
            }
        }
    }

    /** 用用户输入的口令恢复 S3 加密备份（[encFile] 为已下载 .enc，可空=重新下载）。 */
    fun runRestoreFromS3WithPassword(
        item: S3BackupItem,
        password: String,
        encFile: java.io.File? = null,
        onState: (BackupRunState) -> Unit,
    ) {
        appScope.launch {
            postBackupState(onState, BackupRunState.Running)
            val r = runCatching {
                val outcome = s3Sync.restoreFromS3WithPassword(
                    config = settings.value.activeS3Config(),
                    item = item,
                    password = password,
                    cachedEncFile = encFile,
                )
                refreshLatestSnapshot()
                outcome
            }.onFailure { if (it is CancellationException) throw it }
            val ex = r.exceptionOrNull()
            postBackupState(
                onState,
                when {
                    r.isSuccess -> BackupRunState.RestoreSucceeded(r.getOrThrow())
                    ex is BackupCorruptException -> BackupRunState.Failed(ex)
                    ex is IllegalArgumentException -> BackupRunState.NeedsPassword(encFile)
                    ex is BackupNeedsPasswordException -> BackupRunState.NeedsPassword(ex.encFile)
                    else -> BackupRunState.Failed(ex)
                },
            )
        }
    }

    fun runDeleteS3BackupFile(item: S3BackupItem, onState: (BackupRunState) -> Unit) {
        appScope.launch {
            val r = runCatching {
                s3Sync.deleteS3BackupFile(settings.value.activeS3Config(), item)
                loadS3BackupFileItems()
            }.onFailure { if (it is CancellationException) throw it }
            postBackupState(onState, if (r.isSuccess) BackupRunState.Success else BackupRunState.Failed(r.exceptionOrNull()))
        }
    }

    suspend fun backupToS3() {
        s3Sync.backupToS3(settings.value.activeS3Config())
        recordBackupTime()
    }

    suspend fun restoreFromS3(item: S3BackupItem) {
        s3Sync.restoreFromS3(config = settings.value.activeS3Config(), item = item)
    }

    suspend fun deleteS3BackupFile(item: S3BackupItem) {
        s3Sync.deleteS3BackupFile(settings.value.activeS3Config(), item)
    }

    private suspend fun recordBackupTime() {
        settingsStore.update { settings ->
            settings.copy(
                backupReminderConfig =
                    settings.backupReminderConfig.copy(
                        lastBackupTime = System.currentTimeMillis(),
                    ),
            )
        }
    }
}

/** 备份/恢复/删除的一次性运行状态（UI 据此显示进度与结果）。 */
sealed class BackupRunState {
    data object Running : BackupRunState()
    data object Cancelled : BackupRunState()
    data object Success : BackupRunState()

    /** 备份完成（携带打包统计：有凭证解不开时必须如实告知用户）。 */
    data class BackupSucceeded(val stats: BackupStats) : BackupRunState()

    /** 恢复已暂存（携带实际暂存/跳过统计，部分恢复必须如实告知用户）。 */
    data class RestoreSucceeded(val outcome: RestoreOutcome) : BackupRunState()

    data class Failed(val error: Throwable?) : BackupRunState()

    /** 恢复遇到加密包且本机无口令/口令错误：UI 应弹框要求输入口令后重试。 */
    data class NeedsPassword(val encFile: java.io.File?) : BackupRunState()
}

/** 本地导出文件 + 打包统计（UI 可据此提示“有多少凭证没进包”）。 */
data class LocalExportResult(
    val file: java.io.File,
    val stats: BackupStats,
)

data class ChatboxRestoreResult(
    val importedProviders: Int,
    val importedConversations: Int,
    val skippedExistingConversations: Int,
    val importedImageParts: Int,
    val skippedImageParts: Int,
    val skippedEmptyMessages: Int,
    val skippedForkMessages: Int,
    val skippedSessions: Int,
    val settingsApplied: Boolean = false,
)
