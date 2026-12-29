package me.rerere.rikkahub.data.sync

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.keyboard.KeyboardApiClient
import me.rerere.rikkahub.data.keyboard.exportSettings
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.SshHostRepository
import me.rerere.rikkahub.data.vault.CredentialVaultRepository
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val TAG = "LogicalBackup"

/**
 * 按域逻辑备份的域名清单。
 *
 * 用**字符串名**而不是 [me.rerere.rikkahub.data.datastore.WebDavConfig.BackupItem] /
 * [me.rerere.rikkahub.data.sync.s3.S3Config.BackupItem]：WebDAV 与 S3 各有独立枚举，
 * 逻辑层只认名字，两边各映射一次即可，不会出现「一个通道支持、另一个忘了」。
 */
object LogicalDomains {
    const val PROVIDERS = "PROVIDERS"
    const val VAULT_CREDENTIALS = "VAULT_CREDENTIALS"
    const val SSH_HOSTS = "SSH_HOSTS"
    const val SCHEDULED_JOBS = "SCHEDULED_JOBS"
    const val TOOL_APPROVALS = "TOOL_APPROVALS"
    const val APP_CONFIG = "APP_CONFIG"
    const val KEYBOARD_SETTINGS = "KEYBOARD_SETTINGS"

    val ALL: Set<String> =
        setOf(
            PROVIDERS, VAULT_CREDENTIALS, SSH_HOSTS, SCHEDULED_JOBS,
            TOOL_APPROVALS, APP_CONFIG, KEYBOARD_SETTINGS,
        )

    fun isLogical(name: String): Boolean = name in ALL

    /** 选择里是否含逻辑域 —— 这些域在包里是**明文**，因此必须整包口令加密。 */
    fun anySelected(names: Collection<String>): Boolean = names.any { isLogical(it) }

    /**
     * 当开启备份加密且勾选了 SETTINGS 或 DATABASE 时，自动补齐其依赖的跨机可解逻辑段：
     * - 勾 SETTINGS / PROVIDERS 时补齐 VAULT_CREDENTIALS（防止配置中的 `$$凭证名` 引用在换机恢复后悬空）；
     * - 勾 DATABASE 时补齐 VAULT_CREDENTIALS / SSH_HOSTS / SCHEDULED_JOBS（DB 内的 Keystore 密文换机后不可解，必须靠逻辑段重加密写回）；
     * - 勾 SETTINGS 或 DATABASE 时补齐 TOOL_APPROVALS 与 APP_CONFIG：授权与独立
     *   配置（Telegram/浏览器/Termux 等）在独立 DataStore 里，不随 settings.json /
     *   数据库走，整份恢复却丢它们等于换机后全部重新配置。
     * - 勾 SETTINGS 或 DATABASE 时补齐 KEYBOARD_SETTINGS：配套键盘配置在键盘
     *   应用里，不随本应用数据走；键盘未装/版本旧时该段明示跳过，不拖垮整包。
     */
    fun expandImpliedForEncryptedBackup(names: Collection<String>): Set<String> {
        val out = names.toMutableSet()
        if ("SETTINGS" in out || PROVIDERS in out) {
            out += PROVIDERS
            out += VAULT_CREDENTIALS
        }
        if ("SETTINGS" in out || "DATABASE" in out) {
            out += TOOL_APPROVALS
            out += APP_CONFIG
            out += KEYBOARD_SETTINGS
        }
        if ("DATABASE" in out) {
            out += VAULT_CREDENTIALS
            out += SSH_HOSTS
            out += SCHEDULED_JOBS
        }
        return out
    }

    /** 恢复侧按当前勾选过滤 `migration/` 逻辑段条目，保证细分粒度在打包与恢复两端严格对称。 */
    fun shouldRestoreEntry(entryPath: String, selectedNames: Collection<String>): Boolean {
        val normalized = entryPath.trimStart('/')
        if (normalized == "${MigrationPackage.DIR}/${MigrationPackage.MANIFEST_NAME}") return true
        val required = ENTRY_REQUIREMENTS[normalized] ?: return false
        return required.any { it in selectedNames }
    }

