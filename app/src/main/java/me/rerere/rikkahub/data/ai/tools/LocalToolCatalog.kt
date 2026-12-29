package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.R

/**
 * 本地工具的能力分类，用于分组展示与按类别批量勾选。
 */
enum class LocalToolCategory(val id: String) {
    DEVICE_INFO("device_info"),
    DEVICE_CONTROL("device_control"),
    MEDIA("media"),
    FILES("files"),
    PERSONAL("personal"),
    REMOTE("remote"),
    VAULT("vault"),
    AUTOMATION("automation"),
    WEB_AI("web_ai"),
}

/**
 * 运行时能力依赖：能力不可用时，该选项下的工具不会注入 schema
 * （模型看不到，也就不会去尝试必然失败的调用）。
 */
enum class ToolCapability { NONE, SHIZUKU, ACCESSIBILITY, TERMUX }

/**
 * 本地工具目录：分类归属与全量列表。
 *
 * 新增工具时在此登记（分类决定其在配置界面中的分组与批量勾选行为）。
 * 未登记的工具不会出现在列表中，便于及时发现遗漏。
 */
object LocalToolCatalog {

    private val byCategory: Map<LocalToolCategory, List<LocalToolOption>> =
        mapOf(
            LocalToolCategory.DEVICE_INFO to
                listOf(
                    LocalToolOption.DeviceInfo,
                    LocalToolOption.Diagnostics,
                    LocalToolOption.ProviderIcon,
                    LocalToolOption.AppIcon,
                ),
            LocalToolCategory.DEVICE_CONTROL to
                listOf(
                    LocalToolOption.Torch,
                    LocalToolOption.Vibrate,
                    LocalToolOption.Brightness,
                    LocalToolOption.Volume,
                    LocalToolOption.Toast,
                    LocalToolOption.Clipboard,
                    LocalToolOption.Nfc,
                    LocalToolOption.Wallpaper,
                    LocalToolOption.KeyboardControl,
                    LocalToolOption.AppLauncher,
                    LocalToolOption.SystemIntents,
                    LocalToolOption.ScreenAutomation,
                    LocalToolOption.PhoneUse,
                    LocalToolOption.Notification,
                    LocalToolOption.NotificationListener,
                ),
            LocalToolCategory.MEDIA to
                listOf(
                    LocalToolOption.MediaPlayer,
                    LocalToolOption.MediaScanner,
                    LocalToolOption.Tts,
                    LocalToolOption.MicRecorder,
                    LocalToolOption.SpeechToText,
                    LocalToolOption.CameraPhoto,
                    LocalToolOption.Download,
                    LocalToolOption.WriteTextFile,
                ),
            LocalToolCategory.FILES to
                listOf(
                    LocalToolOption.Files,
                    LocalToolOption.ExternalStorage,
                    LocalToolOption.Archive,
                    LocalToolOption.AppBackup,
                ),
            LocalToolCategory.PERSONAL to
                listOf(
                    LocalToolOption.Location,
                    LocalToolOption.Contacts,
                    LocalToolOption.CallLog,
                    LocalToolOption.SmsInbox,
                    LocalToolOption.SmsSend,
                    LocalToolOption.ScreenTime,
                    LocalToolOption.Share,
                ),
            LocalToolCategory.REMOTE to
                listOf(
                    LocalToolOption.Ssh,
                    LocalToolOption.Shizuku,
                    LocalToolOption.Termux,
                    LocalToolOption.McpControl,
                ),
            LocalToolCategory.VAULT to
                listOf(
                    LocalToolOption.VaultTools,
                    LocalToolOption.VaultExportEnv,
                    LocalToolOption.Keystore,
                    LocalToolOption.Fingerprint,
                ),
            LocalToolCategory.AUTOMATION to
                listOf(
                    LocalToolOption.CronJobs,
                    LocalToolOption.ExternalAutomation,
                    LocalToolOption.Workflows,
                    LocalToolOption.SubAgents,
                    LocalToolOption.AcpSubagent,
                    LocalToolOption.Reliability,
                    LocalToolOption.CostGuards,
                    LocalToolOption.SkillImport,
                    LocalToolOption.JsSkills,
                    LocalToolOption.TelegramBot,
                    LocalToolOption.ComposeSteps,
                ),
            LocalToolCategory.WEB_AI to
                listOf(
                    LocalToolOption.Browser,
                    LocalToolOption.WebFetch,
                    LocalToolOption.ChartDisplay,
                    LocalToolOption.JavascriptEngine,
                    LocalToolOption.TimeInfo,
                    LocalToolOption.AskUser,
                    LocalToolOption.ModelTesting,
                ),
        )


