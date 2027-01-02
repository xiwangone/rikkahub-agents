package me.rerere.rikkahub.data.sync

import android.content.Context
import java.io.File
import androidx.core.content.edit
import me.rerere.rikkahub.browser.BrowserConfigSnapshot
import me.rerere.rikkahub.browser.BrowserPreferences
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.notifications.NotificationListenerConfig
import me.rerere.rikkahub.data.notifications.NotificationListenerPreferences
import me.rerere.rikkahub.data.preferences.TermuxPreferences
import me.rerere.rikkahub.data.preferences.TermuxRuntimeConfig
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import me.rerere.rikkahub.data.vault.VaultAuditConfig
import me.rerere.rikkahub.data.vault.VaultPreferences
import me.rerere.rikkahub.skills.SkillStoreSource
import me.rerere.rikkahub.skills.SkillStoreSourceStore
import me.rerere.rikkahub.skills.js.SkillSecretsStore
import me.rerere.rikkahub.ui.components.ai.AutoTaskConfig
import me.rerere.rikkahub.ui.components.ai.readAutoTaskConfig
import me.rerere.rikkahub.ui.components.ai.writeAutoTaskConfig
import me.rerere.rikkahub.utils.AppLocale

private const val TAG = "AppConfigBackupStores"

// SharedPreferences 键名与各设置页共用同一份存储；键名集中列在这里，
// 设置页改键名时必须同步改本文件，否则备份恢复会写到无人读的键上。
private const val UI_PREFS = "rikkahub.preferences"
private const val KEY_COLOR_MODE = "colorMode"
private const val KEY_AMOLED_DARK = "amoledDark"
private const val KEY_CREATE_NEW_ON_START = "create_new_conversation_on_start"
private const val KEY_AGENT_OVERLAY = "agent_overlay_enabled"
private const val KEY_IM_MODE = "im_mode"
private const val WEB_SERVER_SECURITY_PREFS = "web_server_security"
private const val KEY_LAN_WARNING_ACK = "lan_access_warning_acknowledged"
private const val MODEL_LIST_PREFS = "model_list"
private const val KEY_COLLAPSED_PROVIDERS = "collapsed_provider_ids"

/**
 * 独立配置存储的备份适配：Telegram、凭证审计参数、浏览器、Termux、通知监听、
 * 技能商店来源与技能密钥、语言、自动任务、界面/日志开关等不在 settings.json
 * 与数据库里的用户配置。
 *
 * 导出时逐店解密/读取成 [AppConfigBackup] 明文形态（只进整包口令加密的迁移段）；
 * 恢复时整份替换各店（以包内配置为准，不与本机合并）。运行时状态与设备绑定项
 * 不在范围内：Telegram 轮询偏移、Termux 验证时间戳、自动任务进度、指纹开关、
 * 会话密钥与设备锁均保持本机现状。
 */