    /** 条目 -> 任一命中即恢复的勾选项集合。 */
    private val ENTRY_REQUIREMENTS: Map<String, List<String>> = mapOf(
        "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}" to
            listOf(VAULT_CREDENTIALS, PROVIDERS, "SETTINGS", "DATABASE"),
        "${MigrationPackage.DIR}/${MigrationPackage.PROVIDERS_NAME}" to
            listOf(PROVIDERS, "SETTINGS"),
        "${MigrationPackage.DIR}/${MigrationPackage.SSH_HOSTS_NAME}" to
            listOf(SSH_HOSTS, "DATABASE"),
        "${MigrationPackage.DIR}/${MigrationPackage.SCHEDULED_JOBS_NAME}" to
            listOf(SCHEDULED_JOBS, "DATABASE"),
        "${MigrationPackage.DIR}/${MigrationPackage.TOOL_APPROVALS_NAME}" to
            listOf(TOOL_APPROVALS, "SETTINGS", "DATABASE"),
        "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}" to
            listOf(APP_CONFIG, "SETTINGS", "DATABASE"),
        "${MigrationPackage.DIR}/${MigrationPackage.KEYBOARD_SETTINGS_NAME}" to
            listOf(KEYBOARD_SETTINGS, "SETTINGS", "DATABASE"),
    )
}

/**
 * 键盘设置段没能进包的原因。备份其余部分照常成功，但原因必须进结果明示，
 * 不静默丢弃键盘配置。
 */
enum class KeyboardSettingsBackupError {
    /** 未检出配套键盘。 */
    NOT_INSTALLED,

    /** 键盘接口版本太旧，不支持设置导出，需升级键盘。 */
    NEEDS_UPGRADE,

    /** 配套包名已检出但签名证书与本应用不一致，拒绝读取其设置。 */
    CERT_MISMATCH,

    /** 键盘已装但读取失败（绑定/权限/空配置/超限等，详情见日志）。 */
    FAILED,
}

/**
 * 键盘客户端失败原因到备份明示原因的映射：未装、需升级、证书不符
 * 各自单列，其余归读取失败，不把疑似冒充包混进笼统失败。
 */
fun keyboardSettingsBackupErrorFor(
    failure: KeyboardApiClient.Failure,
): KeyboardSettingsBackupError = when (failure) {
    KeyboardApiClient.Failure.NOT_INSTALLED ->
        KeyboardSettingsBackupError.NOT_INSTALLED
    KeyboardApiClient.Failure.KEYBOARD_API_TOO_OLD ->
        KeyboardSettingsBackupError.NEEDS_UPGRADE
    KeyboardApiClient.Failure.CERT_MISMATCH ->
        KeyboardSettingsBackupError.CERT_MISMATCH
    else -> KeyboardSettingsBackupError.FAILED
}

/** 一次逻辑域导出的产物：zip 文本条目 + 供 UI 报告的统计。 */
data class LogicalExport(
    val entries: Map<String, String> = emptyMap(),
    val credentialCount: Int = 0,
    val undecryptableCredentials: Int = 0,
    val providersIncluded: Boolean = false,
    /** 键盘设置段未进包的原因；为 null 表示已进包或本次未选该域。 */
    val keyboardSettingsError: KeyboardSettingsBackupError? = null,
) {
    val isEmpty: Boolean get() = entries.isEmpty()
}

/**
 * 常规备份打包结果（附逻辑域统计，供 UI 如实报告）。
 *
 * [encryptionPassword] 是打包入口校验时冻结的本次口令：非空表示产物必须用
 * 它加密，为空表示本次不加密。调用方加密时只认这个快照，不再读当前开关；
 * 该字段不得写入日志（[toString] 已脱敏）。
 */
