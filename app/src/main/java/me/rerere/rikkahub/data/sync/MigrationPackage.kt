package me.rerere.rikkahub.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 备份「迁移包」的结构与编解码（**纯逻辑**，不碰文件系统与数据库）。
 *
 * 解决的问题：常规备份包里的凭证（`VaultCredentialEntity.valueEncrypted`）与 provider 配置
 * 都是**本机 Keystore 加密**的 —— 文件级口令加密只防「被人看」，换机后本机密钥不在就解不开。
 * 迁移包在**导出时**把这两块解成明文、放进 zip 的 `migration/` 段，再用同一口令加密整个包；
 * 导入时用**新设备 Keystore** 重新加密写回。
 *
 * ⚠ 红线：`migration/credentials.json` 与 `migration/providers.json` **含明文密钥**。
 * 它们只存在于「口令加密前」的中间产物里 —— 用完即删，**不得**留在应用目录、**不得**上传云盘。
 */
@Serializable
data class MigrationManifest(
    val version: Int = MigrationPackage.CURRENT_VERSION,
    val exportedAt: Long = 0,
    /** 本次导出的备份项（如 DATABASE / SETTINGS），便于导入侧核对。 */
    val items: List<String> = emptyList(),
    /** 加密方式标记：目前只有口令加密。 */
    val encryption: String = ENCRYPTION_PASSWORD,
) {
    companion object {
        const val ENCRYPTION_PASSWORD = "password"
    }
}

/** 迁移导入回滚点文件名前缀（导入前自动做的同机备份）：不是临时文件，[cleanupStaleBackupTemps] 不得清理。 */
internal const val MIGRATION_ROLLBACK_FILE_PREFIX = "migration_rollback_"

/**
 * 授权类配置的**明文**形态（仅供迁移包内部使用）：工具 always-allow 与全局
 * auto-approve、明文 http 永久放行主机、外部自动化开关与受信包名。
 *
 * 全部字段带默认值：旧包没有这一段时不写回（本机授权保持不变）；段内缺字段
 * （更早的形态）按默认值解码，不抛 MissingFieldException。授权本身是敏感
 * 配置，只进整包口令加密的迁移段，不单独落盘。
 */
@Serializable
data class ToolApprovalsBackup(
    val alwaysAllowToolNames: List<String> = emptyList(),
    val globalAutoApproveYolo: Boolean = false,
    val cleartextAlwaysHosts: List<String> = emptyList(),
    val externalAutomationEnabled: Boolean = false,
    val externalAutomationTrustedPackages: List<String> = emptyList(),
) {
    /** 归一化：去空白、去重、排序；workspace_ 前缀工具是按工作区授权的，不进全局集。 */
    fun sanitized(): ToolApprovalsBackup =
        copy(
            alwaysAllowToolNames = alwaysAllowToolNames.cleanNames().filterNot { it.startsWith("workspace_") },
            cleartextAlwaysHosts = cleartextAlwaysHosts.cleanNames(),
            externalAutomationTrustedPackages = externalAutomationTrustedPackages.cleanNames(),
        )

    private fun List<String>.cleanNames(): List<String> =
        map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
}

/**
 * 独立配置存储的**明文**形态（仅供迁移包内部使用）：Telegram 机器人、凭证审计参数、
 * 浏览器/Termux/通知监听/技能商店等独立 DataStore 与若干 SharedPreferences 配置。
 *
 * 全部字段带默认值：旧包没有这一段时不写回（本机配置保持不变）；段内缺字段按默认值
 * 解码。含机器人令牌、代理口令与技能密钥等敏感值，只进整包口令加密的迁移段，
 * 不单独落盘。运行时状态（轮询偏移、验证时间戳、任务进度、会话与设备锁）不进本段。
 */