class AppConfigBackupStores(
    private val context: Context,
    private val dataStores: DataStores,
    private val skillStores: SkillStores,
) {
    /** 独立 DataStore 一组：Telegram / 凭证审计 / 浏览器 / Termux / 通知监听。 */
    class DataStores(
        val telegram: TelegramBotPreferences,
        val vault: VaultPreferences,
        val browser: BrowserPreferences,
        val termux: TermuxPreferences,
        val notification: NotificationListenerPreferences,
    )

    /** 技能一组：商店来源与技能密钥。 */
    class SkillStores(
        val sources: SkillStoreSourceStore,
        val secrets: SkillSecretsStore,
    )

    suspend fun collect(): AppConfigBackup = collectWithSkippedSkillSecrets().first

    /**
     * 同 [collect]，另返回因解不开未进备份的技能密钥条数，供备份统计明示。
     */
    suspend fun collectWithSkippedSkillSecrets(): Pair<AppConfigBackup, Int> {
        val telegram = dataStores.telegram.current()
        val audit = dataStores.vault.auditSnapshot()
        val browser = dataStores.browser.snapshotConfig()
        val termux = dataStores.termux.snapshot()
        val autoTask = readAutoTaskConfig(context)
        val uiPrefs = context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
        val (skillSecretEntries, skippedSkillSecrets) =
            skillStores.secrets.exportEntriesWithSkipped()
        return AppConfigBackup(
            telegram = TelegramConfigBackup(
                botToken = telegram.token,
                enabled = telegram.enabled,
                defaultChatId = telegram.defaultChatId,
                whitelist = telegram.whitelist.toList(),
                assistantId = telegram.assistantId,
                customCommands = telegram.customCommands.map { "${it.first}|${it.second}" },
                streamScreenshots = telegram.streamScreenshots,
                apiBaseUrl = telegram.apiBaseUrl,
                proxyEnabled = telegram.proxyEnabled,
                proxyType = telegram.proxyType,
                proxyHost = telegram.proxyHost,
                proxyPort = telegram.proxyPort,
                proxyUsername = telegram.proxyUsername,
                proxyPassword = telegram.proxyPassword,
            ),
            vaultAuditCap = audit.cap,
            vaultAuditRetentionDays = audit.retentionDays,
            vaultAuditRollupMinutes = audit.rollupMinutes,
            browserToolEnabled = browser.toolEnabled,
            browserPerToolTimeoutMs = browser.perToolTimeoutMs,
            browserSingleTaskTimeoutMs = browser.singleTaskTimeoutMs,
            browserSearchEngineId = browser.searchEngineId,
            termux = TermuxConfigBackup(
                commandTimeoutMs = termux.commandTimeoutMs,
                turnBudgetMs = termux.turnBudgetMs,
                verifyTimeoutMs = termux.verifyTimeoutMs,
                defaultWorkingDir = termux.defaultWorkingDir,
                maxStdoutBytes = termux.maxStdoutBytes,
                maxStderrBytes = termux.maxStderrBytes,
                aptWrapEnabled = termux.aptWrapEnabled,
            ),
            notificationWhitelist = dataStores.notification.current().whitelist.toList(),
            skillStoreSources = skillStores.sources.currentSources().map { source ->
                SkillStoreSourceBackup(
                    id = source.id,
                    name = source.name,
                    url = source.url,
                    enabled = source.enabled,
                )
            },
            skillSecrets = skillSecretEntries.map { (skill, name, value) ->
                SkillSecretBackup(skillName = skill, secretName = name, value = value)
            },
            appLocaleTag = AppLocale.currentTag(context),
            autoTask = AutoTaskConfigBackup(
                message = autoTask.message,
                modeIdle = autoTask.modeIdle,
                modeDaily = autoTask.modeDaily,
                dailyTimes = autoTask.dailyTimes,
                intervalSeconds = autoTask.intervalSeconds,
                useFixedMessage = autoTask.useFixedMessage,
                useTaskList = autoTask.useTaskList,
                tasks = autoTask.tasks,
                taskFileName = autoTask.taskFileName,
                triggerCount = autoTask.triggerCount,
            ),
            uiPreferences = UiPreferencesBackup(
                colorMode = uiPrefs.getString(KEY_COLOR_MODE, "SYSTEM") ?: "SYSTEM",
                amoledDark = uiPrefs.getBoolean(KEY_AMOLED_DARK, false),
                createNewConversationOnStart = uiPrefs.getBoolean(KEY_CREATE_NEW_ON_START, true),
                agentOverlayEnabled = uiPrefs.getBoolean(KEY_AGENT_OVERLAY, true),
                imModeEnabled = uiPrefs.getBoolean(KEY_IM_MODE, false),
                appLogEnabled = AppLog.isEnabled(context),
                appLogMinLevel = AppLog.getMinLevel(context).toString(),
                appLogVerboseFile = AppLog.isVerboseFileEnabled(context),
            ),
            webServerLanWarningAcknowledged = context
                .getSharedPreferences(WEB_SERVER_SECURITY_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_LAN_WARNING_ACK, false),
            collapsedProviderIds = context
                .getSharedPreferences(MODEL_LIST_PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_COLLAPSED_PROVIDERS, emptySet())
                .orEmpty()
                .toList(),
        ).sanitized() to skippedSkillSecrets
    }

    /**
     * Replace each independent config store with the backup. Completed stores
     * are durably checkpointed by payload identity, so a later failure retries
     * only unfinished stores on the next launch.
     */
    suspend fun restore(config: AppConfigBackup, restoreIdentity: String) {
        val clean = config.sanitized()
        val progress = AppConfigRestoreProgress(context.noBackupFilesDir, restoreIdentity)
        suspend fun step(name: String, block: suspend () -> Unit) {
            if (!progress.isComplete(name)) {
                block()
                progress.markComplete(name)
            }
        }
        step("telegram") {
            dataStores.telegram.restore(
                TelegramBotConfig(
                    clean.telegram.botToken,
                    clean.telegram.enabled,
                    clean.telegram.defaultChatId,
                    clean.telegram.whitelist.toSet(),
                    clean.telegram.assistantId,
                    clean.telegram.customCommands.mapNotNull { line ->
                        val idx = line.indexOf('|')
                        if (idx <= 0 || idx == line.lastIndex) null
                        else line.substring(0, idx) to line.substring(idx + 1)
                    },
                    clean.telegram.streamScreenshots,
                    clean.telegram.proxyEnabled,
                    clean.telegram.proxyType,
                    clean.telegram.proxyHost,
                    clean.telegram.proxyPort,
                    clean.telegram.proxyUsername,
                    clean.telegram.proxyPassword,
                    clean.telegram.apiBaseUrl,
                ),
            )
        }
        step("vaultAudit") {
            dataStores.vault.restoreAudit(
                VaultAuditConfig(
                    cap = clean.vaultAuditCap,
                    retentionDays = clean.vaultAuditRetentionDays,
                    rollupMinutes = clean.vaultAuditRollupMinutes,
                ),
            )
        }
        step("browser") {
            dataStores.browser.restoreConfig(
                BrowserConfigSnapshot(
                    toolEnabled = clean.browserToolEnabled,
                    perToolTimeoutMs = clean.browserPerToolTimeoutMs,
                    singleTaskTimeoutMs = clean.browserSingleTaskTimeoutMs,
                    searchEngineId = clean.browserSearchEngineId,
                ),
            )
        }
        step("termux") {
            dataStores.termux.restoreConfig(
                TermuxRuntimeConfig(
                    commandTimeoutMs = clean.termux.commandTimeoutMs,
                    turnBudgetMs = clean.termux.turnBudgetMs,
                    verifyTimeoutMs = clean.termux.verifyTimeoutMs,
                    defaultWorkingDir = clean.termux.defaultWorkingDir,
                    maxStdoutBytes = clean.termux.maxStdoutBytes,
                    maxStderrBytes = clean.termux.maxStderrBytes,
                    aptWrapEnabled = clean.termux.aptWrapEnabled,
                ),
            )
        }
        step("notification") {
            dataStores.notification.update {
                NotificationListenerConfig(whitelist = clean.notificationWhitelist.toSet())
            }
        }
        step("skillSources") {
            skillStores.sources.restoreSources(
                clean.skillStoreSources.map { source ->
                    SkillStoreSource(
                        id = source.id.ifBlank { java.util.UUID.randomUUID().toString() },
                        name = source.name,
                        url = source.url,
                        enabled = source.enabled,
                    )
                },
            )
        }
        step("skillSecrets") {
            skillStores.secrets.restoreEntries(
                clean.skillSecrets.map { Triple(it.skillName, it.secretName, it.value) },
            )
        }
        step("locale") { AppLocale.apply(context, clean.appLocaleTag) }
        step("autoTask") {
            writeAutoTaskConfig(
                context,
                AutoTaskConfig(
                    message = clean.autoTask.message,
                    modeIdle = clean.autoTask.modeIdle,
                    modeDaily = clean.autoTask.modeDaily,
                    dailyTimes = clean.autoTask.dailyTimes,
                    intervalSeconds = clean.autoTask.intervalSeconds,
                    useFixedMessage = clean.autoTask.useFixedMessage,
                    useTaskList = clean.autoTask.useTaskList,
                    tasks = clean.autoTask.tasks,
                    taskFileName = clean.autoTask.taskFileName,
                    triggerCount = clean.autoTask.triggerCount,
                    // 任务进度是运行时状态：恢复配置后从头开始，不接着旧进度跑。
                    taskIndex = 0,
                ),
            )
        }
        step("uiPreferences") { restoreGeneralUiPreferences(clean) }
        step("loggingPreferences") { restoreLoggingPreferences(clean) }
        step("webServerSecurity") { restoreWebServerSecurity(clean) }
        step("collapsedProviders") { restoreCollapsedProviders(clean) }
        if (!progress.clear()) {
            AppLog.w(TAG, "restore: completed progress journal remains on disk")
        }
        AppLog.i(
            TAG,
            "app config restored: telegramEnabled=${clean.telegram.enabled} " +
                "skillSources=${clean.skillStoreSources.size} skillSecrets=${clean.skillSecrets.size}",
        )
    }
    private fun restoreGeneralUiPreferences(config: AppConfigBackup) {
        val ui = config.uiPreferences
        context.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit {
            putString(KEY_COLOR_MODE, ui.colorMode)
            putBoolean(KEY_AMOLED_DARK, ui.amoledDark)
            putBoolean(KEY_CREATE_NEW_ON_START, ui.createNewConversationOnStart)
            putBoolean(KEY_AGENT_OVERLAY, ui.agentOverlayEnabled)
            putBoolean(KEY_IM_MODE, ui.imModeEnabled)
        }
    }

    private fun restoreLoggingPreferences(config: AppConfigBackup) {
        val ui = config.uiPreferences
        AppLog.setEnabled(context, ui.appLogEnabled)
        AppLog.setMinLevel(context, ui.appLogMinLevel.firstOrNull() ?: 'I')
        AppLog.setVerboseFileEnabled(context, ui.appLogVerboseFile)
    }

    private fun restoreWebServerSecurity(config: AppConfigBackup) {
        context.getSharedPreferences(WEB_SERVER_SECURITY_PREFS, Context.MODE_PRIVATE).edit {
            putBoolean(KEY_LAN_WARNING_ACK, config.webServerLanWarningAcknowledged)
        }
    }

    private fun restoreCollapsedProviders(config: AppConfigBackup) {
        context.getSharedPreferences(MODEL_LIST_PREFS, Context.MODE_PRIVATE).edit {
            putStringSet(KEY_COLLAPSED_PROVIDERS, config.collapsedProviderIds.toSet())
        }
    }
}