data class PreparedBackup(
    val file: File,
    val credentialCount: Int = 0,
    val undecryptableCredentials: Int = 0,
    val providersIncluded: Boolean = false,
    val encryptionPassword: String? = null,
    /** 因符号链接/逃逸被排除、未进包的源文件数。 */
    val excludedEntryCount: Int = 0,
    /** 键盘设置段未进包的原因；为 null 表示已进包或本次未选该域。 */
    val keyboardSettingsError: KeyboardSettingsBackupError? = null,
) {
    override fun toString(): String =
        "PreparedBackup(file=$file, credentialCount=$credentialCount, " +
            "undecryptableCredentials=$undecryptableCredentials, " +
            "providersIncluded=$providersIncluded, " +
            "encryptionPassword=${if (encryptionPassword == null) "null" else "***"})"
}

/** 打包统计（不含临时文件，上传/落盘后仍可回报给 UI）。 */
data class BackupStats(
    val credentialCount: Int = 0,
    val undecryptableCredentials: Int = 0,
    val providersIncluded: Boolean = false,
    val excludedEntryCount: Int = 0,
    /** 键盘设置段未进包的原因；为 null 表示已进包或本次未选该域。 */
    val keyboardSettingsError: KeyboardSettingsBackupError? = null,
)

fun PreparedBackup.toStats(): BackupStats =
    BackupStats(
        credentialCount = credentialCount,
        undecryptableCredentials = undecryptableCredentials,
        providersIncluded = providersIncluded,
        excludedEntryCount = excludedEntryCount,
        keyboardSettingsError = keyboardSettingsError,
    )

/** 两个配置类逻辑域的存储适配聚合（授权 + 独立配置），逻辑备份统一从这里取。 */
class BackupConfigStores(
    val approvals: ApprovalBackupStores,
    val appConfig: AppConfigBackupStores,
    /** 配套键盘客户端；为 null 时键盘设置段明示失败，不静默跳过。 */
    val keyboardApiClient: KeyboardApiClient? = null,
)

/**
 * 逻辑域导出：把「本机 Keystore 加密」的内容解成明文 JSON，写进备份包的 `migration/` 段，
 * 随后由调用方整包口令加密。
 *
 * 与原始 DATABASE 项的区别：DATABASE 拷的是 sqlite 文件，里面的 vault 密文/SSH 密文只在本机
 * 可解；逻辑域则先解密再打包，换机后由**新设备**重新加密 —— 这是「网络备份按迁移包逻辑」的核心。
 *
 * ⚠ 产物含明文密钥：只能写进即将被口令加密的 zip，不得单独落盘。
 */