@Serializable
data class AppConfigBackup(
    val telegram: TelegramConfigBackup = TelegramConfigBackup(),
    val vaultAuditCap: Int = 500,
    val vaultAuditRetentionDays: Int = 30,
    val vaultAuditRollupMinutes: Int = 10,
    val browserToolEnabled: Map<String, Boolean> = emptyMap(),
    val browserPerToolTimeoutMs: Long = 30_000L,
    val browserSingleTaskTimeoutMs: Long = 300_000L,
    val browserSearchEngineId: String = "",
    val termux: TermuxConfigBackup = TermuxConfigBackup(),
    val notificationWhitelist: List<String> = emptyList(),
    val skillStoreSources: List<SkillStoreSourceBackup> = emptyList(),
    val skillSecrets: List<SkillSecretBackup> = emptyList(),
    val appLocaleTag: String = "",
    val autoTask: AutoTaskConfigBackup = AutoTaskConfigBackup(),
    val uiPreferences: UiPreferencesBackup = UiPreferencesBackup(),
    val webServerLanWarningAcknowledged: Boolean = false,
    val collapsedProviderIds: List<String> = emptyList(),
) {
    /** 归一化：去空白、去重；技能商店源按 URL 去重并限量，密钥按 (技能, 名称) 去重。 */
    fun sanitized(): AppConfigBackup =
        copy(
            telegram = telegram.copy(
                whitelist = telegram.whitelist.distinct().sorted(),
                customCommands = telegram.customCommands.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            ),
            browserToolEnabled = browserToolEnabled.filterKeys { it.isNotBlank() },
            notificationWhitelist = notificationWhitelist.cleanNames(),
            skillStoreSources = skillStoreSources
                .map { it.copy(name = it.name.trim(), url = it.url.trim()) }
                .filter { it.url.isNotEmpty() }
                .distinctBy { it.url }
                .take(MAX_SKILL_STORE_SOURCES),
            skillSecrets = skillSecrets
                .filter { it.skillName.isNotBlank() && it.secretName.isNotBlank() }
                .distinctBy { it.skillName to it.secretName },
            collapsedProviderIds = collapsedProviderIds.cleanNames(),
        )

    private fun List<String>.cleanNames(): List<String> =
        map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

    companion object {
        const val MAX_SKILL_STORE_SOURCES = 20
    }
}

@Serializable
data class TelegramConfigBackup(
    val botToken: String = "",
    val enabled: Boolean = false,
    val defaultChatId: Long? = null,
    val whitelist: List<Long> = emptyList(),
    val assistantId: String? = null,
    /** "name|description" 行，与本机存储形态一致。 */
    val customCommands: List<String> = emptyList(),
    val streamScreenshots: Boolean = true,
    val apiBaseUrl: String = "",
    val proxyEnabled: Boolean = false,
    val proxyType: String = "SOCKS5",
    val proxyHost: String = "",
    val proxyPort: Int = 0,
    val proxyUsername: String = "",
    val proxyPassword: String = "",
)

@Serializable
data class TermuxConfigBackup(
    val commandTimeoutMs: Long = 60_000L,
    val turnBudgetMs: Long = 600_000L,
    val verifyTimeoutMs: Long = 8_000L,
    val defaultWorkingDir: String = "/data/data/com.termux/files/home",
    val maxStdoutBytes: Int = 8_000,
    val maxStderrBytes: Int = 2_000,
    val aptWrapEnabled: Boolean = true,
)

@Serializable
data class SkillStoreSourceBackup(
    val id: String = "",
    val name: String = "",
    val url: String = "",
    val enabled: Boolean = true,
)

@Serializable
data class SkillSecretBackup(
    val skillName: String = "",
    val secretName: String = "",
    val value: String = "",
)

@Serializable
data class AutoTaskConfigBackup(
    val message: String = "",
    val modeIdle: Boolean = true,
    val modeDaily: Boolean = false,
    val dailyTimes: List<String> = emptyList(),
    val intervalSeconds: Int = 60,
    val useFixedMessage: Boolean = true,
    val useTaskList: Boolean = false,
    val tasks: List<String> = emptyList(),
    val taskFileName: String = "",
    val triggerCount: Int = 1,
)

/** `rikkahub.preferences` 里的界面与日志开关（自动任务配置单独一段）。 */
@Serializable
data class UiPreferencesBackup(
    val colorMode: String = "SYSTEM",
    val amoledDark: Boolean = false,
    val createNewConversationOnStart: Boolean = true,
    val agentOverlayEnabled: Boolean = true,
    val imModeEnabled: Boolean = false,
    val appLogEnabled: Boolean = true,
    val appLogMinLevel: String = "I",
    val appLogVerboseFile: Boolean = false,
)