    /**
     * 该选项的运行时能力依赖（未列出的默认 [ToolCapability.NONE]）。
     *
     * 只登记"服务/组件未启用时该族工具整体不可用"的情形；能力可用性由装配层探测。
     */
    fun capabilityOf(tool: LocalToolOption): ToolCapability =
        when (tool) {
            LocalToolOption.Shizuku -> ToolCapability.SHIZUKU
            LocalToolOption.ScreenAutomation,
            LocalToolOption.PhoneUse -> ToolCapability.ACCESSIBILITY
            LocalToolOption.Termux -> ToolCapability.TERMUX
            // SpeechToText 走 Android SpeechRecognizer，不依赖 Termux，不登记能力门。
            else -> ToolCapability.NONE
        }


    /**
     * 隐私采集类：UI 上单独标记（提醒用户这些会把设备上的个人数据交给模型），
     * 但**不额外增加开关**——开关一律逐工具粒度，不把常用能力割裂成多层授权。
     */
    val PRIVACY_COLLECTION: Set<LocalToolOption> =
        setOf(
            LocalToolOption.MicRecorder,
            LocalToolOption.CameraPhoto,
            LocalToolOption.SpeechToText,
            LocalToolOption.Location,
            LocalToolOption.Contacts,
            LocalToolOption.CallLog,
            LocalToolOption.SmsInbox,
            LocalToolOption.ScreenTime,
        )

    /** 全量列表（按分类顺序展开） */
    val all: List<LocalToolOption> = LocalToolCategory.entries.flatMap { byCategory[it].orEmpty() }

    /**
     * 可暴露给本地 MCP Server 的设备工具子集：覆盖设备操作、文件、媒体、通信与自动化基础。
     *
     * 有意排除需要交互界面/会话归属/高风险的组（ask_user、javascript_engine、
     * telegram_bot、cron_jobs、workflows、sub_agents、vault_tools、mcp_control、
     * shizuku、js_skills 等）——它们要么在无 UI 的 MCP 上下文无意义，要么与
     * 现有对话/后台会话冲突。新建 profile 默认勾选本子集；[me.rerere.rikkahub.data.ai.mcp.server.LocalMcpServerManager]
     * 启动时也会按本子集钳制 profile 里保存的工具。暴露面维持现状：新增工具默认不进本子集，
     * 设置页对暴露清单做风险标注（外部客户端可按审批设置调用）。
     */
    val mcpExposed: List<LocalToolOption> =
        listOf(
            LocalToolOption.TimeInfo,
            LocalToolOption.Clipboard,
            LocalToolOption.DeviceInfo,
            LocalToolOption.Toast,
            LocalToolOption.Notification,
            LocalToolOption.Share,
            LocalToolOption.Torch,
            LocalToolOption.Vibrate,
            LocalToolOption.Brightness,
            LocalToolOption.Volume,
            LocalToolOption.MediaPlayer,
            LocalToolOption.MediaScanner,
            LocalToolOption.Download,
            LocalToolOption.WriteTextFile,
            LocalToolOption.Location,
            LocalToolOption.Contacts,
            LocalToolOption.CallLog,
            LocalToolOption.SmsInbox,
            LocalToolOption.CameraPhoto,
            LocalToolOption.MicRecorder,
            LocalToolOption.SpeechToText,
            LocalToolOption.Fingerprint,
            LocalToolOption.Ssh,
            LocalToolOption.ScreenAutomation,
            LocalToolOption.NotificationListener,
            LocalToolOption.Files,
            LocalToolOption.WebFetch,
            LocalToolOption.Browser,
            LocalToolOption.ExternalStorage,
            LocalToolOption.Archive,
            LocalToolOption.Nfc,
            LocalToolOption.AppLauncher,
            LocalToolOption.SystemIntents,
            LocalToolOption.Termux,
            LocalToolOption.SmsSend,
            LocalToolOption.Wallpaper,
            LocalToolOption.Keystore,
            LocalToolOption.KeyboardControl,
        )

    /** 给定选项集合内的非空分组，供界面按类别渲染（不在集合内的工具不出现）。 */
    fun groups(options: List<LocalToolOption>): List<Pair<LocalToolCategory, List<LocalToolOption>>> =
        LocalToolCategory.entries.map { category ->
            category to byCategory[category].orEmpty().filter { it in options }
        }.filter { it.second.isNotEmpty() }