/** Durable progress for a multi-store app-config restore; names are allowlisted. */
internal class AppConfigRestoreProgress(directory: File, identity: String) {
    private val allowedSteps = setOf(
        "telegram", "vaultAudit", "browser", "termux", "notification",
        "skillSources", "skillSecrets", "locale", "autoTask", "uiPreferences",
        "loggingPreferences", "webServerSecurity", "collapsedProviders",
    )
    private val file = File(directory, "app-config-progress-${identityDigest(identity)}")
    private var completed: Set<String> = readCompleted()

    fun isComplete(step: String): Boolean {
        require(step in allowedSteps) { "Unknown app-config restore step" }
        return step in completed
    }

    fun markComplete(step: String) {
        require(step in allowedSteps) { "Unknown app-config restore step" }
        val next = completed + step
        check(file.parentFile?.isDirectory == true || file.parentFile?.mkdirs() == true) {
            "Cannot create app-config restore progress directory"
        }
        val temp = File(file.parentFile, "${file.name}.tmp-${java.util.UUID.randomUUID()}")
        temp.writeText(next.sorted().joinToString("\n"))
        check(temp.renameTo(file)) { "Cannot persist app-config restore progress" }
        completed = next
    }

    fun clear(): Boolean = !file.exists() || file.delete()

    private fun readCompleted(): Set<String> = runCatching {
        file.takeIf { it.isFile }?.readLines()?.filter { it in allowedSteps }?.toSet().orEmpty()
    }.getOrDefault(emptySet())

    private fun identityDigest(identity: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