/** 一条凭证的**明文**形态（仅供迁移包内部使用）。 */
@Serializable
data class MigrationCredential(
    val name: String,
    val value: String,
    val type: String = "",
    val group: String = "",
    val description: String = "",
    /** 非敏感元数据（endpoint / header / username 等）的 JSON 串，原样搬运。 */
    val metaJson: String? = null,
    /** SSH / GPG 类条目的公钥行（非敏感）。 */
    val publicKey: String? = null,
)

object MigrationPackage {

    /** 迁移包内明文段所在的目录名。 */
    const val DIR = "migration"
    const val MANIFEST_NAME = "MANIFEST.json"
    const val CREDENTIALS_NAME = "credentials.json"
    const val PROVIDERS_NAME = "providers.json"
    const val SSH_HOSTS_NAME = "ssh_hosts.json"
    const val SCHEDULED_JOBS_NAME = "scheduled_jobs.json"
    const val TOOL_APPROVALS_NAME = "tool_approvals.json"
    const val APP_CONFIG_NAME = "app_config.json"
    const val KEYBOARD_SETTINGS_NAME = "keyboard_settings.json"

    /**
     * 结构版本：加字段/改语义时递增，导入侧据此拒绝不兼容的包。
     * v2：新增 ssh_hosts.json / scheduled_jobs.json 两段（可选，旧包 v1 仍可导入）。
     * v3：新增 tool_approvals.json 段（可选，旧包 v1/v2 仍可导入，授权保持本机现状）。
     * v4：新增 app_config.json 段（可选，旧包 v1-v3 仍可导入，独立配置保持本机现状）。
     * v5：新增 keyboard_settings.json 段（可选，旧包 v1-v4 仍可导入，键盘配置保持本机现状）。
     */
    const val CURRENT_VERSION = 5

    private val migrationJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun buildManifest(
        exportedAt: Long,
        items: List<String>,
    ): MigrationManifest =
        MigrationManifest(
            version = CURRENT_VERSION,
            exportedAt = exportedAt,
            items = items,
            encryption = MigrationManifest.ENCRYPTION_PASSWORD,
        )

    fun encodeManifest(manifest: MigrationManifest): String = migrationJson.encodeToString(manifest)

    /** 解析 MANIFEST；非法 JSON 或缺关键字段时返回 null（调用方据此判定「不是迁移包」）。 */
    fun parseManifest(raw: String): MigrationManifest? =
        runCatching { migrationJson.decodeFromString<MigrationManifest>(raw) }
            .getOrNull()
            ?.takeIf { it.version in 1..CURRENT_VERSION && it.encryption == MigrationManifest.ENCRYPTION_PASSWORD }

    fun encodeCredentials(credentials: List<MigrationCredential>): String =
        migrationJson.encodeToString(credentials)

    /** 解析凭证明文段；非法 JSON 返回 null（不静默当成空清单，避免「导入后凭证全没了」）。 */
    fun parseCredentials(raw: String): List<MigrationCredential>? =
        runCatching { migrationJson.decodeFromString<List<MigrationCredential>>(raw) }.getOrNull()

    fun encodeToolApprovals(approvals: ToolApprovalsBackup): String =
        migrationJson.encodeToString(approvals.sanitized())

    /** 解析授权段；非法 JSON 返回 null（不静默当成空授权，避免「导入后授权全没了」）。 */
    fun parseToolApprovals(raw: String): ToolApprovalsBackup? =
        runCatching { migrationJson.decodeFromString<ToolApprovalsBackup>(raw) }.getOrNull()?.sanitized()

    /**
     * zip 条目名（相对路径）里是否含迁移段 —— 用于把「迁移包」与常规备份包区分开，
     * 避免用户拿旧包走新流程（反之亦然）。
     */
    fun looksLikeMigrationPackage(entryNames: Collection<String>): Boolean =
        entryNames.any { name -> name.trimStart('/') == "$DIR/$MANIFEST_NAME" }