    /** 工具的展示名资源 id（界面显示功能名，而不是类名）。 */
    fun labelRes(tool: LocalToolOption): Int =
        when (tool) {
            LocalToolOption.JavascriptEngine -> R.string.mcp_tool_javascript_engine
            LocalToolOption.TimeInfo -> R.string.mcp_tool_time_info
            LocalToolOption.Clipboard -> R.string.mcp_tool_clipboard
            LocalToolOption.Tts -> R.string.mcp_tool_tts
            LocalToolOption.AskUser -> R.string.mcp_tool_ask_user
            LocalToolOption.DeviceInfo -> R.string.mcp_tool_device_info
            LocalToolOption.Toast -> R.string.mcp_tool_toast
            LocalToolOption.Notification -> R.string.mcp_tool_notification
            LocalToolOption.Share -> R.string.mcp_tool_share
            LocalToolOption.Torch -> R.string.mcp_tool_torch
            LocalToolOption.Vibrate -> R.string.mcp_tool_vibrate
            LocalToolOption.Brightness -> R.string.mcp_tool_brightness
            LocalToolOption.Volume -> R.string.mcp_tool_volume
            LocalToolOption.MediaPlayer -> R.string.mcp_tool_media_player
            LocalToolOption.MediaScanner -> R.string.mcp_tool_media_scanner
            LocalToolOption.Download -> R.string.mcp_tool_download
            LocalToolOption.WriteTextFile -> R.string.mcp_tool_write_text_file
            LocalToolOption.ComposeSteps -> R.string.mcp_tool_compose_steps
            LocalToolOption.Location -> R.string.mcp_tool_location
            LocalToolOption.Contacts -> R.string.mcp_tool_contacts
            LocalToolOption.CallLog -> R.string.mcp_tool_call_log
            LocalToolOption.SmsInbox -> R.string.mcp_tool_sms_inbox
            LocalToolOption.ScreenTime -> R.string.mcp_tool_screen_time
            LocalToolOption.CameraPhoto -> R.string.mcp_tool_camera_photo
            LocalToolOption.MicRecorder -> R.string.mcp_tool_mic_recorder
            LocalToolOption.SpeechToText -> R.string.mcp_tool_speech_to_text
            LocalToolOption.Fingerprint -> R.string.mcp_tool_fingerprint
            LocalToolOption.CronJobs -> R.string.mcp_tool_cron_jobs
            LocalToolOption.Ssh -> R.string.mcp_tool_ssh
            LocalToolOption.Shizuku -> R.string.mcp_tool_shizuku
            LocalToolOption.TelegramBot -> R.string.mcp_tool_telegram_bot
            LocalToolOption.ScreenAutomation -> R.string.mcp_tool_screen_automation
            LocalToolOption.PhoneUse -> R.string.mcp_tool_phone_use
            LocalToolOption.AppLauncher -> R.string.mcp_tool_app_launcher
            LocalToolOption.Termux -> R.string.mcp_tool_termux
            LocalToolOption.NotificationListener -> R.string.mcp_tool_notification_listener
            LocalToolOption.Files -> R.string.mcp_tool_files
            LocalToolOption.McpControl -> R.string.mcp_tool_mcp_control
            LocalToolOption.ExternalAutomation -> R.string.mcp_tool_external_automation
            LocalToolOption.Reliability -> R.string.mcp_tool_reliability
            LocalToolOption.AppBackup -> R.string.mcp_tool_app_backup
            LocalToolOption.SubAgents -> R.string.mcp_tool_sub_agents
            LocalToolOption.CostGuards -> R.string.mcp_tool_cost_guards
            LocalToolOption.Workflows -> R.string.mcp_tool_workflows
            LocalToolOption.SkillImport -> R.string.mcp_tool_skill_import
            LocalToolOption.JsSkills -> R.string.mcp_tool_js_skills
            LocalToolOption.VaultTools -> R.string.mcp_tool_vault_tools
            LocalToolOption.VaultExportEnv -> R.string.mcp_tool_vault_export_env
            LocalToolOption.SystemIntents -> R.string.mcp_tool_system_intents
            LocalToolOption.Browser -> R.string.mcp_tool_browser
            LocalToolOption.WebFetch -> R.string.mcp_tool_web_fetch
            LocalToolOption.ChartDisplay -> R.string.mcp_tool_chart_display
            LocalToolOption.SmsSend -> R.string.mcp_tool_sms_send
            LocalToolOption.Wallpaper -> R.string.mcp_tool_wallpaper
            LocalToolOption.Keystore -> R.string.mcp_tool_keystore
            LocalToolOption.Nfc -> R.string.mcp_tool_nfc
            LocalToolOption.ExternalStorage -> R.string.mcp_tool_external_storage
            LocalToolOption.Archive -> R.string.mcp_tool_archive
            LocalToolOption.KeyboardControl -> R.string.mcp_tool_keyboard_control
            LocalToolOption.Diagnostics -> R.string.mcp_tool_diagnostics
            LocalToolOption.ModelTesting -> R.string.mcp_tool_model_testing
            LocalToolOption.ProviderIcon -> R.string.mcp_tool_provider_icon
            LocalToolOption.AppIcon -> R.string.mcp_tool_app_icon
            LocalToolOption.AcpSubagent -> R.string.mcp_tool_acp_subagent
        }

    /** 非空分组，供界面按类别渲染 */
    fun groups(): List<Pair<LocalToolCategory, List<LocalToolOption>>> =
        LocalToolCategory.entries.map { it to byCategory[it].orEmpty() }.filter { it.second.isNotEmpty() }
}
