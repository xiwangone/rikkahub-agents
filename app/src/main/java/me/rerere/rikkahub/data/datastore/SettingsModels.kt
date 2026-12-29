package me.rerere.rikkahub.data.datastore

import me.rerere.workspace.ShellDnsConfig
import me.rerere.workspace.WorkspaceShellBackend

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.data.ai.mcp.LocalMcpProfile
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_COMPRESS_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkahub.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.InjectionPosition
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.TerminalCustomKey
import me.rerere.rikkahub.data.model.TerminalQuickCommand
import me.rerere.rikkahub.data.network.NetworkRoutingSettings
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.utils.AppIconPreset
import me.rerere.rikkahub.utils.ProviderIconOverrides
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.koin.core.component.get
import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_OCR_PROMPT

/**
 * Built-in ACP sub-agent launch command used when the user has not stored a
 * custom one. The value equal to this default is not persisted (see the
 * settings codec), so a future default change reaches installs that never
 * customized the command instead of being frozen at first save.
 */
const val ACP_SUBAGENT_DEFAULT_COMMAND = "agy acp"

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val dynamicColor: Boolean = true,
    val themeId: String = PresetThemes[0].id,
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    /** 执行后端（P4 连接中枢 MVP）：local（默认本机）/ backend / ecs 等——AI 执行通道 */
    val executionBackend: String = "local",
    /** 后端连接列表（已通用化）：可保存/切换/删除——backend/SSH/自定义统一 */
    val backendConnections: List<me.rerere.rikkahub.data.model.BackendConnection> = emptyList(),
    val fastModelId: Uuid = Uuid.random(),    val titleModelId: Uuid? = null,
    val imageGenerationModelId: Uuid = Uuid.random(),
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    val enableSuggestion: Boolean = true,
    /** 工具调用预审开关：开启后需确认的调用先经快速模型预审，明确放行才直接执行（默认关） */
    val enableToolAutoApproval: Boolean = false,
    /** Web 界面登录会话的预审开关：与总开关同时开启才预审 Web 界面发起的调用（默认关） */
    val enableToolAutoApprovalForWebUi: Boolean = false,
    /** Automatically create a title when a conversation completes. */
    val autoGenerateTitle: Boolean = true,
    /** 流式响应失败重试次数上限（0-10，默认 5） */
    val responseStreamMaxRetries: Int = 5,
    /** 流式响应失败自动重试总开关（默认开） */
    val enableAutoRetry: Boolean = true,
    val suggestionModelId: Uuid? = null,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    /** 本地 OCR 开关：优先使用设备端 ML Kit 识别，失败时回退 AI OCR（默认开） */
    val ocrLocalEnabled: Boolean = true,
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    val compressModelId: Uuid = Uuid.random(),
    val compressPrompt: String = DEFAULT_COMPRESS_PROMPT,
    /** 自动压缩开关：长对话接近 context 上限时自动触发压缩（默认关） */
    val autoCompressEnabled: Boolean = false,
    /** 自动压缩触发阈值：当前对话估算 token 占模型 context 的百分比 */
    val autoCompressThreshold: Int = 80,
    /** 对话累计 token 上限：会话累计输入 token 达到该值即自动压缩（0 = 不启用） */
    val autoCompressTokenLimit: Long = 0L,
    /** 自动压缩基准 token 数：百分比模式下模型 context 基准（0 = 沿用默认 512K 估算） */
    val autoCompressTokenBase: Long = 1_000L * 1000L,
    /** 自动压缩模式：0 = 百分比模式（基准×阈值），1 = token 消耗模式（累计上限） */
    val autoCompressMode: Int = 0,
    /**
     * 手动填写的上下文窗口大小（token）。0 = 未填写，此时使用模型上报的窗口；
     * 仅影响占用比例的展示，与自动压缩阈值互不影响。
     */
    val contextWindowSize: Long = 0L,
    /** 工具输出限制开关：启用后对工具输出进行截断（默认关） */
    val toolOutputEnabled: Boolean = true,

    /** 工具输出落盘阈值（字符数）：超过后截断落盘 + 返回预览，范围 4K-20K */
    val toolOutputMaxChars: Int = 8 * 1000,

    /**
     * 紧凑阈值（字符数）：**仅**命中助手 [Assistant.toolOutputCompactTools] 的工具使用，
     * 其余工具仍走 [toolOutputMaxChars] 兜底。用于把 diagnostics / 网页抓取这类
     * “大嘴”工具的输出收紧，同时不动其他工具。
     */
    val toolOutputCompactMaxChars: Int = 2 * 1000,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    /**
     * 提供商图标覆盖表：按提供商名索引，助手运行时通过 update_provider_icon 维护。
     *
     * 值是图标来源，格式见 [ProviderIconOverrides]：`asset:<assets/icons/ 下的文件名>` 或
     * `file:<files/provider-icons/ 下的相对路径>`。键缺失或值无法解析时不报错，
     * 渲染回退到品牌匹配 / 首字母兜底；改名后旧键失效，需重新指定。
     */
    val providerIconOverrides: Map<String, String> = emptyMap(),
    val mediaGenerationProviders: List<MediaGenerationProviderSetting> = emptyList(),
    /**
     * IDs of built-in providers the user explicitly removed via long-press. The re-seed
     * pass on settings load skips these so deletions stick across app restarts. Without
     * this gate, deleting a default provider would just re-add it on next read.
     */
    val deletedBuiltInProviderIds: Set<Uuid> = emptySet(),
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    /**
     * Legacy: names of bundled skills previously auto-seeded into the default assistants'
     * enabledSkills. Kept only so existing user data still round-trips through read/write;
     * skills are no longer ever auto-enabled (see the load pass above), so this set has no
     * runtime effect and new installs store an empty set.
     */
    val autoEnabledDefaultSkills: Set<String> = emptySet(),
    /**
     * 用户显式删除的内置技能名（由 SkillManager.deleteSkill 记录）。
     *
     * 删除会连同技能目录内的哨兵文件一起清掉，仅凭磁盘状态无法区分「从未安装」与
     * 「装过又被删」，会导致重启后又被种回来。该记录存放于技能目录之外，
     * 重新安装时清除；非内置技能不会被记录。
     */
    val deletedBundledSkills: Set<String> = emptySet(),
    val assistantTags: List<Tag> = emptyList(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    /**
     * 命名子代理配置：subagent_dispatch 按名分发，默认空列表。
     */
    val subAgents: List<SubAgentProfile> = emptyList(),
    /**
     * 子代理默认工作区：子代理未显式指定工作区时用哪个（null = 跟随父助手）。
     * 与 "工具调用自动批准" 搭配使用：把子代理放进独立工作区可避免与主对话同区写互踩。
     */
    val subAgentDefaultWorkspaceId: Uuid? = null,
    /**
     * 前台派发的子代理完成后，是否也把结果作为一条消息投进父会话。
     *
     * 默认关：前台结果本已作为**工具返回值**交给父助手，再投一条会重复。打开则保留一条
     * 会话记录（便于回溯）。后台派发**始终**回执，不受此项影响。
     */
    val subAgentForegroundReceipt: Boolean = false,
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    /** Upload destination for generated media; distinct from backup-provider S3 settings. */
    val uploadS3Config: S3Config = S3Config(),
    /** 多 WebDAV 配置（可保存/切换/删除）。空时回退用 [webDavConfig] 单配置（旧数据兼容）。 */
    val webDavConfigs: List<WebDavConfig> = emptyList(),
    /** 当前生效的 WebDAV 配置 id（空 = 用 [webDavConfig] / 列表首个） */
    val activeWebDavConfigId: String? = null,
    /** 多 S3 配置（可保存/切换/删除）。空时回退用 [s3Config] 单配置（旧数据兼容）。 */
    val s3Configs: List<S3Config> = emptyList(),
    /** 当前生效的 S3 配置 id（空 = 用 [s3Config] / 列表首个） */
    val activeS3ConfigId: String? = null,
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    val modeInjections: List<PromptInjection.ModeInjection> = DEFAULT_MODE_INJECTIONS,
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = 8080,
    /** 本地 MCP Server（供 Backend serve 挂载设备工具）开关 */
    val localMcpServerEnabled: Boolean = false,
    val aiAutomationModeEnabled: Boolean = false,
    /** 本地 MCP Server 可配置的多 profile（默认空；用户自填 + 勾选工具） */
    val localMcpProfiles: List<LocalMcpProfile> = emptyList(),
    /** 当前生效的本地 MCP profile id */
    val activeLocalMcpProfileId: String? = null,
    /** Web 桥全局配置：SSH 反向隧道到 ECS（手机 web 服务映射到远端端口） */
    val webBridgeEcsHost: String = "",
    val webBridgeEcsUser: String = "root",
    val webBridgeEcsPort: Int = 22,
    val webBridgeRemotePort: Int = 8080,
    val webBridgeLocalPort: Int = 8080,
    val webBridgePrivateKeyPath: String = "",
    val webBridgePassword: String = "",
    /** Web 桥 SSH 认证：Vault 凭证引用（私钥或密码条目名，优先于明文密码/私钥路径） */
    val webBridgeCredentialRef: String = "",
    val webServerJwtEnabled: Boolean = false,
    /** Web 服务监听范围：loopback（仅本机，默认）/ lan（局域网与内网）/ any（所有接口） */
    val webServerListenScope: String = "loopback",
    /** 允许访问的网段白名单（CIDR，逗号分隔；空 = 不限制）。仅非 loopback 时生效 */
    val webServerAllowedNetworks: String = "",
    val webServerAccessPassword: String = "",
    /**
     * 全局「网段预设」：Web 服务器 / 调试接口 / 本地 MCP 等所有需要填 CIDR 的入口共用一套，
     * 免去每处重复手输。空 = 尚未保存任何预设。
     */
    val networkCidrPresets: List<String> = emptyList(),
    /** 设置页快捷区：用户自选的有序入口 id 列表（id 见 SettingCatalog）。 */
    val settingShortcutIds: List<String> = emptyList(),
    /** 沙箱包管理器镜像（空 = 默认源）：apk / apt / pip / npm。 */
    val workspaceApkMirror: String = "",
    val workspaceAptMirror: String = "",
    val workspacePipMirror: String = "",
    val workspaceNpmMirror: String = "",
    /** 手机存储挂载到沙箱 /sdcard（可选挂载，默认关；写操作仍走审批白名单）。 */
    val workspaceSdcardEnabled: Boolean = false,
    /** chroot 后端开关（实验性，root 设备，默认关）：开 → shell 经 chroot-run 执行。 */
    val workspaceChrootEnabled: Boolean = false,
    /** 本地工作区 Shell 后端（三态：PROOT / ROOT_CHROOT / DISABLED；默认 PROOT）。 */
    val workspaceShellBackend: WorkspaceShellBackend = WorkspaceShellBackend.PROOT,
    /** Shell 容器专用 DNS 模式：auto（默认，跟随系统网络/公共 DNS 兜底）| custom（手动指定容器内 /etc/resolv.conf）。 */
    val shellDnsMode: String = ShellDnsConfig.MODE_AUTO,
    /** Shell 容器自定义 DNS 服务器列表（纯 IPv4/IPv6 地址，与 App HTTP DoH/DoT 独立）。 */
    val shellDnsServers: List<String> = emptyList(),
    /** 工作区资源画像缓存（JSON 字符串：id -> {rootBytes, packageCount, kernel, at}）。 */
    val workspaceStatsCache: String = "{}",
    /**
     * 监听范围的镜像字段：以 [webServerListenScope] 为准（默认 loopback），
     * 读取时由 scope 派生，见 [webServerLocalhostOnlyForScope]。
     */
    val webServerLocalhostOnly: Boolean = true,
    val aiLogLevel: AiLogLevel = AiLogLevel.INFO,
    /** 默认 SSH 目标系统类型（新建主机未指定时使用；AUTO = 自动探测） */
    val defaultSshPlatform: SshPlatform = SshPlatform.AUTO,
    /** SSH 主机探针触发模式（默认仅手动：只走显式入口；自动才会在进工作区时补一次） */
    val sshHostProbe: SshHostProbeMode = SshHostProbeMode.MANUAL_ONLY,
    /** SSH 主机列表排序（默认最近连接在先） */
    val sshHostSort: SshHostSort = SshHostSort.RECENT,
    /**
     * ACP 子代理总开关（默认关）：开且配置完整时才注入 acp_subagent 工具。
     * 连接复用已保存 SSH 主机（[acpSubagentHostName] 是主机名），不另存连接配置。
     */
    val acpSubagentEnabled: Boolean = false,
    /** ACP 子代理默认已保存 SSH 主机名（空 = 未选连接，不可开启）。 */
    val acpSubagentHostName: String = "",
    /**
     * ACP 子代理远端启动命令（空 = 未配置，不可开启）。等于
     * [ACP_SUBAGENT_DEFAULT_COMMAND] 时不落盘，读取时以缺省补齐，
     * 避免缺省值在首次保存时被冻结、后续缺省变更到不了存量安装。
     */
    val acpSubagentCommand: String = ACP_SUBAGENT_DEFAULT_COMMAND,
    /** ACP 子代理默认远端工作目录（空 = 远端登录目录）。 */
    val acpSubagentCwd: String = "",
    /** ACP 子代理默认模型 id（空 = 远端代理默认模型）。 */
    val acpSubagentModel: String = "",
    /** agy client channel: "ssh" (saved host), "sandbox" (local workspace) or "direct" (LAN bridge). */
    val agyChannel: String = "ssh",
    /** Local workspace root used by the sandbox channel (empty = first local workspace). */
    val agySandboxRoot: String = "",
    /** LAN bridge host for the direct channel. Plaintext is private-network only. */
    val agyDirectHost: String = "",
    /** LAN bridge port for the direct channel. */
    val agyDirectPort: Int = 8765,
    /** Vault credential name holding the LAN bridge token (never the token itself). */
    val agyDirectTokenRef: String = "",
    /** Offer memory search and the credential catalogue to the agent over MCP. Default off. */
    val agyMcpMountEnabled: Boolean = false,
    val agyAutoConnect: Boolean = false,
    /** Turbo: start the agent with --dangerously-skip-permissions. Default off; applies on reconnect. */
    val agyTurboEnabled: Boolean = false,
    /**
     * Per-channel Turbo overrides, keyed by channel identity (see
     * agyChannelKey). A channel with no entry falls back to the legacy
     * global [agyTurboEnabled], so existing installs keep their setting
     * as the initial value for every channel.
     */
    val agyTurboByChannel: Map<String, Boolean> = emptyMap(),
    /** Default session mode id for new external-agent sessions (empty = agent default). */
    val agyDefaultMode: String = "",
    /** Default model id for new external-agent sessions (empty = fall back to [acpSubagentModel]). */
    val agyDefaultModel: String = "",
    /** Default working directory preset (empty = fall back to [acpSubagentCwd], then remote home). */
    val agyDefaultCwd: String = "",
    /** Auto-reconnect attempts after a dropped channel (0 = manual only). Default keeps prior behaviour. */
    val agyReconnectMaxAttempts: Int = 3,
    /** Base auto-reconnect delay in seconds; later attempts scale from it. Default keeps prior behaviour. */
    val agyReconnectBaseDelaySeconds: Int = 2,
    /** Quota auto-refresh interval in minutes on the client page (0 = off). */
    val agyUsageRefreshMinutes: Int = 0,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    /** 备份包整包口令加密总开关（WebDAV/S3/本地全通道生效；默认关=明文兼容旧包）。 */
    val backupEncryptionEnabled: Boolean = false,
    /** 记住的备份加密口令（AndroidKeyStore AES-GCM 密文，非明文）。空 = 未设置/未记住。 */
    val backupEncryptionPasswordEnc: String = "",
    val launchCount: Int = 0,
    /** 用量统计的自定义价格（模型单价 / 峰谷价 / 提供商额度与用量 / 货币与积分）。 */
    val usagePricing: UsagePricingSettings = UsagePricingSettings(),
    /**
     * 终端快捷命令的全局默认套：null = 从未改过，用系统预设（按平台取 POSIX/Windows）；
     * 非 null（含空表）即按设定走。改全局默认不影响已有专属套的连接。
     */
    val terminalQuickCommandsDefault: List<TerminalQuickCommand>? = null,
    /**
     * 终端快捷命令的连接专属套（工作区 id -> 命令表）：键在即自定义过（含空表），
     * 键不在回落到全局默认。工作区删掉时由仓库层同步清掉对应键，不留孤儿数据。
     */
    val terminalQuickCommandsByWorkspace: Map<String, List<TerminalQuickCommand>> = emptyMap(),
    /**
     * 终端自定义键（全局一套，所有终端通用，不按连接）：
     * 空 = 没自定义过，键栏不显示自定义区；与快捷命令分开存，互不影响。
     */
    val terminalCustomKeys: List<TerminalCustomKey> = emptyList(),
) {
    /**
     * 当前生效的 WebDAV 配置：
     * 优先 activeWebDavConfigId 命中；id 为空时列表非空取首个，否则回退旧单配置 [webDavConfig]。
     *
     * id 指向已删配置时**不再**静默取列表首个——那会把备份发到另一台服务器上；
     * 此时退回旧单配置槽（与最后一次生效配置保持同步），未配置则返回空配置，
     * 调用方按“未配置”报错，而不是换目标备份。
     */
    fun activeWebDavConfig(): WebDavConfig {
        val id = activeWebDavConfigId
        if (!id.isNullOrBlank()) {
            webDavConfigs.firstOrNull { it.id == id }?.let { return it.withLegacyExpanded() }
            return webDavConfig.withLegacyExpanded()
        }
        return (webDavConfigs.firstOrNull() ?: webDavConfig).withLegacyExpanded()
    }

    /**
     * 删除一个 WebDAV 配置（保留至少一个）。
     *
     * @return 删除后的 Settings；删除后将无配置剩余时返回 null；id 不存在时返回原值。
     * 删除当前生效配置时，生效配置顺延为剩余列表首个（与旧单配置槽保持同步）。
     */
    fun withoutWebDavConfig(cfgId: String): Settings? {
        if (webDavConfigs.isEmpty()) {
            // 旧单配置模式：唯一配置在旧单配置槽里，删它会归零 → 拒绝；id 对不上则不做任何改动。
            if (webDavConfig.id == cfgId) return null
            return this
        }
        val remaining = webDavConfigs.filterNot { it.id == cfgId }
        if (remaining.size == webDavConfigs.size) return this
        if (remaining.isEmpty()) return null
        val newActive = remaining.first()
        return copy(
            webDavConfigs = remaining,
            activeWebDavConfigId = newActive.id,
            webDavConfig = newActive,
        )
    }

    /**
     * 当前生效的 S3 配置（同 [activeWebDavConfig] 逻辑：id 悬空时退回旧单配置，
     * 不静默换到列表首个配置）。
     */
    fun activeS3Config(): S3Config {
        val id = activeS3ConfigId
        if (!id.isNullOrBlank()) {
            s3Configs.firstOrNull { it.id == id }?.let { return it.withLegacyExpanded() }
            return s3Config.withLegacyExpanded()
        }
        return (s3Configs.firstOrNull() ?: s3Config).withLegacyExpanded()
    }

    /**
     * 删除一个 S3 配置（保留至少一个）。
     *
     * @return 删除后的 Settings；删除后将无配置剩余时返回 null；id 不存在时返回原值。
     * 删除当前生效配置时，生效配置顺延为剩余列表首个（与旧单配置槽保持同步）。
     */
    fun withoutS3Config(cfgId: String): Settings? {
        if (s3Configs.isEmpty()) {
            // 旧单配置模式：唯一配置在旧单配置槽里，删它会归零 → 拒绝；id 对不上则不做任何改动。
            if (s3Config.id == cfgId) return null
            return this
        }
        val remaining = s3Configs.filterNot { it.id == cfgId }
        if (remaining.size == s3Configs.size) return this
        if (remaining.isEmpty()) return null
        val newActive = remaining.first()
        return copy(
            s3Configs = remaining,
            activeS3ConfigId = newActive.id,
            s3Config = newActive,
        )
    }

    companion object {
        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
enum class AiLogLevel(val preferenceName: String) {
    @SerialName("off")
    OFF("off"),
    @SerialName("info")
    INFO("info"),
    @SerialName("debug")
    DEBUG("debug");

    companion object {
        fun fromPreference(value: String?): AiLogLevel = entries.firstOrNull { it.preferenceName == value } ?: INFO
    }
}

/**
 * SSH 主机探针触发模式（设置项 `ssh_host_probe`，默认仅手动）：
 * - AUTO：首次连接可自动探（进工作区自动补一次，走独立协程 + 自有会话 + 预算，不占调用方超时）；
 * - MANUAL_ONLY：只走显式入口（测试连接、工作区页按钮）；
 * - OFF：永不探测。
 */
@Serializable
enum class SshHostProbeMode(val preferenceName: String) {
    AUTO("AUTO"),
    MANUAL_ONLY("MANUAL_ONLY"),
    OFF("OFF");

    companion object {
        fun fromPreference(value: String?): SshHostProbeMode =
            entries.firstOrNull { it.preferenceName == value } ?: MANUAL_ONLY
    }
}

/** SSH 主机列表排序：RECENT（最近连接在先，默认）/ NAME（按显示标题）/ CREATED（按创建时间，新的在先）。 */
@Serializable
enum class SshHostSort(val preferenceName: String) {
    RECENT("RECENT"),
    NAME("NAME"),
    CREATED("CREATED");

    companion object {
        fun fromPreference(value: String?): SshHostSort =
            entries.firstOrNull { it.preferenceName == value } ?: RECENT
    }
}

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    @SerialName("custom")
    CUSTOM,
}

// 发送消息后聊天列表怎么滚
@Serializable
enum class ChatScrollMode {
    // 用户消息停在顶部，回复在下方展开
    @SerialName("pin_message")
    PIN_MESSAGE,

    // 滚到底部并跟随回复输出
    @SerialName("follow_reply")
    FOLLOW_REPLY,
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val hostAddressOverrides: List<HostAddressOverride> = emptyList(),
    // ── 内嵌隧道（per-app，不接管系统 VPN / DNS）──────────────────────────
    /** 隧道总开关（用户手动控制）。落盘后用于下次启动时自动接回；不改进程保活。 */
    val tailscaleEnabled: Boolean = false,
    /** 控制面 URL（自填，不写死；如自建 Headscale 或默认 Tailscale）。 */
    val tailscaleControlUrl: String = "",
    /** 认证密钥（preauth key，tskey-auth-...）。 */
    val tailscaleAuthKey: String = "",
    /** 隧道上报的主机名（tailscale 设备列表里显示的"主机名"），旧默认见下方常量。 */
    val tailscaleHostname: String = DEFAULT_TUNNEL_HOSTNAME,
    /** 接受对端广播的子网路由（Prefs.RouteAll）。默认关，避免把对端 LAN 拉进 tailnet。 */
    val tailscaleAcceptRoutes: Boolean = false,
    /** 出口节点（peer 的 tailnet IP）；空串 = 不走出口节点。重启后仍生效。 */
    val tailscaleExitNode: String = "",
    /** 发布给安全内网的网段（逗号分隔 CIDR，如 192.168.1.0/24）；需在控制台为该终端启用路由。 */
    val tailscaleAdvertiseRoutes: String = "",
    /** 临时节点：进程消失后由控制面自动移除（首次注册才生效）。 */
    val tailscaleEphemeral: Boolean = false,
    /**
     * 向官方日志服务上报隧道客户端日志（含系统版本/主机名）。默认关：
     * 关时启动前设 TS_NO_LOGS_NO_SUPPORT=true，隧道只与配置的控制面通信；
     * 开启后不设该变量，日志按官方客户端默认行为上报。下次启动隧道时生效。
     */
    val tailscaleLogUploadEnabled: Boolean = false,
    /** 把本机端口暴露到 tailnet，格式 "tailnetPort:localPort"；空串 = 不开。 */
    val tailscaleServe: String = "",
    // ── 应用内独立 DNS（绕过系统 DNS 劫持，支持 DoH / DoT / 自定义直连 DNS）──
    /** 解析模式：system / doh / dot / custom。 */
    val dnsMode: String = DNS_MODE_SYSTEM,
    /** DoH 端点 URL（RFC 8484 application/dns-message）。 */
    val dohUrl: String = DEFAULT_DOH_URL,
    /** DoT 主机（支持 host 或 host:port，默认 853）。 */
    val dotHost: String = DEFAULT_DOT_HOST,
    /** 自定义直连 DNS 服务器与 DoH/DoT 引导 IP（逗号或空格分隔）。 */
    val customDnsServers: String = DEFAULT_BOOTSTRAP_SERVERS,
    /** 独立 DNS 全部失败时是否允许回退到系统 DNS。 */
    val dnsFallbackToSystem: Boolean = true,
    /** 是否同时解析 IPv6 (AAAA) 记录。 */
    val dnsEnableIpv6: Boolean = false,
    /** 「测试连接」用的域名（用户可自定义并保存；默认用 IANA 保留域名，全球可解析且带 AAAA）。 */
    val dnsTestDomain: String = DEFAULT_DNS_TEST_DOMAIN,
    // ── 网络路由（默认路由 + 按范围/按提供商 + 一键恢复直连；见 NetworkRouting.kt）──
    /** 路由设置；新装默认 defaultRoute=SYSTEM 跟随系统设置，存量已保存值不变（见 NetworkRoutingSettings）。 */
    val routing: NetworkRoutingSettings = NetworkRoutingSettings(),
    /**
     * 允许 web_fetch 经代理代解析主机名。默认关：代理侧解析结果无法做
     * 私网地址校验，开启后主机名可能被代理解析到内网地址。
     */
    val allowProxyResolvedFetchHosts: Boolean = false,
    /**
     * 允许 https 重定向降级到 http。默认关：开启后降级跳按明文审批
     * 策略处理，请求内容可能以明文发送。
     */
    val allowHttpsDowngradeRedirects: Boolean = false,
    /**
     * 允许把 198.18.0.0/15 字面量作为抓取目标。默认关：该网段通常是
     * TUN fake-ip 映射，字面量目标可能指向代理映射的内网服务。
     */
    val allowBenchmarkingLiteralTargets: Boolean = false,
    /**
     * Allow model-driven browser navigation to private, loopback and
     * link-local targets. Default off: when on, the assistant can open
     * services on this device and the local network in the browser.
     * Manual address-bar navigation is not affected either way.
     */
    val allowBrowserPrivateTargets: Boolean = false,
    /**
     * 允许 mTLS / OAuth2 / 签名 cloud-ak / 多值凭证把主值以 {{value}} 写进 HTTP 请求正文或
     * extra_headers 模板。默认关：这些凭证的主值只按其专用注入姿势使用（客户端证书、令牌、
     * 签名、字段包），不进通用模板渲染；开启后仍需调用方显式写 {{value}} 才生效，
     * 命名字段（{{access_key_id}} 等）不受影响。
     */
    val allowDedicatedMainValueInTemplates: Boolean = false,
) {
    companion object {
        const val DNS_MODE_SYSTEM = "system"
        const val DNS_MODE_DOH = "doh"
        const val DNS_MODE_DOT = "dot"
        const val DNS_MODE_CUSTOM = "custom"

        const val DEFAULT_DOH_URL = "https://dns.alidns.com/dns-query"
        const val DEFAULT_DOT_HOST = "dns.alidns.com"
        const val DEFAULT_BOOTSTRAP_SERVERS = "223.5.5.5, 119.29.29.29, 1.1.1.1, 8.8.8.8"
        /** RFC 2606 保留域名：永久存在、全球可解析、有 IPv4+IPv6，不含商业/地域色彩。 */
        const val DEFAULT_DNS_TEST_DOMAIN = "example.com"
        /** 隧道主机名默认值。 */
        const val DEFAULT_TUNNEL_HOSTNAME = "yao"
        /**
         * 控制面 URL 默认值：留空时 tsnet 回落到官方控制面，与官方默认值
         * `ipn.DefaultControlURL` 一致。只用于展示（让空值显示实际生效的地址），
         * 不写入配置，建连时仍传空串、由底层回落。
         */
        const val DEFAULT_TUNNEL_CONTROL_URL = "https://controlplane.tailscale.com"
        /** 历史默认值：旧版本写过，读取时按未设置处理，避免升级后沿用旧名。 */
        private const val LEGACY_TUNNEL_HOSTNAME = "rikkahub"
    }

    /** 生效主机名：空白或历史默认值都按当前默认处理，其余保留用户自定义。 */
    val effectiveTunnelHostname: String
        get() = tailscaleHostname.trim()
            .takeIf { it.isNotEmpty() && it != LEGACY_TUNNEL_HOSTNAME }
            ?: DEFAULT_TUNNEL_HOSTNAME
}

/**
 * Pins [host] to a fixed [address] at the DNS layer, so requests for that host skip the
 * system resolver. [address] must be an IP literal; a hostname is ignored.
 *
 * [enabled] lets an entry be switched off without losing its value — useful when a pinned
 * address turns out to be unreachable and you want to fall back to the system resolver for a
 * while, or when comparing two addresses.
 */
@Serializable
data class HostAddressOverride(
    val host: String = "",
    val address: String = "",
    val enabled: Boolean = true,
)

/** 终端可选的本地字体条目；文件在 filesDir 的 fonts 目录下。 */
@Serializable
data class TerminalFontEntry(
    val id: String = "",
    val displayName: String = "",
    val relativePath: String = "",
)

/** 思考链的展示样式：卡片包裹时间线，或无容器文本平铺。 */
@Serializable
enum class ChainOfThoughtStyle {
    /** 卡片包裹，步骤之间用时间线串起来 */
    @SerialName("card")
    CARD,

    /** 无容器，步骤以图标 + 文字平铺在消息流里 */
    @SerialName("text")
    TEXT,
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val appIconPreset: AppIconPreset = AppIconPreset.YAO_DIAMOND,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val chainOfThoughtStyle: ChainOfThoughtStyle = ChainOfThoughtStyle.CARD,
    val showUpdates: Boolean = true,
    /** Keep the conversation drawer ordered by its original creation time instead of recent activity. */
    val sortConversationsByCreatedAt: Boolean = false,
    /** Persisted reminder pause deadline (epoch millis); zero means not paused. */
    val showUpdatesUntilEpochMillis: Long = 0L,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    /** 终端字号（sp），10–24，默认 14。 */
    val terminalTextSize: Int = 14,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    val enableFloatingChatWindow: Boolean = false,
    /**
     * 工具面裁剪（冷档空 schema 拦截 + 温档描述收敛）。
     *
     * 它影响的是「注入给模型的工具描述与参数表」这一视图层，故归入显示设置；
     * 与 `ToolSurfacePolicy.TRIM_ENABLED`（编译期总开关）取**与**关系，任一关闭即完全不裁剪。
     *
     * ⚠ **默认关闭**：关闭时 = 治理前的行为（所有工具都带完整描述与参数表）。
     * 之所以默认关：这是「按需 schema」这类会影响所有用户默认行为的能力，属可选项 ——
     * 需要的人（例如重度工具调用的助手）再打开，避免替所有人改变默认。
     */
    val toolSurfaceTrimming: Boolean = false,

    /**
     * 工具调用统计（次数/耗时/解锁/注入集哈希）。
     *
     * **默认关**：这些数据只服务于“按真实使用调优工具面”，普通用户既不需要、
     * 也不应为埋点买单；需要时在设置里打开即可（诊断的 usage / tool_scope 依赖它）。
     */
    val toolStatsEnabled: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = true,
    /** 输入框功能按钮行（Zap/LockKey/ASR 等）默认折叠；用户展开过则记住，下次启动保持 */
    val featureBarCollapsed: Boolean = true,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    val pasteLongTextAsFile: Boolean = false,
    /** 回到应用时若剪贴板是链接/长文本/图片，给一条可点粘贴提示；默认关。 */
    val clipboardHintEnabled: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    /**
     * 附件**内联**上限（解析后正文的字符数）。
     *
     * 不超过该值时照旧把整篇正文内联进提示词（`<UploadFile>` 代码块，零行为变化）；
     * 超过时改为只发引用（name + path + 首尾摘要），由模型按 path 用工作区文件工具自取全文。
     *
     * 默认 8000 字符：仓内压缩块预算为 6000 token/块、长粘贴阈值 1000 字符，
     * 8000 字符按 3 字符/token 折约 2.7K token，属「内联不心疼」区间；且仅在会话确实拥有
     * 工作区文件读取工具时才走引用式（否则仍整篇内联，见 `DocumentAsPromptTransformer`），
     * 默认值本身即是保守上限。
     */
    val attachmentInlineThreshold: Int = 8000,
    val sendOnEnter: Boolean = false,
    val chatScrollMode: ChatScrollMode = ChatScrollMode.FOLLOW_REPLY,
    val enableLatexRendering: Boolean = true,
    val enableQuoteHighlight: Boolean = false,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    /** 终端自有字体列表（与聊天字体互不影响）；空 = 用内置 JetBrains Mono */
    val terminalFonts: List<TerminalFontEntry> = emptyList(),
    val activeTerminalFontId: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    val chatInputButtons: ChatInputButtons = ChatInputButtons(),
    /** 渲染性能：自动（按设备能力）/ 流畅优先 / 完整优先；完整优先等价于关闭全部合并与节流 */
    val renderPerformance: RenderPerformance = RenderPerformance.AUTO,
)

@Serializable
enum class RenderPerformance {
    @SerialName("auto")
    AUTO,

    @SerialName("smooth")
    SMOOTH,

    @SerialName("full")
    FULL,
}

@Serializable
enum class InputButtonType {
    @SerialName("model_selector") MODEL_SELECTOR,
    @SerialName("search_picker") SEARCH_PICKER,
    @SerialName("reasoning_button") REASONING_BUTTON,
    @SerialName("mcp_picker") MCP_PICKER,
    @SerialName("local_tools_picker") LOCAL_TOOLS_PICKER,
    @SerialName("translate_picker") TRANSLATE_PICKER,
}

@Serializable
data class InputButtonItem(
    val type: InputButtonType = InputButtonType.MODEL_SELECTOR,
    val enabled: Boolean = true
)

@Serializable
data class ChatInputButtons(
    val buttons: List<InputButtonItem> = listOf(
        InputButtonItem(InputButtonType.MODEL_SELECTOR, true),
        InputButtonItem(InputButtonType.SEARCH_PICKER, true),
        InputButtonItem(InputButtonType.REASONING_BUTTON, true),
        InputButtonItem(InputButtonType.MCP_PICKER, true),
        InputButtonItem(InputButtonType.LOCAL_TOOLS_PICKER, true),
        InputButtonItem(InputButtonType.TRANSLATE_PICKER, true),
    )
)

@Serializable
data class WebDavConfig(
    val id: String = "",
    val name: String = "",
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkahub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.SETTINGS,
        BackupItem.AVATARS,
        BackupItem.MEDIA_CREATION,
    ),
) {
    val displayName: String
        // 未命名时返回空串，由调用方用字符串资源兜底显示；数据层不再写死中文。
        get() = name.ifBlank { if (url.isBlank()) "" else url.removePrefix("https://").removePrefix("http://").substringBefore('/') }

    /**
     * 展开旧聚合项 FILES 为细分项（SKILLS+CHAT_FILES+FONTS_IMAGES+AVATARS+MEDIA_CREATION）。
     * 旧版配置勾 FILES = 全选文件大头；细分项成熟后 UI 不再展示 FILES，
     * 但存量配置可能仍含 FILES，执行前展开避免漏带或误导。
     *
     * **保留 FILES 本身**：它同时是"旧配置"标记。[Settings.activeWebDavConfig] 等访问器
     * 会在返回前就展开，调用方拿到的 items 里若没有 FILES，兼容判断就永远失效——
     * 这正是 3.0.3 发布包里旧配置丢 settings.json 的根因。保留标记后，展开前后判断结果一致。
     */
    fun withLegacyExpanded(): WebDavConfig {
        if (BackupItem.FILES !in items) return this
        val expanded =
            buildList {
                items.forEach {
                    add(it)
                    if (it == BackupItem.FILES) {
                        add(BackupItem.SKILLS)
                        add(BackupItem.CHAT_FILES)
                        add(BackupItem.FONTS_IMAGES)
                        add(BackupItem.AVATARS)
                        add(BackupItem.MEDIA_CREATION)
                    }
                }
            }.distinct()
        return copy(items = expanded)
    }

    /**
     * 旧配置兼容判断：未命中任何新拆分项（只含 DATABASE/FILES 等旧枚举）时，历史行为是
     * 备份/恢复默认带上 settings.json。
     *
     * 因为 [withLegacyExpanded] 保留 FILES 标记，**展开前后调用结果一致**；
     * 但执行层仍建议在入口先判一次，避免未来某处再次"展开即抹除标记"。
     */
    fun includesSettingsByLegacyCompat(): Boolean =
        items.contains(BackupItem.SETTINGS) ||
            items.contains(BackupItem.FILES) ||
            items.none { it in LEGACY_COMPAT_NEW_ITEM_KINDS }

    @Serializable
    enum class BackupItem {
        /** 聊天/记忆/设置数据库（rikka_hub.db，含 vault 密文、SSH 主机、调度任务） */
        DATABASE,
        /** 设置与偏好（settings.json：助手/模型/外观/备份通道等；apiKey 明文随包） */
        SETTINGS,
        /** 头像图片（files/avatars/，与聊天图分离，体积小） */
        AVATARS,
        /** 工作区文档与状态目录（排除 tmp/.git/大件） */
        WORKSPACE_DOCS,
        /** 已装技能（files/skills/，递归） */
        SKILLS,
        /** 聊天图片/附件（files/upload/，体积大头，可选） */
        CHAT_FILES,
        /** 自定义字体与贴图（files/fonts/ files/images/） */
        FONTS_IMAGES,
        /** 工具输出缓存（files/tool_outputs/） */
        TOOL_OUTPUTS,
        /** 媒体创作文件（files/media_creation/：媒体工具生成的图片/音频/视频） */
        MEDIA_CREATION,
        /** 兼容旧配置的聚合项：等价于旧 FILES 的默认勾选集合（SKILLS+CHAT_FILES+FONTS_IMAGES+AVATARS） */
        FILES,

        // ── 按域逻辑备份（数据库/设置的细分粒度）──
        // 这些项不打包原始 sqlite / settings.json，而是把域内容转成**明文 JSON** 放进包的
        // migration/ 段，再由口令加密整包；恢复时用本机 Keystore 重新加密写回。
        // 因此它们天然跨设备可用（区别于 DATABASE 里的本机密文）。
        /** 提供商与模型配置（来自 settings.json 的 providers，含 apiKey） */
        PROVIDERS,
        /** 凭证库条目（导出时逐条解密；恢复时用本机 Keystore 重新加密） */
        VAULT_CREDENTIALS,
        /** SSH 主机（导出时解密 password/privateKey；恢复时重新加密） */
        SSH_HOSTS,
        /** 定时任务（scheduled_jobs 表，仅配置与游标，不含运行记录） */
        SCHEDULED_JOBS,
        /** 工具授权（always-allow / 全局 auto-approve / 明文放行主机 / 外部自动化受信包） */
        TOOL_APPROVALS,
        /** 独立配置（Telegram / 浏览器 / Termux / 通知监听 / 技能商店与密钥 / 语言 / 自动任务等） */
        APP_CONFIG,
        /** 配套键盘设置（经键盘接口导出 JSON；键盘未装/版本旧时明示跳过，不拖垮整包） */
        KEYBOARD_SETTINGS,
    }

    companion object {
        /** 新拆分的枚举项（旧配置不含），用于 settings.json 的旧配置兼容判断 */
        private val LEGACY_COMPAT_NEW_ITEM_KINDS = setOf(
            BackupItem.SETTINGS,
            BackupItem.AVATARS,
            BackupItem.WORKSPACE_DOCS,
            BackupItem.SKILLS,
            BackupItem.CHAT_FILES,
            BackupItem.FONTS_IMAGES,
            BackupItem.TOOL_OUTPUTS,
            BackupItem.PROVIDERS,
            BackupItem.VAULT_CREDENTIALS,
            BackupItem.SSH_HOSTS,
            BackupItem.SCHEDULED_JOBS,
            BackupItem.TOOL_APPROVALS,
            BackupItem.APP_CONFIG,
            BackupItem.KEYBOARD_SETTINGS,
        )
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)

/**
 * 监听范围是否仅本机：默认 loopback（仅本机），只有显式 lan / any 才放开。
 * 实际绑定与权限判断都以此为准，避免镜像布尔字段缺键时读出相反默认值。
 */
fun webServerLocalhostOnlyForScope(scope: String?): Boolean =
    !scope.equals("lan", ignoreCase = true) && !scope.equals("any", ignoreCase = true)

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

fun Settings.findModelById(uuid: Uuid?, fallback: Uuid? = null): Model? {
    if (uuid == null && fallback == null) return null
    return uuid?.let { this.providers.findModelById(it) }
        ?: fallback?.let { this.providers.findModelById(it) }
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

/**
 * 该会话实际生效的助手 —— 与生成链路同口径：会话绑定的助手优先，取不到才回退当前助手。
 */
fun Settings.resolveAssistantFor(assistantId: Uuid?): Assistant {
    return assistantId?.let { getAssistantById(it) } ?: getCurrentAssistant()
}

/**
 * 会话内 UI（标题、发送前置校验、输入区能力门）统一采用的模型解析口径 —— 与生成链路同序：
 * 会话指定（仅当助手允许会话级模型）→ 助手指定 → 全局默认；助手按会话绑定解析。
 * 缺了会话一级就会“标题显示 A、实际用 B”，故这里做成单一来源。
 */
fun Settings.findChatModelFor(
    conversationChatModelId: Uuid?,
    conversationAssistantId: Uuid? = null,
): Model? {
    val assistant = resolveAssistantFor(conversationAssistantId)
    val id = conversationChatModelId?.takeIf { assistant.allowPerConversationModel }
        ?: assistant.chatModelId ?: chatModelId
    return findModelById(id)
}

fun Settings.getCurrentAssistant(): Assistant {
    return this.assistants.find { it.id == assistantId } ?: this.assistants.first()
}

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.findAssistantById(id: Uuid): Assistant? {
    return this.assistants.firstOrNull { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return ttsProviders.find { it.id == selectedTTSProviderId } ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null) {
        return providerOverwrite.copyProvider(models = emptyList())
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
internal val LEGACY_PROMPT_ASSISTANT_ID = Uuid.parse("3d47790c-c415-4b90-9388-751128adb0a0")

internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
        systemPrompt = "",
        // The agent-core skill bundle (SOUL/HEARTBEAT/TOOLS) ships with the app and is what
        // teaches every model "you are running on Yao, here are the tools, here is how
        // to avoid loops". Auto-enabling it on default assistants means new users get an
        // agent-aware model out of the box without having to discover the skill toggle.
        enabledSkills = setOf("agent-core"),
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
internal val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
)

internal val DEFAULT_ASSISTANTS_IDS = DEFAULT_ASSISTANTS.map { it.id }

val DEFAULT_MODE_INJECTIONS = listOf(
    PromptInjection.ModeInjection(
        id = Uuid.parse("b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74"),
        content = LEARNING_MODE_PROMPT,
        position = InjectionPosition.AFTER_SYSTEM_PROMPT,
        name = "Learning Mode"
    )
)


/** Whether update reminders are currently visible; expired pauses are treated as resumed. */
fun DisplaySetting.shouldShowUpdateReminders(nowEpochMillis: Long = System.currentTimeMillis()): Boolean =
    showUpdates && showUpdatesUntilEpochMillis <= nowEpochMillis