    /** 迁移段里是否至少包含一段可应用的内容（用于拒绝只有清单的空包）。 */
    fun hasLogicalPayload(entryNames: Collection<String>): Boolean =
        entryNames.any { name ->
            val normalized = name.trimStart('/')
            normalized in setOf(
                "$DIR/$CREDENTIALS_NAME",
                "$DIR/$PROVIDERS_NAME",
                "$DIR/$SSH_HOSTS_NAME",
                "$DIR/$SCHEDULED_JOBS_NAME",
                "$DIR/$TOOL_APPROVALS_NAME",
                "$DIR/$APP_CONFIG_NAME",
                "$DIR/$KEYBOARD_SETTINGS_NAME",
            )
        }
}

private val appConfigJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

fun encodeAppConfigBackup(config: AppConfigBackup): String =
    appConfigJson.encodeToString(config.sanitized())

/** 解析独立配置段；非法 JSON 返回 null（不静默当成空配置，避免「导入后配置全没了」）。 */
fun parseAppConfigBackup(raw: String): AppConfigBackup? =
    runCatching { appConfigJson.decodeFromString<AppConfigBackup>(raw) }.getOrNull()?.sanitized()

/**
 * 配套键盘设置段：键盘侧导出的设置 JSON 原样内嵌为字符串字段，
 * 本应用不解析其内部结构（键盘侧 schema 自行演进），只做格式版本与
 * 大小校验。大小上限与 binder 事务容量对齐，超限明示失败不截断。
 */
@Serializable
data class KeyboardSettingsBackup(
    val format: Int = CURRENT_FORMAT,
    val settingsJson: String = "",
) {
    companion object {
        const val CURRENT_FORMAT = 1

        /** 设置 JSON 字符上限：导出/导入都走 binder 事务，超限无法可靠传输。 */
        const val MAX_SETTINGS_CHARS = 512 * 1024
    }
}

/**
 * 编码键盘设置段；设置为空或超限返回 null，调用方明示「键盘设置未进包」，
 * 不写空段冒充已备份。
 */
fun encodeKeyboardSettingsBackup(settingsJson: String): String? {
    if (settingsJson.isBlank() ||
        settingsJson.length > KeyboardSettingsBackup.MAX_SETTINGS_CHARS
    ) {
        return null
    }
    return appConfigJson.encodeToString(
        KeyboardSettingsBackup(settingsJson = settingsJson),
    )
}

/**
 * 解析键盘设置段，返回键盘侧设置 JSON 原文；非法 JSON、格式版本不认识、
 * 内容为空或超限一律返回 null（不静默当成空配置写回键盘）。
 */
fun parseKeyboardSettingsBackup(raw: String): String? =
    runCatching { appConfigJson.decodeFromString<KeyboardSettingsBackup>(raw) }
        .getOrNull()
        ?.takeIf {
            it.format == KeyboardSettingsBackup.CURRENT_FORMAT &&
                it.settingsJson.isNotBlank() &&
                it.settingsJson.length <= KeyboardSettingsBackup.MAX_SETTINGS_CHARS
        }
        ?.settingsJson

private const val ZIP_BUFFER_SIZE = 64 * 1024
private const val STALE_TEMP_MAX_AGE_MS = 2L * 60 * 60 * 1000
private const val DISK_SAFETY_MARGIN_BYTES = 16L * 1024 * 1024

/**
 * 把若干文本条目追加进一个已有 zip，**写出到 [target]**（不改动 [source]）。
 *
 * - [source] 里若已有与 [extraEntries] 同名的条目，以追加的为准（原条目被丢弃，避免 zip 内重名）；
 * - [target] 必须与 [source] 不是同一个文件（避免边读边写）。
 */
internal fun appendTextEntriesToZip(
    source: File,
    extraEntries: Map<String, String>,
    target: File,
) {
    require(source.absolutePath != target.absolutePath) { "source and target must differ" }
    BoundedBackupZipInputStream(BufferedInputStream(source.inputStream(), ZIP_BUFFER_SIZE)).use { zipIn ->
        BoundedBackupZipOutputStream(BufferedOutputStream(target.outputStream(), ZIP_BUFFER_SIZE)).use { zipOut ->
            copyZipEntriesExcept(zipIn, zipOut, extraEntries.keys)
            writeZipTextEntries(zipOut, extraEntries)
        }
    }
}