class LogicalBackup(
    private val json: Json,
    private val settingsStore: SettingsStore,
    private val vaultRepository: CredentialVaultRepository,
    private val sshHostRepository: SshHostRepository,
    private val scheduledJobRepository: ScheduledJobRepository,
    private val configStores: BackupConfigStores,
) {
    private val keyboardApiClient: KeyboardApiClient? get() = configStores.keyboardApiClient
    suspend fun collect(itemNames: Collection<String>): LogicalExport {
        val wanted = itemNames.toSet()
        var credentialCount = 0
        var undecryptable = 0
        var keyboardSettingsError: KeyboardSettingsBackupError? = null
        val entries =
            buildMap {
                if (LogicalDomains.PROVIDERS in wanted) {
                    put(
                        "${MigrationPackage.DIR}/${MigrationPackage.PROVIDERS_NAME}",
                        json.encodeToString(settingsStore.settingsFlow.value.providers),
                    )
                }
                if (LogicalDomains.VAULT_CREDENTIALS in wanted) {
                    val (credentials, failed) = collectMigrationCredentials(vaultRepository)
                    credentialCount = credentials.size
                    undecryptable = failed
                    put(
                        "${MigrationPackage.DIR}/${MigrationPackage.CREDENTIALS_NAME}",
                        MigrationPackage.encodeCredentials(credentials),
                    )
                }
                if (LogicalDomains.SSH_HOSTS in wanted) {
                    put(
                        "${MigrationPackage.DIR}/${MigrationPackage.SSH_HOSTS_NAME}",
                        json.encodeToString(sshHostRepository.getAll()),
                    )
                }
                if (LogicalDomains.TOOL_APPROVALS in wanted) {
                    put(
                        "${MigrationPackage.DIR}/${MigrationPackage.TOOL_APPROVALS_NAME}",
                        MigrationPackage.encodeToolApprovals(configStores.approvals.collect()),
                    )
                }
                if (LogicalDomains.APP_CONFIG in wanted) {
                    // 技能密钥解不开的条数并入凭证解不开总数：备份成功提示
                    // 按这个总数明示缺失，不让技能密钥静默缺席。
                    val (appConfig, skippedSkillSecrets) =
                        configStores.appConfig.collectWithSkippedSkillSecrets()
                    undecryptable += skippedSkillSecrets
                    put(
                        "${MigrationPackage.DIR}/${MigrationPackage.APP_CONFIG_NAME}",
                        encodeAppConfigBackup(appConfig),
                    )
                }
                if (LogicalDomains.KEYBOARD_SETTINGS in wanted) {
                    // 键盘设置随备份：读不到只明示该段缺失，整包其余部分照常，
                    // 不因键盘未装/版本旧让整份备份失败。
                    val (entry, error) = collectKeyboardSettings()
                    keyboardSettingsError = error
                    if (entry != null) {
                        put(
                            "${MigrationPackage.DIR}/${MigrationPackage.KEYBOARD_SETTINGS_NAME}",
                            entry,
                        )
                    }
                }
                if (LogicalDomains.SCHEDULED_JOBS in wanted) {
                    put(
                        "${MigrationPackage.DIR}/${MigrationPackage.SCHEDULED_JOBS_NAME}",
                        json.encodeToString(scheduledJobRepository.getAll()),
                    )
                }
            }
        return LogicalExport(
            entries = entries,
            credentialCount = credentialCount,
            undecryptableCredentials = undecryptable,
            providersIncluded = LogicalDomains.PROVIDERS in wanted,
            keyboardSettingsError = keyboardSettingsError,
        )
    }

    /**
     * 读配套键盘设置并编码成备份段。返回（段内容, 失败原因）二选一：
     * 成功时原因为 null，失败时段内容为 null 且原因明示并记日志。
     */
    private suspend fun collectKeyboardSettings(): Pair<String?, KeyboardSettingsBackupError?> {
        val client = keyboardApiClient
        if (client == null) {
            AppLog.w(TAG, "keyboard settings backup skipped: client not wired")
            return null to KeyboardSettingsBackupError.FAILED
        }
        return when (val result = client.exportSettings()) {
            is KeyboardApiClient.Result.Ok -> {
                val entry = encodeKeyboardSettingsBackup(result.value)
                if (entry != null) {
                    AppLog.i(TAG, "keyboard settings included in backup")
                    entry to null
                } else {
                    AppLog.w(
                        TAG,
                        "keyboard settings backup skipped: settings empty or oversized " +
                            "(${result.value.length} chars)",
                    )
                    null to KeyboardSettingsBackupError.FAILED
                }
            }

            is KeyboardApiClient.Result.Err -> {
                val error = keyboardSettingsBackupErrorFor(result.failure)
                AppLog.w(
                    TAG,
                    "keyboard settings backup skipped: failure=${result.failure.name} " +
                        "detail=${result.detail ?: "none"}",
                )
                null to error
            }
        }
    }

    /** 把选中的逻辑域直接写进正在构建的 zip（含 MANIFEST）。 */
    suspend fun writeTo(zipOut: ZipOutputStream, itemNames: Collection<String>): LogicalExport {
        val export = collect(itemNames)
        if (export.isEmpty) return export
        writeTextEntry(
            zipOut,
            "${MigrationPackage.DIR}/${MigrationPackage.MANIFEST_NAME}",
            MigrationPackage.encodeManifest(
                MigrationPackage.buildManifest(
                    exportedAt = System.currentTimeMillis(),
                    items = itemNames.toList(),
                ),
            ),
        )
        export.entries.forEach { (name, content) -> writeTextEntry(zipOut, name, content) }
        return export
    }

    private fun writeTextEntry(zipOut: ZipOutputStream, name: String, content: String) {
        zipOut.putNextEntry(ZipEntry(name))
        zipOut.write(content.encodeToByteArray())
        zipOut.closeEntry()
    }
}
