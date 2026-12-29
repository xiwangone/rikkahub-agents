package me.rerere.rikkahub.data.ai.tools

/**
 * 助手本地工具批量预设与名称映射，供「助手 → 本地工具」页快捷按钮与 QaBridgeProvider 共用。
 */
object LocalToolPresets {
    enum class Preset(val id: String) {
        ALL_TEST("all_test"),
        DEV_SUITE("dev_suite"),
        DEFAULT("default"),
    }

    /** 全部已定义的本地工具选项（顺序稳定，便于测试与序列化）。 */
    val ALL_OPTIONS: List<LocalToolOption> =
        listOf(
            LocalToolOption.JavascriptEngine,
            LocalToolOption.AppBackup,
            LocalToolOption.TimeInfo,
            LocalToolOption.Clipboard,
            LocalToolOption.Tts,
            LocalToolOption.AskUser,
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
            LocalToolOption.ComposeSteps,
            LocalToolOption.Location,
            LocalToolOption.Contacts,
            LocalToolOption.CallLog,
            LocalToolOption.SmsInbox,
            LocalToolOption.ScreenTime,
            LocalToolOption.CameraPhoto,
            LocalToolOption.MicRecorder,
            LocalToolOption.SpeechToText,
            LocalToolOption.Fingerprint,
            LocalToolOption.CronJobs,
            LocalToolOption.Ssh,
            LocalToolOption.Shizuku,
            LocalToolOption.TelegramBot,
            LocalToolOption.ScreenAutomation,
            LocalToolOption.AppLauncher,
            LocalToolOption.Termux,
            LocalToolOption.NotificationListener,
            LocalToolOption.Files,
            LocalToolOption.McpControl,
            LocalToolOption.ExternalAutomation,
            LocalToolOption.Reliability,
            LocalToolOption.SubAgents,
            LocalToolOption.CostGuards,
            LocalToolOption.Workflows,
            LocalToolOption.SkillImport,
            LocalToolOption.JsSkills,
            LocalToolOption.VaultTools,
            LocalToolOption.VaultExportEnv,
            LocalToolOption.SystemIntents,
            LocalToolOption.Browser,
            LocalToolOption.WebFetch,
            LocalToolOption.ChartDisplay,
            LocalToolOption.PhoneUse,
            LocalToolOption.SmsSend,
            LocalToolOption.Wallpaper,
            LocalToolOption.Keystore,
            LocalToolOption.Nfc,
            LocalToolOption.ExternalStorage,
            LocalToolOption.Archive,
            LocalToolOption.KeyboardControl,
            LocalToolOption.Diagnostics,
            LocalToolOption.ModelTesting,
            LocalToolOption.ProviderIcon,
            LocalToolOption.AppIcon,
            LocalToolOption.AcpSubagent,
        )

    /** 常用开发套件：不含敏感通信/硬件控制，覆盖代码、终端、网络、文件、调试。 */
    val DEV_SUITE_OPTIONS: List<LocalToolOption> =
        listOf(
            LocalToolOption.TimeInfo,
            LocalToolOption.AskUser,
            LocalToolOption.DeviceInfo,
            LocalToolOption.Clipboard,
            LocalToolOption.Files,
            LocalToolOption.ExternalStorage,
            LocalToolOption.Archive,
            LocalToolOption.Ssh,
            LocalToolOption.Termux,
            LocalToolOption.Shizuku,
            LocalToolOption.Browser,
            LocalToolOption.WebFetch,
            LocalToolOption.JavascriptEngine,
            LocalToolOption.Diagnostics,
            LocalToolOption.SubAgents,
        )

    /** 仓库默认最小集。 */
    val DEFAULT_OPTIONS: List<LocalToolOption> = listOf(LocalToolOption.TimeInfo)

