package me.rerere.rikkahub.qa

import android.net.Uri
import me.rerere.rikkahub.Screen

/**
 * 统一页面直达链接解析器：`rikkahub://open/<route>`。
 *
 * 既支持 `adb shell am start -a android.intent.action.VIEW -d "rikkahub://open/tool_approvals"`
 * 一步直达目标页，也支持桌面快捷方式或外部工具跳转。
 */
object QaDeepLinks {
    const val SCHEME = "rikkahub"
    const val HOST_OPEN = "open"

    fun resolve(
        uri: Uri?,
        activeAssistantId: String,
    ): Screen? {
        if (uri == null) return null
        if (!uri.scheme.equals(SCHEME, ignoreCase = true)) return null
        if (!uri.host.equals(HOST_OPEN, ignoreCase = true)) return null
        val path = uri.path.orEmpty()
        val query =
            uri.queryParameterNames.associateWith { key ->
                uri.getQueryParameter(key).orEmpty()
            }
        return resolvePath(path = path, query = query, activeAssistantId = activeAssistantId)
    }

    internal fun resolvePath(
        path: String,
        query: Map<String, String> = emptyMap(),
        activeAssistantId: String,
    ): Screen? {
        val normalized = path.trim('/').lowercase()
        return when (normalized) {
            "settings", "setting" -> Screen.Setting
            "tool_approvals", "approvals" -> Screen.SettingToolApprovals
            "providers", "provider" -> Screen.SettingProvider
            "assistants", "assistant" -> Screen.Assistant
            "local_tools", "local-tools" -> {
                val targetId = query["id"]?.takeIf { it.isNotBlank() } ?: activeAssistantId
                Screen.AssistantLocalTool(targetId)
            }
            "workspace", "workspaces" -> Screen.Workspaces()
            "backup" -> Screen.Backup
            "logs", "log" -> Screen.Log
            "doctor" -> Screen.SettingDoctor
            "tools" -> Screen.SettingTools
            "preferences", "general" -> Screen.SettingPreferencesGeneral
            else -> null
        }
    }
}
