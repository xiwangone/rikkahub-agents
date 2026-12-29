package me.rerere.rikkahub.data.datastore

import me.rerere.workspace.ShellDnsConfig
import me.rerere.workspace.WorkspaceShellBackend
import me.rerere.rikkahub.data.workspace.WorkspaceMountSwitch

import android.content.Context
import androidx.datastore.core.IOException
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.AppScope
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.costguards.LifetimeUsage
import me.rerere.rikkahub.costguards.MessageUsageSnapshot
import me.rerere.rikkahub.costguards.accumulateLifetimeUsage
import me.rerere.rikkahub.data.ai.mcp.LocalMcpProfile
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV4Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV5Migration
import me.rerere.rikkahub.data.datastore.migration.PreferenceStoreV6Migration
import me.rerere.rikkahub.data.model.TerminalCustomKey
import me.rerere.rikkahub.data.model.TerminalQuickCommand
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "PreferencesStore"
private const val SETTINGS_READ_RETRIES = 3

/** 消费者等待设置就绪的上限；初始化永久失败时避免协程无限挂起 */
private const val SETTINGS_READY_TIMEOUT_MS = 20_000L

/**
 * Corruption handler for the settings file: a corrupted file must not take the
 * providers with it. The handler receives no Context so it cannot read the backup
 * itself; it yields an empty set and the startup restore repopulates the providers
 * from the encrypted snapshot. Settings other than providers in a corrupted file
 * are unrecoverable by definition.
 */
internal val settingsCorruptionHandler = ReplaceFileCorruptionHandler<Preferences> { exception ->
    AppLog.e(TAG, "Settings file corrupted; starting from empty preferences", exception)
    emptyPreferences()
}

/**
 * Inserts a missing built-in default into the merged list at its pinned position.
 *
 * On-device built-in providers (AICore, LiteRT, llama.cpp) are pinned to the top
 * of the list in the order they appear in DEFAULT_PROVIDERS: AICore at 0, LiteRT
 * right after AICore, llama.cpp right after LiteRT (or right after AICore when
 * LiteRT is absent). Remote provider defaults append at the end so existing users
 * see no reordering of their configured remote providers.
 */
private fun insertMissingDefault(
    providers: MutableList<ProviderSetting>,
    defaultProvider: ProviderSetting,
) {
    when (defaultProvider) {
        is ProviderSetting.AICore -> providers.add(0, defaultProvider.copyProvider())
        is ProviderSetting.LiteRtLocal -> {
            // Insert right after AICore, or at 0 if AICore is absent.
            // indexOfFirst returns -1 when absent; -1 + 1 = 0, so insert at 0.
            val insertAt = providers.indexOfFirst { it is ProviderSetting.AICore } + 1
            providers.add(insertAt, defaultProvider.copyProvider())
        }
        is ProviderSetting.LlamaCppLocal -> {
            // Insert right after LiteRT, or right after AICore if LiteRT
            // was deleted, or at 0 if both are absent.
            val litertIndex = providers.indexOfFirst { it is ProviderSetting.LiteRtLocal }
            val insertAt = if (litertIndex >= 0) {
                litertIndex + 1
            } else {
                providers.indexOfFirst { it is ProviderSetting.AICore } + 1
            }
            providers.add(insertAt, defaultProvider.copyProvider())
        }
        else -> providers.add(defaultProvider.copyProvider())
    }
}

/**
 * Merges the stored provider list with the built-in defaults.
 *
 * The stored order is authoritative: dragging the list or adding a provider
 * at the front is kept as-is, and loading settings never re-sorts it. Only
 * missing built-ins are re-seeded — on-device providers are pinned at the
 * top in default order, remote defaults are appended at the end — and
 * providers the user deleted stay deleted. The builtIn flag is re-synced
 * from the defaults.
 */
internal fun mergeStoredProviders(
    stored: List<ProviderSetting>,
    deletedDefaultIds: Set<Uuid>,
): List<ProviderSetting> {
    val providers = stored.ifEmpty {
        DEFAULT_PROVIDERS.filter { p -> p.id !in deletedDefaultIds }
    }.toMutableList()
    DEFAULT_PROVIDERS.forEach { defaultProvider ->
        if (defaultProvider.id in deletedDefaultIds) return@forEach
        if (providers.none { it.id == defaultProvider.id }) {
            insertMissingDefault(providers, defaultProvider)
        }
    }
    return providers.map { provider ->
        // 注册表（ProviderDescriptors）是描述文案的唯一来源，按 id 索引；
        // 这里只同步 builtIn 标记，不再拷贝 description（ai 模块已去 Compose 化）
        val defaultProvider = DEFAULT_PROVIDERS.find { it.id == provider.id }
        val synced =
            if (defaultProvider != null) {
                provider.copyProvider(builtIn = defaultProvider.builtIn)
            } else {
                provider
            }
        // 默认模型改名与 provider 本身不在同一个字段：models 是随设置持久化的快照，不改会一直用旧名
        migrateRetiredDefaultModels(synced)
    }
}

/** 已停用的默认模型：旧 modelId → 旧显示名（只用于判断名字是不是用户自己改过）。 */
private val RETIRED_DEEPSEEK_DEFAULT_MODELS = mapOf(
    "deepseek-chat" to "DeepSeek Chat",
    "deepseek-reasoner" to "DeepSeek Reasoner",
)

/**
 * 默认模型改名迁移。
 *
 * provider.models 跟着设置一起持久化，改默认值只影响全新安装：不迁移的话，3.0.9 起
 * 新默认名只在全新安装可见，已安装用户仍把 deepseek-chat / deepseek-reasoner
 *（2026-07-24 官方停用）原样发给服务端。
 *
 * 只动命中旧名、且模型 id 能对上现行默认模板的条目（默认模型 id 固定，复制出来的
 * 提供商也沿用同一批 id）；用户自己改过的名字和其他模型原样保留。
 */
internal fun migrateRetiredDefaultModels(provider: ProviderSetting): ProviderSetting {
    if (provider.providerKey != "deepseek") return provider
    val templates = ProviderSetting.DeepSeek().models
    var changed = false
    val models = provider.models.map { model ->
        val retiredDisplayName = RETIRED_DEEPSEEK_DEFAULT_MODELS[model.modelId] ?: return@map model
        val template = templates.firstOrNull { it.id == model.id } ?: return@map model
        changed = true
        model.copy(
            modelId = template.modelId,
            displayName =
                if (model.displayName == retiredDisplayName) template.displayName else model.displayName,
            abilities = template.abilities,
            inputModalities = template.inputModalities,
        )
    }
    return if (changed) provider.copyProvider(models = models) else provider
}

private val Context.settingsStore by preferencesDataStore(
    name = "settings",
    corruptionHandler = settingsCorruptionHandler,
    produceMigrations = { context ->
        listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration(),
            // V4 writes the auto-compaction/retry defaults; V5 drops the stale fixed
            // 2k compaction target so the 1%-of-context default can take effect.
            // Order matters: V4 stamps version 4, V5 only runs when version < 5.
            PreferenceStoreV4Migration(),
            PreferenceStoreV5Migration(),
            PreferenceStoreV6Migration()
        )
    }
)