    private val OPTION_TO_ID: Map<LocalToolOption, String> =
        mapOf(
            LocalToolOption.JavascriptEngine to "javascript_engine",
            LocalToolOption.AppBackup to "app_backup",
            LocalToolOption.TimeInfo to "time_info",
            LocalToolOption.Clipboard to "clipboard",
            LocalToolOption.Tts to "tts",
            LocalToolOption.AskUser to ASK_USER_TOOL_NAME,
            LocalToolOption.DeviceInfo to "device_info",
            LocalToolOption.Toast to "toast",
            LocalToolOption.Notification to "notification",
            LocalToolOption.Share to "share",
            LocalToolOption.Torch to "torch",
            LocalToolOption.Vibrate to "vibrate",
            LocalToolOption.Brightness to "brightness",
            LocalToolOption.Volume to "volume",
            LocalToolOption.MediaPlayer to "media_player",
            LocalToolOption.MediaScanner to "media_scanner",
            LocalToolOption.Download to "download",
            LocalToolOption.WriteTextFile to "write_text_file",
            LocalToolOption.ComposeSteps to "compose_steps",
            LocalToolOption.Location to "location",
            LocalToolOption.Contacts to "contacts",
            LocalToolOption.CallLog to "call_log",
            LocalToolOption.SmsInbox to "sms_inbox",
            LocalToolOption.ScreenTime to "screen_time",
            LocalToolOption.CameraPhoto to "camera_photo",
            LocalToolOption.MicRecorder to "mic_recorder",
            LocalToolOption.SpeechToText to "speech_to_text",
            LocalToolOption.Fingerprint to "fingerprint",
            LocalToolOption.CronJobs to "cron_jobs",
            LocalToolOption.Ssh to "ssh",
            LocalToolOption.Shizuku to "shizuku",
            LocalToolOption.TelegramBot to "telegram_bot",
            LocalToolOption.ScreenAutomation to "screen_automation",
            LocalToolOption.AppLauncher to "app_launcher",
            LocalToolOption.Termux to "termux",
            LocalToolOption.NotificationListener to "notification_listener",
            LocalToolOption.Files to "files",
            LocalToolOption.McpControl to "mcp_control",
            LocalToolOption.ExternalAutomation to "external_automation",
            LocalToolOption.Reliability to "reliability",
            LocalToolOption.SubAgents to "sub_agents",
            LocalToolOption.CostGuards to "cost_guards",
            LocalToolOption.Workflows to "workflows",
            LocalToolOption.SkillImport to "skill_import",
            LocalToolOption.JsSkills to "js_skills",
            LocalToolOption.VaultTools to "vault_tools",
            LocalToolOption.VaultExportEnv to "vault_export_env",
            LocalToolOption.SystemIntents to "system_intents",
            LocalToolOption.Browser to "browser",
            LocalToolOption.WebFetch to "web_fetch",
            LocalToolOption.ChartDisplay to "chart_display",
            LocalToolOption.PhoneUse to "phone_use",
            LocalToolOption.SmsSend to "sms_send",
            LocalToolOption.Wallpaper to "wallpaper",
            LocalToolOption.Keystore to "keystore",
            LocalToolOption.Nfc to "nfc",
            LocalToolOption.ExternalStorage to "external_storage",
            LocalToolOption.Archive to "archive",
            LocalToolOption.KeyboardControl to "keyboard_control",
            LocalToolOption.Diagnostics to "diagnostics",
            LocalToolOption.ModelTesting to "model_testing",
            LocalToolOption.ProviderIcon to "provider_icon",
            LocalToolOption.AppIcon to "app_icon",
            LocalToolOption.AcpSubagent to "acp_subagent",
        )

    private val ID_TO_OPTION: Map<String, LocalToolOption> =
        OPTION_TO_ID.entries.associate { (option, id) -> id to option }

    fun serialNameOf(option: LocalToolOption): String =
        OPTION_TO_ID[option] ?: option::class.simpleName.orEmpty().lowercase()

    fun forPreset(preset: Preset): List<LocalToolOption> =
        when (preset) {
            Preset.ALL_TEST -> ALL_OPTIONS
            Preset.DEV_SUITE -> DEV_SUITE_OPTIONS
            Preset.DEFAULT -> DEFAULT_OPTIONS
        }

    fun presetFromId(id: String?): Preset? =
        Preset.entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }

    fun resolveByIds(ids: Collection<String>): List<LocalToolOption> =
        ids.mapNotNull { ID_TO_OPTION[it.trim().lowercase()] }.distinct()
}