/** 复制原 zip 的条目（跳过 [skip] 里的名字，避免与追加段重名）。 */
private fun copyZipEntriesExcept(
    zipIn: ZipInputStream,
    zipOut: ZipOutputStream,
    skip: Set<String>,
) {
    var entry = zipIn.nextEntry
    while (entry != null) {
        if (!entry.isDirectory && entry.name !in skip) {
            zipOut.putNextEntry(ZipEntry(entry.name))
            zipIn.copyTo(zipOut, bufferSize = ZIP_BUFFER_SIZE)
            zipOut.closeEntry()
        }
        zipIn.closeEntry()
        entry = zipIn.nextEntry
    }
}

private fun writeZipTextEntries(
    zipOut: ZipOutputStream,
    entries: Map<String, String>,
) {
    entries.forEach { (name, content) ->
        zipOut.putNextEntry(ZipEntry(name))
        zipOut.write(content.encodeToByteArray())
        zipOut.closeEntry()
    }
}

/**
 * 列出 zip 里的条目名（不解压内容）。
 * 优先走 [ZipFile] 读取文件末尾 Central Directory（130MB+ 包 O(1) 毫秒级完成），
 * 仅在流式无索引归档时回退到 [ZipInputStream]。
 */
/** 合法空 ZIP 只有一条 End of Central Directory 记录（签名 PK\u0005\u0006）。 */
private fun isEmptyZipArchive(zipFile: File): Boolean {
    if (!zipFile.isFile || zipFile.length() < 22) return false
    return runCatching {
        java.io.RandomAccessFile(zipFile, "r").use { raf ->
            val tailSize = minOf(raf.length(), 22L + 65_536L).toInt()
            val tail = ByteArray(tailSize)
            raf.seek(raf.length() - tailSize)
            raf.readFully(tail)
            (0..tailSize - 22).any { i ->
                tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                    tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
            }
        }
    }.getOrDefault(false)
}

internal fun listZipEntryNames(zipFile: File): List<String> {
    return try {
        listZipEntryNamesFromZipFile(zipFile)
    } catch (e: BackupCorruptException) {
        throw e
    } catch (_: Exception) {
        listZipEntryNamesFromStream(zipFile)
    }
}

private fun listZipEntryNamesFromZipFile(zipFile: File): List<String> =
    ZipFile(zipFile).use { zf ->
        val names = mutableListOf<String>()
        val entries = zf.entries()
        var entryCount = 0
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (entryCount >= MAX_BACKUP_ARCHIVE_ENTRIES) {
                throw BackupCorruptException("Backup ZIP contains more than $MAX_BACKUP_ARCHIVE_ENTRIES entries")
            }
            entryCount++
            if (!entry.isDirectory) names += entry.name.trimStart('/')
        }
        names
    }

private fun listZipEntryNamesFromStream(zipFile: File): List<String> =
    try {
        val names = BoundedBackupZipInputStream(
            BufferedInputStream(zipFile.inputStream(), ZIP_BUFFER_SIZE),
        ).use(::collectZipEntryNames)
        // 非 ZIP 内容在流式读取下不抛错、只得到零条目：与合法空包区分开。
        if (names.isEmpty() && !isEmptyZipArchive(zipFile)) {
            throw BackupCorruptException("Backup file is not a readable ZIP archive")
        }
        names
    } catch (e: BackupCorruptException) {
        throw e
    } catch (e: IOException) {
        // 索引与流式读取都失败是损坏包，不能伪装成空包继续走恢复成功路径。
        throw BackupCorruptException("Backup ZIP is unreadable: ${e.message}", e)
    }

private fun collectZipEntryNames(zipIn: ZipInputStream): List<String> {
    val names = mutableListOf<String>()
    var entry = zipIn.nextEntry
    while (entry != null) {
        if (!entry.isDirectory) names += entry.name.trimStart('/')
        zipIn.closeEntry()
        entry = zipIn.nextEntry
    }
    return names
}

/**
 * 读取 zip 内某个文本条目的内容；不存在或读取失败返回 null。
 * 优先走 [ZipFile] Central Directory 直接定位位于包尾的 `migration/` 条目，
 * 避免 [ZipInputStream] 顺序解压跳过前序 130MB+ 数据库与附件条目。
 */