class SettingsStore(
    context: Context,
    scope: AppScope,
    /** Defaults to the app-scoped store; injection permits isolated host-side persistence tests. */
    private val dataStore: DataStore<Preferences> = context.settingsStore,
) : KoinComponent {
    private val appContext: Context = context.applicationContext ?: context
    @Volatile
    private var hasCompletedInitialDecode = false
    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // 迁移失败待重试的版本号集合（逗号分隔，如 "2,3"）：失败的迁移不冒充完成，
        // 后续迁移照常升版时靠这个标记在下次启动重试，成功后清除对应版本号。
        val MIGRATION_FAILURES = stringPreferencesKey("data_migration_failures")

        // 自动压缩与响应重试（与既有配置合并；V4 迁移引用）
        val ENABLE_AUTO_COMPACTION = booleanPreferencesKey("enable_auto_compaction")
        val AUTO_COMPACTION_THRESHOLD_MODE = stringPreferencesKey("auto_compaction_threshold_mode")
        val AUTO_COMPACTION_THRESHOLD_PERCENT = intPreferencesKey("auto_compaction_threshold_percent")
        val AUTO_COMPACTION_THRESHOLD_TOKENS_K = intPreferencesKey("auto_compaction_threshold_tokens_k")
        val AUTO_COMPACTION_KEEP_RECENT_TOOL_CALLS = intPreferencesKey("auto_compaction_keep_recent_tool_calls")
        val CONTEXT_COMPACTION_TARGET_TOKENS_K = intPreferencesKey("context_compaction_target_tokens_k")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val EXECUTION_BACKEND = stringPreferencesKey("execution_backend")
        val BACKEND_CONNECTIONS = stringPreferencesKey("backend_connections")
        // 会话累计用量（与压缩解耦；见 LifetimeUsage 注释）：{ 会话id -> LifetimeUsage }
        val CONV_LIFETIME_USAGE = stringPreferencesKey("conv_lifetime_usage")
        // 该键最多保留的会话数，避免无界增长
        const val LIFETIME_KEEP = 200
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val TITLE_MODEL = stringPreferencesKey("title_model")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val ENABLE_SUGGESTION = booleanPreferencesKey("enable_suggestion")
        val ENABLE_TOOL_AUTO_APPROVAL = booleanPreferencesKey("enable_tool_auto_approval")
        val ENABLE_TOOL_AUTO_APPROVAL_WEB_UI = booleanPreferencesKey("enable_tool_auto_approval_web_ui")
        val AUTO_GENERATE_TITLE = booleanPreferencesKey("auto_generate_title")
        val RESPONSE_STREAM_MAX_RETRIES = intPreferencesKey("response_stream_max_retries")
        val ENABLE_AUTO_RETRY = booleanPreferencesKey("enable_auto_retry")
        val SUGGESTION_MODEL = stringPreferencesKey("suggestion_model")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_LOCAL_ENABLED = booleanPreferencesKey("ocr_local_enabled")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
        val AUTO_COMPRESS_ENABLED = booleanPreferencesKey("auto_compress_enabled")
        val AUTO_COMPRESS_THRESHOLD = intPreferencesKey("auto_compress_threshold")
        val AUTO_COMPRESS_TOKEN_LIMIT = longPreferencesKey("auto_compress_token_limit")
        val AUTO_COMPRESS_TOKEN_BASE = longPreferencesKey("auto_compress_token_base")
        val CONTEXT_WINDOW_SIZE = longPreferencesKey("context_window_size")
        val AUTO_COMPRESS_MODE = intPreferencesKey("auto_compress_mode")
        val TOOL_OUTPUT_ENABLED = booleanPreferencesKey("tool_output_enabled")
        val TOOL_OUTPUT_MAX_CHARS = intPreferencesKey("tool_output_max_chars")
        val TOOL_OUTPUT_COMPACT_MAX_CHARS = intPreferencesKey("tool_output_compact_max_chars")

        // 提供商
        val PROVIDERS = stringPreferencesKey("providers")
        val MEDIA_GENERATION_PROVIDERS = stringPreferencesKey("media_generation_providers")
        // IDs of built-in providers the user explicitly deleted; the re-seed pass
        // skips these so deletions are sticky across app restarts.
        val DELETED_BUILTIN_PROVIDER_IDS = stringPreferencesKey("deleted_builtin_provider_ids")
        // Names of bundled default-on skills already seeded once; the re-seed pass
        // skips these so a later user disable sticks across app restarts.
        val AUTO_ENABLED_DEFAULT_SKILLS = stringPreferencesKey("auto_enabled_default_skills")
        // 用户显式删除的内置技能名。删除会连带清掉技能目录里的哨兵文件，只有把这个记录
        // 放在目录之外，才能区分「从未安装」与「装过又被删」，避免重启后被重新种回来。
        val DELETED_BUNDLED_SKILLS = stringPreferencesKey("deleted_bundled_skills")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // 子代理
        val SUB_AGENTS = stringPreferencesKey("sub_agents")
        /** 子代理默认工作区（未指定时子代理跑在哪里；null = 跟随父助手）。 */
        val SUB_AGENT_DEFAULT_WORKSPACE = stringPreferencesKey("sub_agent_default_workspace")
        /** 前台派发的子代理完成时是否也在会话里留一条回执（默认关：前台结果已作为工具返回值）。 */
        val SUB_AGENT_FOREGROUND_RECEIPT = booleanPreferencesKey("sub_agent_foreground_receipt")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")
        val WEBDAV_CONFIGS = stringPreferencesKey("webdav_configs")
        val ACTIVE_WEBDAV_CONFIG_ID = stringPreferencesKey("active_webdav_config_id")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")
        val UPLOAD_S3_CONFIG = stringPreferencesKey("upload_s3_config")
        val S3_CONFIGS = stringPreferencesKey("s3_configs")
        val ACTIVE_S3_CONFIG_ID = stringPreferencesKey("active_s3_config_id")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val LOCAL_MCP_SERVER_ENABLED = booleanPreferencesKey("local_mcp_server_enabled")
        val AI_AUTOMATION_MODE_ENABLED = booleanPreferencesKey("ai_automation_mode_enabled")
        val LOCAL_MCP_PROFILES = stringPreferencesKey("local_mcp_profiles")
        val LOCAL_MCP_ACTIVE_PROFILE_ID = stringPreferencesKey("local_mcp_active_profile_id")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_LISTEN_SCOPE = stringPreferencesKey("web_server_listen_scope")
        val WEB_SERVER_ALLOWED_NETWORKS = stringPreferencesKey("web_server_allowed_networks")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        /** 全局「网段预设」：Web 服务器 / 调试接口 / 本地 MCP 共用（CIDR 列表，JSON 数组） */
        val NETWORK_CIDR_PRESETS = stringPreferencesKey("network_cidr_presets")
        val SETTING_SHORTCUT_IDS = stringPreferencesKey("setting_shortcut_ids")
        val WORKSPACE_APK_MIRROR = stringPreferencesKey("workspace_apk_mirror")
        val WORKSPACE_APT_MIRROR = stringPreferencesKey("workspace_apt_mirror")
        val WORKSPACE_PIP_MIRROR = stringPreferencesKey("workspace_pip_mirror")
        val WORKSPACE_NPM_MIRROR = stringPreferencesKey("workspace_npm_mirror")
        val WORKSPACE_SDCARD_ENABLED = booleanPreferencesKey("workspace_sdcard_enabled")
        val WORKSPACE_CHROOT_ENABLED = booleanPreferencesKey("workspace_chroot_enabled")
        val WORKSPACE_SHELL_BACKEND = stringPreferencesKey("workspace_shell_backend")
        val SHELL_DNS_MODE = stringPreferencesKey("shell_dns_mode")
        val SHELL_DNS_SERVERS = stringPreferencesKey("shell_dns_servers")
        // 工作区资源画像缓存（JSON：id -> {rootBytes, packageCount, kernel, at}）。
        // 大工作区全树遍历可达分钟级，跨进程持久化让详情页秒显上次结果、后台静默刷新。
        val WORKSPACE_STATS_CACHE = stringPreferencesKey("workspace_stats_cache")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")

        // Web 桥（全局配置，SSH 反向隧道到 ECS）
        val WEB_BRIDGE_ECS_HOST = stringPreferencesKey("web_bridge_ecs_host")
        val WEB_BRIDGE_ECS_USER = stringPreferencesKey("web_bridge_ecs_user")
        val WEB_BRIDGE_ECS_PORT = intPreferencesKey("web_bridge_ecs_port")
        val WEB_BRIDGE_REMOTE_PORT = intPreferencesKey("web_bridge_remote_port")
        val WEB_BRIDGE_LOCAL_PORT = intPreferencesKey("web_bridge_local_port")
        val WEB_BRIDGE_PRIVATE_KEY_PATH = stringPreferencesKey("web_bridge_private_key_path")
        val WEB_BRIDGE_PASSWORD = stringPreferencesKey("web_bridge_password")
        val WEB_BRIDGE_CREDENTIAL_REF = stringPreferencesKey("web_bridge_credential_ref")

        // AI logging
        val AI_LOG_LEVEL = stringPreferencesKey("ai_log_level")

        // 默认 SSH 目标系统类型
        val DEFAULT_SSH_PLATFORM = stringPreferencesKey("default_ssh_platform")

        // SSH 主机探针触发模式
        val SSH_HOST_PROBE = stringPreferencesKey("ssh_host_probe")

        // SSH 主机列表排序
        val SSH_HOST_SORT = stringPreferencesKey("ssh_host_sort")

        // ACP 子代理（开关默认关；主机名引用已保存 SSH 主机）
        val ACP_SUBAGENT_ENABLED = booleanPreferencesKey("acp_subagent_enabled")
        val ACP_SUBAGENT_HOST_NAME = stringPreferencesKey("acp_subagent_host_name")
        val ACP_SUBAGENT_COMMAND = stringPreferencesKey("acp_subagent_command")
        val ACP_SUBAGENT_CWD = stringPreferencesKey("acp_subagent_cwd")
        val ACP_SUBAGENT_MODEL = stringPreferencesKey("acp_subagent_model")
        val AGY_CHANNEL = stringPreferencesKey("agy_channel")
        val AGY_SANDBOX_ROOT = stringPreferencesKey("agy_sandbox_root")
        val AGY_DIRECT_HOST = stringPreferencesKey("agy_direct_host")
        val AGY_DIRECT_PORT = intPreferencesKey("agy_direct_port")
        val AGY_DIRECT_TOKEN_REF = stringPreferencesKey("agy_direct_token_ref")
        val AGY_MCP_MOUNT_ENABLED = booleanPreferencesKey("agy_mcp_mount_enabled")
        val AGY_AUTO_CONNECT = booleanPreferencesKey("agy_auto_connect")
        val AGY_TURBO_ENABLED = booleanPreferencesKey("agy_turbo_enabled")
        val AGY_TURBO_BY_CHANNEL = stringPreferencesKey("agy_turbo_by_channel")
        val AGY_DEFAULT_MODE = stringPreferencesKey("agy_default_mode")
        val AGY_DEFAULT_MODEL = stringPreferencesKey("agy_default_model")
        val AGY_DEFAULT_CWD = stringPreferencesKey("agy_default_cwd")
        val AGY_RECONNECT_MAX_ATTEMPTS = intPreferencesKey("agy_reconnect_max_attempts")
        val AGY_RECONNECT_BASE_DELAY_SECONDS = intPreferencesKey("agy_reconnect_base_delay_seconds")
        val AGY_USAGE_REFRESH_MINUTES = intPreferencesKey("agy_usage_refresh_minutes")

        // 终端快捷命令：全局默认套（JSON：List<TerminalQuickCommand>?，null = 未改过用预设）
        val TERMINAL_QUICK_COMMANDS_DEFAULT = stringPreferencesKey("terminal_quick_commands_default")

        // 终端快捷命令：连接专属套（JSON：Map<工作区 id, List<TerminalQuickCommand>>）
        val TERMINAL_QUICK_COMMANDS_BY_WORKSPACE = stringPreferencesKey("terminal_quick_commands_by_workspace")

        // 终端自定义键（JSON：List<TerminalCustomKey>，全局一套）
        val TERMINAL_CUSTOM_KEYS = stringPreferencesKey("terminal_custom_keys")

        // 提示词注入
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")
        val BACKUP_ENCRYPTION_ENABLED = booleanPreferencesKey("backup_encryption_enabled")
        val BACKUP_ENCRYPTION_PASSWORD_ENC = stringPreferencesKey("backup_encryption_password_enc")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")

        // 用量统计的自定义价格（JSON：UsagePricingSettings）
        val USAGE_PRICING = stringPreferencesKey("usage_pricing")

        internal suspend fun writeColdSettings(context: Context, settings: Settings, stagedFile: File) {
            require(!settings.init) { "Cannot stage uninitialized settings" }
            stagedFile.parentFile?.let { check(it.isDirectory || it.mkdirs()) }
            val coldScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
            try {
                val cold = PreferenceDataStoreFactory.create(scope = coldScope, produceFile = { stagedFile })
                persistSettingsTo(cold, settings)
            } finally {
                coldScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }

    }

    // 隔离状态由 SettingsQuarantineState 持有（放这里会让类超 detekt LargeClass 阈值）。
    private val quarantineState = SettingsQuarantineState(appContext)

    /** 本次启动里被隔离的损坏字段；为空表示没有。 */
    val quarantinedFields: StateFlow<List<QuarantinedField>> get() = quarantineState.quarantinedFields

    /** 隔离时写下的原始值快照；没有隔离过时为 null。 */
    val quarantineSnapshot: StateFlow<File?> get() = quarantineState.quarantineSnapshot

    /** 字段清掉后（见 [resetStoredField]），同步去掉它的隔离记录，横幅随即消失。 */
    fun clearQuarantinedField(keyName: String) = quarantineState.clearQuarantinedField(keyName)

    /** 阻断初始化、待人工确认清除的加密字段；为空表示没有。 */
    val blockedFields: StateFlow<List<QuarantinedField>> get() = quarantineState.blockedFields

    /** 字段清掉后同步去掉它的阻断记录。 */
    fun clearBlockedField(keyName: String) = quarantineState.clearBlockedField(keyName)

    // Do not turn a failed disk read into emptyPreferences(): that makes defaults look
    // authoritative and a subsequent edit can overwrite the user's real settings.
    val settingsFlowRaw = dataStore.data
        .retryWhen { cause, attempt ->
            val retry = cause is IOException && attempt < SETTINGS_READ_RETRIES
            if (retry) {
                AppLog.w(TAG, "Settings read failed; retry ${attempt + 1}/$SETTINGS_READ_RETRIES", cause)
                delay(150L shl attempt.toInt())
            }
            retry
        }
        .catch { cause ->
            AppLog.e(TAG, "Settings read failed permanently; refusing to use defaults", cause)
            throw cause
        }
        .map { preferences ->
            if (settingsFlow.value.init && memoryRevision.get() == 0L) {
                val preview = extractFastUiPreview(preferences, settingsFlow.value)
                if (preview != settingsFlow.value) {
                    settingsFlow.value = preview
                }
            }
            // 整份 Settings 的解码体：单个字段损坏即抛，由 quarantineState 隔离处理
            // （见 SettingsQuarantine）。保持为 lambda 而不是具名函数：
            // 具名函数超 detekt LongMethod 阈值（120 行），原始 inline 形态不触发。
            quarantineState.decodeOrQuarantine(preferences) { prefs ->
                Settings(
                    favoriteModels = decodePrefOrDefault(prefs[FAVORITE_MODELS], emptyList()),
                    chatModelId = parseUuidPrefOrNull(prefs[SELECT_MODEL])
                        ?: DEFAULT_AUTO_MODEL_ID,
                    fastModelId = parseUuidPrefOrNull(prefs[FAST_MODEL])
                        ?: DEFAULT_AUTO_MODEL_ID,
                    titleModelId = parseUuidPrefOrNull(prefs[TITLE_MODEL]),
                    translateModeId = parseUuidPrefOrNull(prefs[TRANSLATE_MODEL])
                        ?: DEFAULT_AUTO_MODEL_ID,
                    enableSuggestion = prefs[ENABLE_SUGGESTION] != false,
                    enableToolAutoApproval = prefs[ENABLE_TOOL_AUTO_APPROVAL] ?: false,
                    enableToolAutoApprovalForWebUi = prefs[ENABLE_TOOL_AUTO_APPROVAL_WEB_UI] ?: false,
                    autoGenerateTitle = prefs[AUTO_GENERATE_TITLE] != false,
                    responseStreamMaxRetries = prefs[RESPONSE_STREAM_MAX_RETRIES] ?: 5,
                    enableAutoRetry = prefs[ENABLE_AUTO_RETRY] != false,
                    suggestionModelId = parseUuidPrefOrNull(prefs[SUGGESTION_MODEL]),
                    imageGenerationModelId = parseUuidPrefOrNull(prefs[IMAGE_GENERATION_MODEL])
                        ?: DEFAULT_AUTO_MODEL_ID,
                    titlePrompt = prefs[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                    translatePrompt = prefs[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                    translateThinkingBudget = prefs[TRANSLATE_THINKING_BUDGET] ?: 0,
                    suggestionPrompt = prefs[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                    ocrModelId = parseUuidPrefOrNull(prefs[OCR_MODEL]) ?: DEFAULT_AUTO_MODEL_ID,
                    ocrLocalEnabled = prefs[OCR_LOCAL_ENABLED] ?: true,
                    ocrPrompt = prefs[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                    compressModelId = parseUuidPrefOrNull(prefs[COMPRESS_MODEL]) ?: DEFAULT_AUTO_MODEL_ID,
                    compressPrompt = prefs[COMPRESS_PROMPT] ?: DEFAULT_COMPRESS_PROMPT,
                    autoCompressEnabled = prefs[AUTO_COMPRESS_ENABLED] ?: false,
                    autoCompressThreshold = prefs[AUTO_COMPRESS_THRESHOLD] ?: 80,
                    autoCompressTokenLimit = prefs[AUTO_COMPRESS_TOKEN_LIMIT] ?: 0L,
                    autoCompressTokenBase = prefs[AUTO_COMPRESS_TOKEN_BASE] ?: 1_000L * 1000L,
                    autoCompressMode = prefs[AUTO_COMPRESS_MODE] ?: 0,
                    contextWindowSize = prefs[CONTEXT_WINDOW_SIZE] ?: 0L,
                    toolOutputEnabled = prefs[TOOL_OUTPUT_ENABLED] ?: true,
                    toolOutputMaxChars = prefs[TOOL_OUTPUT_MAX_CHARS] ?: 8 * 1000,
                    toolOutputCompactMaxChars = prefs[TOOL_OUTPUT_COMPACT_MAX_CHARS] ?: 2 * 1000,
                    assistantId = parseUuidPrefOrNull(prefs[SELECT_ASSISTANT])
                        ?: DEFAULT_ASSISTANT_ID,
                    assistantTags = decodePrefOrDefault(prefs[ASSISTANT_TAGS], emptyList()),
                    mediaGenerationProviders = decodeEncryptedPrefOrDefault(prefs[MEDIA_GENERATION_PROVIDERS], emptyList()),
                    providers = decodeProvidersFieldEncrypted(prefs[PROVIDERS]),
                    deletedBuiltInProviderIds = prefs[DELETED_BUILTIN_PROVIDER_IDS]
                        ?.let { raw ->
                            JsonInstant.decodeFromString<Set<String>>(raw).map { Uuid.parse(it) }.toSet()
                        } ?: emptySet(),
                    autoEnabledDefaultSkills = prefs[AUTO_ENABLED_DEFAULT_SKILLS]
                        ?.let { raw ->
                            JsonInstant.decodeFromString<Set<String>>(raw)
                        } ?: emptySet(),
                    deletedBundledSkills = prefs[DELETED_BUNDLED_SKILLS]?.let { raw ->
                        JsonInstant.decodeFromString<Set<String>>(raw)
                    } ?: emptySet(),
                    assistants = decodePrefOrDefault(prefs[ASSISTANTS], emptyList()),
                    dynamicColor = prefs[DYNAMIC_COLOR] != false,
                    themeId = prefs[THEME_ID] ?: PresetThemes[0].id,
                    customThemes = decodePrefOrDefault(prefs[CUSTOM_THEMES], emptyList()),
                    developerMode = prefs[DEVELOPER_MODE] == true,
                    displaySetting = decodeDisplaySetting(prefs[DISPLAY_SETTING], DisplaySetting()),
                    networkSetting = decodeEncryptedPrefOrDefault(prefs[NETWORK_SETTING], NetworkSetting()),
                    executionBackend = prefs[EXECUTION_BACKEND] ?: "local",
                    backendConnections = prefs[BACKEND_CONNECTIONS]?.let {
                        JsonInstant.decodeFromString<kotlin.collections.List<me.rerere.rikkahub.data.model.BackendConnection>>(it)
                    } ?: emptyList(),
                    // 显式类型实参：不能让 T 由 default 实参推。DEFAULT 一旦声明成具体子类
                    // （DuckDuckGoOptions），T 就窄化成 List<DuckDuckGoOptions>，多态判别键 `type`
                    // 被 ignoreUnknownKeys 吞掉 → 所有搜索服务静默解成 DuckDuckGo。
                    // SearchServiceOptions.DEFAULT 已修声明类型，这里再钉一次作双保险。
                    searchServices = decodeEncryptedPrefOrDefault<List<SearchServiceOptions>>(
                        prefs[SEARCH_SERVICES],
                        listOf(SearchServiceOptions.DEFAULT),
                    ).also {
                        logSearchServicesDecode(
                            prefs[SEARCH_SERVICES]?.let(::decryptPrefValue),
                            it,
                        )
                    }, // TEMP-DIAG(SearchTypeDiag)：验收后删掉这个 .also{} 片段
                    searchCommonOptions = decodePrefOrDefault(prefs[SEARCH_COMMON], SearchCommonOptions()),
                    searchServiceSelected = prefs[SEARCH_SELECTED] ?: 0,
                    mcpServers = decodeEncryptedPrefOrDefault(prefs[MCP_SERVERS], emptyList()),
                    subAgents = prefs[SUB_AGENTS]?.let { raw ->
                        JsonInstant.decodeFromString<List<SubAgentProfile>>(raw)
                    } ?: emptyList(),
                    subAgentDefaultWorkspaceId = prefs[SUB_AGENT_DEFAULT_WORKSPACE]?.let { raw ->
                        Uuid.parse(raw)
                    },
                    subAgentForegroundReceipt = prefs[SUB_AGENT_FOREGROUND_RECEIPT] ?: false,
                    webDavConfig = decodeEncryptedPrefOrDefault(prefs[WEBDAV_CONFIG], WebDavConfig()),
                    s3Config = decodeEncryptedPrefOrDefault(prefs[S3_CONFIG], S3Config()),
                    uploadS3Config = decodeEncryptedPrefOrDefault(prefs[UPLOAD_S3_CONFIG], S3Config()),
                    webDavConfigs = prefs[WEBDAV_CONFIGS]?.let { raw ->
                        JsonInstant.decodeFromString<List<WebDavConfig>>(decryptPrefValue(raw))
                    } ?: emptyList(),
                    activeWebDavConfigId = prefs[ACTIVE_WEBDAV_CONFIG_ID],
                    s3Configs = prefs[S3_CONFIGS]?.let { raw ->
                        JsonInstant.decodeFromString<List<S3Config>>(decryptPrefValue(raw))
                    } ?: emptyList(),
                    activeS3ConfigId = prefs[ACTIVE_S3_CONFIG_ID],
                    ttsProviders = decodeEncryptedPrefOrDefault(prefs[TTS_PROVIDERS], emptyList()),
                    selectedTTSProviderId = parseUuidPrefOrNull(prefs[SELECTED_TTS_PROVIDER])
                        ?: DEFAULT_SYSTEM_TTS_ID,
                    defaultTTSPlaybackSpeed = prefs[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f,
                    asrProviders = decodeEncryptedPrefOrDefault(prefs[ASR_PROVIDERS], emptyList()),
                    selectedASRProviderId = parseUuidPrefOrNull(prefs[SELECTED_ASR_PROVIDER]),
                    modeInjections = decodePrefOrDefault(prefs[MODE_INJECTIONS], emptyList()),
                    lorebooks = decodePrefOrDefault(prefs[LOREBOOKS], emptyList()),
                    quickMessages = decodePrefOrDefault(prefs[QUICK_MESSAGES], emptyList()),
                    webServerEnabled = prefs[WEB_SERVER_ENABLED] == true,
                    webServerPort = prefs[WEB_SERVER_PORT] ?: 8080,
                    localMcpServerEnabled = prefs[LOCAL_MCP_SERVER_ENABLED] == true,
                    aiAutomationModeEnabled = prefs[AI_AUTOMATION_MODE_ENABLED] == true,
                    localMcpProfiles = prefs[LOCAL_MCP_PROFILES]?.let {
                        JsonInstant.decodeFromString<List<LocalMcpProfile>>(it)
                    } ?: emptyList(),
                    activeLocalMcpProfileId = prefs[LOCAL_MCP_ACTIVE_PROFILE_ID],
                    webBridgeEcsHost = prefs[WEB_BRIDGE_ECS_HOST] ?: "",
                    webBridgeEcsUser = prefs[WEB_BRIDGE_ECS_USER] ?: "root",
                    webBridgeEcsPort = prefs[WEB_BRIDGE_ECS_PORT] ?: 22,
                    webBridgeRemotePort = prefs[WEB_BRIDGE_REMOTE_PORT] ?: 8080,
                    webBridgeLocalPort = prefs[WEB_BRIDGE_LOCAL_PORT] ?: 8080,
                    webBridgePrivateKeyPath = prefs[WEB_BRIDGE_PRIVATE_KEY_PATH] ?: "",
                    webBridgePassword = prefs[WEB_BRIDGE_PASSWORD]?.let(::decryptPrefValue) ?: "",
                    webBridgeCredentialRef = prefs[WEB_BRIDGE_CREDENTIAL_REF] ?: "",
                    webServerJwtEnabled = prefs[WEB_SERVER_JWT_ENABLED] == true,
                    webServerListenScope = prefs[WEB_SERVER_LISTEN_SCOPE] ?: "loopback",
                    webServerAllowedNetworks = prefs[WEB_SERVER_ALLOWED_NETWORKS] ?: "",
                    webServerAccessPassword = prefs[WEB_SERVER_ACCESS_PASSWORD]?.let(::decryptPrefValue) ?: "",
                    networkCidrPresets =
                        prefs[NETWORK_CIDR_PRESETS]?.let {
                            JsonInstant.decodeFromString<List<String>>(it)
                        } ?: emptyList(),
                    settingShortcutIds =
                        prefs[SETTING_SHORTCUT_IDS]
                            ?.split('\u0001')
                            ?.filter { it.isNotBlank() }
                            ?: emptyList(),
                    workspaceApkMirror = prefs[WORKSPACE_APK_MIRROR] ?: "",
                    workspaceAptMirror = prefs[WORKSPACE_APT_MIRROR] ?: "",
                    workspacePipMirror = prefs[WORKSPACE_PIP_MIRROR] ?: "",
                    workspaceNpmMirror = prefs[WORKSPACE_NPM_MIRROR] ?: "",
                    workspaceSdcardEnabled = prefs[WORKSPACE_SDCARD_ENABLED] ?: false,
                    workspaceChrootEnabled =
                        WorkspaceShellBackend.fromPreference(
                            rawBackend = prefs[WORKSPACE_SHELL_BACKEND],
                            legacyChrootEnabled = prefs[WORKSPACE_CHROOT_ENABLED],
                        ) == WorkspaceShellBackend.ROOT_CHROOT,
                    workspaceShellBackend =
                        WorkspaceShellBackend.fromPreference(
                            rawBackend = prefs[WORKSPACE_SHELL_BACKEND],
                            legacyChrootEnabled = prefs[WORKSPACE_CHROOT_ENABLED],
                        ),
                    shellDnsMode = ShellDnsConfig.normalizeMode(prefs[SHELL_DNS_MODE]),
                    shellDnsServers =
                        prefs[SHELL_DNS_SERVERS]?.let { raw ->
                            runCatching { JsonInstant.decodeFromString<List<String>>(raw) }
                                .getOrElse { ShellDnsConfig.parseServers(raw) }
                                .let { list -> ShellDnsConfig.parseServers(list.joinToString("\n")) }
                        } ?: emptyList(),
                    workspaceStatsCache = prefs[WORKSPACE_STATS_CACHE] ?: "{}",
                    webServerLocalhostOnly = webServerLocalhostOnlyForScope(prefs[WEB_SERVER_LISTEN_SCOPE]),
                    aiLogLevel = AiLogLevel.fromPreference(prefs[AI_LOG_LEVEL]),
                    defaultSshPlatform = SshPlatform.fromPreference(prefs[DEFAULT_SSH_PLATFORM]),
                    sshHostProbe = SshHostProbeMode.fromPreference(prefs[SSH_HOST_PROBE]),
                    sshHostSort = SshHostSort.fromPreference(prefs[SSH_HOST_SORT]),
                    acpSubagentEnabled = prefs[ACP_SUBAGENT_ENABLED] ?: false,
                    acpSubagentHostName = prefs[ACP_SUBAGENT_HOST_NAME] ?: "",
                    acpSubagentCommand = prefs[ACP_SUBAGENT_COMMAND] ?: ACP_SUBAGENT_DEFAULT_COMMAND,
                    acpSubagentCwd = prefs[ACP_SUBAGENT_CWD] ?: "",
                    acpSubagentModel = prefs[ACP_SUBAGENT_MODEL] ?: "",
                    agyChannel = prefs[AGY_CHANNEL] ?: "ssh",
                    agySandboxRoot = prefs[AGY_SANDBOX_ROOT] ?: "",
                    agyDirectHost = prefs[AGY_DIRECT_HOST] ?: "",
                    agyDirectPort = prefs[AGY_DIRECT_PORT] ?: 8765,
                    agyDirectTokenRef = prefs[AGY_DIRECT_TOKEN_REF] ?: "",
                    agyMcpMountEnabled = prefs[AGY_MCP_MOUNT_ENABLED] ?: false,
                    agyAutoConnect = prefs[AGY_AUTO_CONNECT] ?: false,
                    agyTurboEnabled = prefs[AGY_TURBO_ENABLED] ?: false,
                    agyTurboByChannel = decodePrefOrDefault<Map<String, Boolean>>(
                        prefs[AGY_TURBO_BY_CHANNEL], emptyMap(),
                    ),
                    agyDefaultMode = prefs[AGY_DEFAULT_MODE] ?: "",
                    agyDefaultModel = prefs[AGY_DEFAULT_MODEL] ?: "",
                    agyDefaultCwd = prefs[AGY_DEFAULT_CWD] ?: "",
                    agyReconnectMaxAttempts = prefs[AGY_RECONNECT_MAX_ATTEMPTS] ?: 3,
                    agyReconnectBaseDelaySeconds = prefs[AGY_RECONNECT_BASE_DELAY_SECONDS] ?: 2,
                    agyUsageRefreshMinutes = prefs[AGY_USAGE_REFRESH_MINUTES] ?: 0,
                    terminalQuickCommandsDefault = decodePrefOrDefault<List<TerminalQuickCommand>?>(prefs[TERMINAL_QUICK_COMMANDS_DEFAULT], null),
                    terminalQuickCommandsByWorkspace = decodePrefOrDefault<Map<String, List<TerminalQuickCommand>>>(prefs[TERMINAL_QUICK_COMMANDS_BY_WORKSPACE], emptyMap()),
                    terminalCustomKeys = decodePrefOrDefault<List<TerminalCustomKey>>(prefs[TERMINAL_CUSTOM_KEYS], emptyList()),
                    backupReminderConfig = decodePrefOrDefault(prefs[BACKUP_REMINDER_CONFIG], BackupReminderConfig()),
                    backupEncryptionEnabled = prefs[BACKUP_ENCRYPTION_ENABLED] ?: false,
                    backupEncryptionPasswordEnc = prefs[BACKUP_ENCRYPTION_PASSWORD_ENC] ?: "",
                    launchCount = prefs[LAUNCH_COUNT] ?: 0,
                    usagePricing = decodePrefOrDefault(prefs[USAGE_PRICING], UsagePricingSettings()),
                )
            }
        }
        .map {
            val deletedDefaultIds = it.deletedBuiltInProviderIds
            val providers = mergeStoredProviders(it.providers, deletedDefaultIds)
            var assistants = it.assistants.ifEmpty { DEFAULT_ASSISTANTS }.toMutableList()
            DEFAULT_ASSISTANTS.forEach { defaultAssistant ->
                if (assistants.none { it.id == defaultAssistant.id }) {
                    assistants.add(defaultAssistant.copy())
                }
            }
            // Skills are never auto-enabled: Assistant.enabledSkills is authoritative. What the
            // user toggles on/off — or deletes — in Settings is exactly what the runtime sees.
            // No re-pinning of emptied sets, no additive seeding of bundled skills on upgrade.
            val ttsProviders = it.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }.toMutableList()
            DEFAULT_TTS_PROVIDERS.forEach { defaultTTSProvider ->
                if (ttsProviders.none { provider -> provider.id == defaultTTSProvider.id }) {
                    ttsProviders.add(defaultTTSProvider.copyProvider())
                }
            }
            it.copy(
                providers = providers,
                assistants = assistants,
                ttsProviders = ttsProviders,
            )
        }
        .map { settings ->
            // 去重并清理无效引用
            val validMcpServerIds = settings.mcpServers.map { it.id }.toSet()
            val validModeInjectionIds = settings.modeInjections.map { it.id }.toSet()
            val validLorebookIds = settings.lorebooks.map { it.id }.toSet()
            val validQuickMessageIds = settings.quickMessages.map { it.id }.toSet()
            val asrProviders = settings.asrProviders.distinctBy { it.id }
            settings.copy(
                providers = settings.providers.distinctBy { it.id }.map { provider ->
                    when (provider) {
                        is ProviderSetting.OpenAI -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Google -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Claude -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.DeepSeek -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.AICore -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.LiteRtLocal -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Codex -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Grok -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.ChatGPT -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.Backend -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.GeminiOAuth -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )

                        is ProviderSetting.LlamaCppLocal -> provider.copy(
                            models = provider.models.distinctBy { model -> model.id }
                        )
                    }
                },
                assistants = settings.assistants.distinctBy { it.id }.map { assistant ->
                    val resolvedName =
                        if (assistant.id == LEGACY_PROMPT_ASSISTANT_ID && assistant.name.isBlank()) {
                            "General Assistant"
                        } else {
                            assistant.name
                        }
                    assistant.copy(
                        name = resolvedName,
                        // 过滤掉不存在的 MCP 服务器 ID
                        mcpServers = assistant.mcpServers.filter { serverId ->
                            serverId in validMcpServerIds
                        }.toSet(),
                        // 过滤掉不存在的模式注入 ID
                        modeInjectionIds = assistant.modeInjectionIds.filter { id ->
                            id in validModeInjectionIds
                        }.toSet(),
                        // 过滤掉不存在的 Lorebook ID
                        lorebookIds = assistant.lorebookIds.filter { id ->
                            id in validLorebookIds
                        }.toSet(),
                        // 过滤掉不存在的快捷消息 ID
                        quickMessageIds = assistant.quickMessageIds.filter { id ->
                            id in validQuickMessageIds
                        }.toSet()
                    )
                },
                ttsProviders = settings.ttsProviders.distinctBy { it.id },
                asrProviders = asrProviders,
                selectedASRProviderId = settings.selectedASRProviderId
                    ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
                    ?: asrProviders.firstOrNull()?.id,
                favoriteModels = settings.favoriteModels.filter { uuid ->
                    settings.providers.flatMap { it.models }.any { it.id == uuid }
                },
                modeInjections = settings.modeInjections.distinctBy { it.id },
                lorebooks = settings.lorebooks.distinctBy { it.id },
                quickMessages = settings.quickMessages.distinctBy { it.id },
            )
        }
        .distinctUntilChanged()
        .onEach {
            if (hasCompletedInitialDecode) {
                get<PebbleEngine>().templateCache.invalidateAll()
            } else {
                hasCompletedInitialDecode = true
            }
        }
        // Preference decoding includes provider/model JSON and must not run on Main.
        .flowOn(Dispatchers.IO)



    private val transformLock = kotlinx.coroutines.sync.Mutex()
    private val memoryRevision = AtomicLong(0)
    private val initialization = CompletableDeferred<Unit>()

    // A disk emission queued before a write may be stale. Revision-check it after
    // taking the same mutex used by updates, so it cannot overwrite newer memory.
    val settingsFlow = MutableStateFlow(loadWarmUiSettings(appContext))

    init {
        me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes = settingsFlow.value.displaySetting.appIconPreset.artwork.statIconRes
        me.rerere.rikkahub.utils.AppIconManager.currentMipmapRes = settingsFlow.value.displaySetting.appIconPreset.artwork.mipmapRes
        scope.launch {
            try {
                restoreProvidersFromBackup(dataStore, appContext)
                settingsFlowRaw.distinctUntilChanged().collect { decoded ->
                    val observedRevision = memoryRevision.get()
                    transformLock.withLock {
                        if (settingsFlow.value.init || observedRevision == memoryRevision.get()) {
                            if (settingsFlow.value.init || settingsFlow.value != decoded) {
                                settingsFlow.value = decoded
                            }
                            saveWarmUiSettings(appContext, decoded)
                            me.rerere.rikkahub.data.network.AppDnsResolver.updateNetworkSetting(decoded.networkSetting)
                            me.rerere.rikkahub.utils.AppIconManager.reconcileOnStartup(context, decoded.displaySetting.appIconPreset)
                            runCatching { get<WorkspaceMountSwitch>().updateShellDns(decoded.shellDnsMode, decoded.shellDnsServers) }
                        }
                        if (!settingsFlow.value.init) initialization.complete(Unit)
                    }
                }
            } catch (cancelled: CancellationException) {
                initialization.completeExceptionally(cancelled)
                AppLog.e(TAG, "Settings initialization cancelled", cancelled)
                throw cancelled
            } catch (failure: Throwable) {
                initialization.completeExceptionally(failure)
                AppLog.e(TAG, "Settings initialization failed; stored values were not replaced", failure)
            }
        }.invokeOnCompletion { cause ->
            if (!initialization.isCompleted) {
                initialization.completeExceptionally(cause ?: IllegalStateException("Settings collector stopped before initialization"))
            }
        }
    }

    /** Wait for the first valid disk decode; propagates permanent read/decode failures. */
    suspend fun awaitInitialized() = initialization.await()

    /**
     * 等待设置首次可用，但**绝不无限挂起**：初始化永久失败（密钥/解码错误）或超时都返回 null，
     * 由调用方给出可见反馈。用于“等不到设置就会静默失效”的 UI/服务路径。
     */
    suspend fun awaitReady(timeoutMs: Long = SETTINGS_READY_TIMEOUT_MS): Settings? =
        withTimeoutOrNull(timeoutMs) {
            try {
                awaitInitialized()
                settingsFlow.value.takeIf { !it.init }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                AppLog.w(TAG, "Settings unavailable for consumer", failure)
                null
            }
        }

    /** Explicit whole-settings replacement for backup/import restore flows only. */
    suspend fun replaceSettings(settings: Settings) {
        initialization.await()
        transformLock.withLock { persistSettings(settings, forceFullWrite = true) }
    }

    private val oversizedFields = OversizedStoredFields(
        dataStore,
        transformLock,
        settingsFlowRaw,
        { settings -> persistSettings(settings) },
        initialization,
    )

    /** 单个已存设置字段（键名，字符数），供安全模式列出超大字段。 */
    /** 解析失败后被隔离的单个已存字段（用默认值代替，原始值见恢复快照）。 */

    data class LargeStoredField(val keyName: String, val charCount: Int)

    /** 订阅盘上超大字符串字段（默认 ≥ 1_000_000 字符），从大到小排序。实现见 OversizedStoredFields。 */
    fun largeStoredFieldsFlow(minChars: Int = 1_000_000) = oversizedFields.largeStoredFieldsFlow(minChars)

    /**
     * 清除单个已存字段并恢复缺省值。实现见 OversizedStoredFields。
     * 返回 true 表示清除时设置尚未初始化成功、需重启 App 才生效。
     */
    suspend fun resetStoredField(keyName: String): Boolean = oversizedFields.resetStoredField(keyName)

    @Suppress("LongMethod") // 逐字段平铺落盘，拆分会把同一份键清单割裂成多段（与仓内既有写法口径一致）
    private suspend fun persistSettings(
        settings: Settings,
        forceFullWrite: Boolean = false,
        rethrowKeystoreUnavailable: Boolean = false,
    ) {
        if (settings.init) error("Cannot persist dummy Settings")
        val previous = settingsFlow.value
        // 内存基线仍是 warm seed（磁盘从未成功解码）时绝不能落盘：此时的 Settings
        // 全是默认值，全量写回会把用户真实设置覆盖掉。调用方都应先 await 初始化，
        // 走到这里说明已有别的环节出错，大声失败比静默毁数据好。
        if (previous.init) error("Refusing to persist settings over an uninitialized (warm-seed) baseline")
        memoryRevision.incrementAndGet()
        settingsFlow.value = settings
        saveWarmUiSettings(appContext, settings)
        me.rerere.rikkahub.data.network.AppDnsResolver.updateNetworkSetting(settings.networkSetting)
        runCatching { get<WorkspaceMountSwitch>().updateShellDns(settings.shellDnsMode, settings.shellDnsServers) }
        try {
            val diffBase = if (forceFullWrite) null else previous.takeIf { !it.init }
            persistSettingsTo(dataStore, settings, diffBase)
            if (settings.providers.size != previous.providers.size) {
                AppLog.i(TAG, "persist ok: providers ${previous.providers.size} -> ${settings.providers.size}")
            }
        } catch (keystoreFailure: KeystoreWriteUnavailableException) {
            // 失败必记：写盘失败是低频事件，但用户看到的是“改了没生效”，没日志无从定位
            AppLog.w(
                TAG,
                "persist aborted(keystore unavailable): providers ${previous.providers.size} <- ${settings.providers.size}",
            )
            rollbackTo(previous)
            // 密钥不可用：整次保存已作废且内存已回滚（改动 visibly 不生效），UI 保存不再上抛；
            // 失败日志已在加密守卫处记下，用户可在密钥恢复后重试。
            // 后台调用方（updateOrThrow）需要知道没写进去，据此判失败、保留待重试的数据。
            if (rethrowKeystoreUnavailable) throw keystoreFailure
        } catch (failure: Throwable) {
            AppLog.e(
                TAG,
                "persist failed: providers ${previous.providers.size} <- ${settings.providers.size}",
                failure,
            )
            rollbackTo(previous)
            throw failure
        }
        // Providers are the only setting whose loss strands the user without any
        // configured model endpoint, so keep an encrypted copy in a separate file.
        // Only when the list actually changed: unrelated settings writes must not
        // re-encrypt and rewrite the snapshot. Best-effort: a failed snapshot
        // must never fail the settings save itself.
        maybeWriteProvidersBackup(appContext, previous.providers, settings.providers)
    }

    /** 把内存设置与暖启动快照回滚到 [previous]，供保存失败路径共用。 */
    private fun rollbackTo(previous: Settings) {
        settingsFlow.value = previous
        saveWarmUiSettings(appContext, previous)
        me.rerere.rikkahub.data.network.AppDnsResolver.updateNetworkSetting(previous.networkSetting)
        runCatching { get<WorkspaceMountSwitch>().updateShellDns(previous.shellDnsMode, previous.shellDnsServers) }
        memoryRevision.incrementAndGet()
    }

    // ---------- 会话累计用量（与压缩解耦，见 LifetimeUsage 注释） ----------

    @Volatile
    private var cachedLifetimeUsageRaw: String? = null

    @Volatile
    private var cachedLifetimeUsageMap: Map<String, LifetimeUsage> = emptyMap()

    private fun decodeConvLifetimeUsageMap(raw: String?): Map<String, LifetimeUsage> {
        if (raw.isNullOrBlank()) return emptyMap()
        if (raw == cachedLifetimeUsageRaw) return cachedLifetimeUsageMap
        val decoded =
            runCatching { JsonInstant.decodeFromString<Map<String, LifetimeUsage>>(raw) }
                .getOrDefault(emptyMap())
        cachedLifetimeUsageRaw = raw
        cachedLifetimeUsageMap = decoded
        return decoded
    }

    /** 订阅某会话的累计用量（仅当 CONV_LIFETIME_USAGE 键变化时在后台解码，避免流式生成每帧重复反序列化）。 */
    fun convLifetimeUsageFlow(conversationId: String): kotlinx.coroutines.flow.Flow<LifetimeUsage?> =
        dataStore.data
            .map { it[CONV_LIFETIME_USAGE] }
            .distinctUntilChanged()
            .map { raw -> decodeConvLifetimeUsageMap(raw)[conversationId] }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /** 读取某会话的累计用量；无记录返回 null，调用方回退到「当前聚合」显示。 */
    suspend fun getConvLifetimeUsage(conversationId: String): LifetimeUsage? =
        runCatching {
            val raw = dataStore.data.first()[CONV_LIFETIME_USAGE] ?: return null
            decodeConvLifetimeUsageMap(raw)[conversationId]
        }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    /**
     * 累加**一次请求**的用量（事件驱动：每次 API 请求各计一次，口径同平台账单）。
     *
     * 调用点在每次请求收到 usage 时（见 `GenerationChunk.UsageIncurred` 及其消费处）—— 不走
     * 「事后扫消息」，因为一轮里的多步工具调用共用同一条消息、usage 被覆盖写入，那样会少算数倍。
     */
    suspend fun accumulateConvUsage(conversationId: String, usage: TokenUsage) {
        val prompt = usage.promptTokens.coerceAtLeast(0)
        val snapshot =
            MessageUsageSnapshot(
                input = prompt.toLong(),
                cached = usage.cachedTokens.coerceIn(0, prompt).toLong(),
                output = usage.completionTokens.coerceAtLeast(0).toLong(),
                cost = (usage.cost ?: 0.0).coerceAtLeast(0.0),
            )
        dataStore.edit { preferences ->
            val current =
                preferences[CONV_LIFETIME_USAGE]?.let {
                    runCatching { JsonInstant.decodeFromString<Map<String, LifetimeUsage>>(it) }.getOrNull()
                } ?: emptyMap()
            val prev = current[conversationId] ?: LifetimeUsage()
            val next = accumulateLifetimeUsage(prev, snapshot)
            val updated = LinkedHashMap(current).apply {
                remove(conversationId)
                put(conversationId, next)
            }
            val trimmed =
                if (updated.size <= LIFETIME_KEEP) {
                    updated
                } else {
                    LinkedHashMap(updated.entries.toList().takeLast(LIFETIME_KEEP).associate { it.key to it.value })
                }
            preferences[CONV_LIFETIME_USAGE] = JsonInstant.encodeToString<Map<String, LifetimeUsage>>(trimmed)
        }
    }

    /**
     * 确保某会话的累计用量至少不低于 [baseline]（用于 `/compact` 压缩删减历史节点前，
     * 将存量消息的累计值固化到持久化账本中，避免历史/导入会话压缩后累计归零或变小）。
     */
    suspend fun ensureConvLifetimeBaseline(conversationId: String, baseline: LifetimeUsage) {
        if (baseline.inputTokens <= 0L && baseline.outputTokens <= 0L && baseline.turns <= 0) return
        dataStore.edit { preferences ->
            val current =
                preferences[CONV_LIFETIME_USAGE]?.let {
                    runCatching { JsonInstant.decodeFromString<Map<String, LifetimeUsage>>(it) }.getOrNull()
                } ?: emptyMap()
            val prev = current[conversationId] ?: LifetimeUsage()
            val mergedInput = maxOf(prev.inputTokens, baseline.inputTokens)
            val merged =
                LifetimeUsage(
                    inputTokens = mergedInput,
                    cachedTokens = maxOf(prev.cachedTokens, baseline.cachedTokens).coerceAtMost(mergedInput),
                    outputTokens = maxOf(prev.outputTokens, baseline.outputTokens),
                    turns = maxOf(prev.turns, baseline.turns),
                    costUsd = maxOf(prev.costUsd, baseline.costUsd),
                )
            if (merged == prev && conversationId in current) return@edit
            val updated = LinkedHashMap(current).apply {
                remove(conversationId)
                put(conversationId, merged)
            }
            val trimmed =
                if (updated.size <= LIFETIME_KEEP) {
                    updated
                } else {
                    LinkedHashMap(updated.entries.toList().takeLast(LIFETIME_KEEP).associate { it.key to it.value })
                }
            preferences[CONV_LIFETIME_USAGE] = JsonInstant.encodeToString<Map<String, LifetimeUsage>>(trimmed)
        }
    }

    /** 写入某会话的累计用量；只保留最近 [LIFETIME_KEEP] 个会话，避免无界增长。 */
    suspend fun setConvLifetimeUsage(conversationId: String, usage: LifetimeUsage) {
        dataStore.edit { preferences ->
            val current =
                preferences[CONV_LIFETIME_USAGE]?.let {
                    runCatching { JsonInstant.decodeFromString<Map<String, LifetimeUsage>>(it) }.getOrNull()
                } ?: emptyMap()
            val updated = LinkedHashMap(current).apply {
                remove(conversationId)
                put(conversationId, usage)
            }
            val trimmed =
                if (updated.size <= LIFETIME_KEEP) {
                    updated
                } else {
                    LinkedHashMap(updated.entries.toList().takeLast(LIFETIME_KEEP).associate { it.key to it.value })
                }
            preferences[CONV_LIFETIME_USAGE] = JsonInstant.encodeToString<Map<String, LifetimeUsage>>(trimmed)
        }
    }

    /** Serialises rapid-fire transform-based updates so concurrent callers don't race
     *  each other. Without this lock, two `update {fn}` calls dispatched in quick
     *  succession both snapshot `settingsFlow.value` BEFORE either has written, then
     *  each writes its own delta off the same stale base — last writer wins, the
     *  earlier change is silently dropped. The most-visible repro: rapid-fire taps on
     *  per-assistant tool toggles where every other tap appeared to revert. */
    suspend fun update(fn: (Settings) -> Settings) {
        initialization.await()
        transformLock.withLock {
            val after = fn(settingsFlow.value)
            // 写盘一旦开始就不能被调用方取消：内存已改、盘未写时只能回滚，
            // 用户刚做的修改会被静默吞掉（保存后立刻返回上一页即此场景：
            // 页面 ViewModel 销毁 → viewModelScope 取消 → dataStore.edit 抛 JobCancellationException）。
            withContext(NonCancellable) { persistSettings(after) }
        }
    }

    /**
     * 与 [update] 相同，但 Keystore 不可用导致整次保存作废时上抛 [KeystoreWriteUnavailableException]
     * （内存已回滚）。供后台写入（迁移暂存写回、凭证改名等）判失败用；UI 保存继续用 [update]。
     */
    suspend fun updateOrThrow(fn: (Settings) -> Settings) {
        initialization.await()
        transformLock.withLock {
            val after = fn(settingsFlow.value)
            withContext(NonCancellable) { persistSettings(after, rethrowKeystoreUnavailable = true) }
        }
    }

    suspend fun updateAssistant(assistantId: Uuid) {
        update { current -> current.copy(assistantId = assistantId) }
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(chatModelId = modelId)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        modeInjectionIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid> = emptySet(),
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            modeInjectionIds = modeInjectionIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}