internal fun readTextEntry(
    zipFile: File,
    entryName: String,
    budget: BackupJsonBudget = BackupJsonBudget(),
): String? {
    val normalizedTarget = entryName.trimStart('/')
    return try {
        readTextEntryFromZipFile(zipFile, normalizedTarget, budget)
    } catch (e: BackupCorruptException) {
        throw e
    } catch (_: Exception) {
        readTextEntryFromStream(zipFile, normalizedTarget, budget)
    }
}

private fun readTextEntryFromZipFile(
    zipFile: File,
    normalizedTarget: String,
    budget: BackupJsonBudget,
): String? =
    ZipFile(zipFile).use { zf ->
        val entry =
            zf.getEntry(normalizedTarget)
                ?: zf.getEntry("/$normalizedTarget")
                ?: zf.entries().asSequence().firstOrNull {
                    !it.isDirectory && it.name.trimStart('/') == normalizedTarget
                }
                ?: return@use null
        zf.getInputStream(entry).use { budget.readText(it) }
    }

private fun readTextEntryFromStream(
    zipFile: File,
    normalizedTarget: String,
    budget: BackupJsonBudget,
): String? =
    try {
        var sawEntry = false
        val text = BoundedBackupZipInputStream(
            BufferedInputStream(zipFile.inputStream(), ZIP_BUFFER_SIZE),
        ).use { zipIn ->
            findTextEntry(zipIn, normalizedTarget, budget) { sawEntry = true }
        }
        if (!sawEntry && !isEmptyZipArchive(zipFile)) {
            throw BackupCorruptException("Backup file is not a readable ZIP archive")
        }
        text
    } catch (e: BackupCorruptException) {
        throw e
    } catch (e: IOException) {
        throw BackupCorruptException("Backup ZIP is unreadable: ${e.message}", e)
    }

private fun findTextEntry(
    zipIn: ZipInputStream,
    normalizedTarget: String,
    budget: BackupJsonBudget,
    onEntrySeen: () -> Unit = {},
): String? {
    var entry = zipIn.nextEntry
    while (entry != null) {
        onEntrySeen()
        if (!entry.isDirectory && entry.name.trimStart('/') == normalizedTarget) {
            return budget.readText(zipIn)
        }
        zipIn.closeEntry()
        entry = zipIn.nextEntry
    }
    return null
}

/**
 * 清理缓存目录中因上次进程被杀或异常中断残留的过期备份临时文件（默认超过 2 小时）。
 */
internal fun cleanupStaleBackupTemps(cacheDir: File, maxAgeMs: Long = STALE_TEMP_MAX_AGE_MS) {
    if (!cacheDir.isDirectory) return
    val cutoff = System.currentTimeMillis() - maxAgeMs
    cacheDir.listFiles().orEmpty().forEach { file ->
        if (!file.isFile || file.lastModified() >= cutoff) return@forEach
        val name = file.name
        // 回滚点不是临时文件：哪怕超过 2 小时也不清理（用户可能隔天才发现导入有问题要回退）。
        if (name.startsWith(MIGRATION_ROLLBACK_FILE_PREFIX)) return@forEach
        val isBackupTemp =
            name.startsWith("backup_") ||
                name.startsWith("migration_") ||
                name.startsWith("backup-db-") ||
                name.startsWith("temp_restore_") ||
                name.startsWith("temp_migration_") ||
                name.startsWith("temp_chatbox_") ||
                name.startsWith("temp_cherry_") ||
                name.startsWith("safe-mode-")
        if (isBackupTemp) {
            runCatching { file.delete() }
        }
    }
}

/**
 * 写大文件前的磁盘可用空间预检（参考 Signal / Seedvault 备份预检策略）。
 * 当目标分区报告了有效 `usableSpace` (> 0) 且不足 `requiredBytes + 16 MiB` 时提前抛清晰错误。
 */
internal fun ensureSufficientDiskSpace(targetDir: File, requiredBytes: Long) {
    if (requiredBytes <= 0L) return
    val dir = if (targetDir.isDirectory) targetDir else targetDir.parentFile ?: return
    val usable = dir.usableSpace
    val needed = requiredBytes + DISK_SAFETY_MARGIN_BYTES
    if (usable in 1 until needed) {
        val usableMb = usable / (1024 * 1024)
        val neededMb = needed / (1024 * 1024)
        throw IOException("Not enough free disk space (about ${usableMb}MB available, at least ${neededMb}MB required)")
    }
}
