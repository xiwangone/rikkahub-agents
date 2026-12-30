package me.rerere.rikkahub.data.keyboard

import me.rerere.rikkahub.data.log.AppLog

// -- companion settings / theme (API v2) ----------------------------------------------
// 这三项不依赖当前输入法：备份与主题下发时键盘未必是当前输入法，
// 只要求已装、可用且接口版本够；旧键盘 v1 明示需升级，不调用新事务。

/** 导出键盘设置 JSON（随应用备份写入）；空/空串视为失败，不把空配置当成功。 */
suspend fun KeyboardApiClient.exportSettings(): KeyboardApiClient.Result<String> {
    val first = invoke(
        op = "export_settings",
        minApiVersion = KeyboardCompanion.SETTINGS_API_VERSION,
        requireActiveIme = false,
    ) { api, t -> api.exportSettings(t)?.takeIf { it.isNotBlank() } }
    if (first is KeyboardApiClient.Result.Ok) return first
    if (first is KeyboardApiClient.Result.Err &&
        first.failure != KeyboardApiClient.Failure.OPERATION_FAILED &&
        first.failure != KeyboardApiClient.Failure.OPERATION_OUTCOME_UNKNOWN
    ) return first
    // 导出是只读操作：结果不确定或令牌过期都可新握手重试一次。
    return invoke(
        op = "export_settings",
        forceHandshake = true,
        minApiVersion = KeyboardCompanion.SETTINGS_API_VERSION,
        requireActiveIme = false,
    ) { api, t -> api.exportSettings(t)?.takeIf { it.isNotBlank() } }
}

/** 把备份里的键盘设置 JSON 写回键盘。 */
suspend fun KeyboardApiClient.importSettings(json: String): KeyboardApiClient.Result<Unit> =
    boolCall(
        op = "import_settings",
        minApiVersion = KeyboardCompanion.SETTINGS_API_VERSION,
        requireActiveIme = false,
    ) { api, t -> api.importSettings(t, json) }

/**
 * 下发主题模式（跟随应用深浅）。同一绑定内同模式去重；失败只记日志
 * 并返回错误信封，调用方不阻塞界面。
 */
suspend fun KeyboardApiClient.setThemeMode(mode: KeyboardThemeMode): KeyboardApiClient.Result<Unit> {
    if (lastSyncedThemeMode == mode && binder != null) return KeyboardApiClient.Result.Ok(Unit)
    val result = boolCall(
        op = "set_theme_mode",
        minApiVersion = KeyboardCompanion.SETTINGS_API_VERSION,
        requireActiveIme = false,
    ) { api, t -> api.setThemeMode(t, mode.value) }
    if (result is KeyboardApiClient.Result.Ok) {
        lastSyncedThemeMode = mode
    } else if (result is KeyboardApiClient.Result.Err) {
        // 未装配套键盘是常态，不按警告刷日志；其余失败明示原因。
        val message = "keyboard theme sync failed mode=${mode.name} " +
            "failure=${result.failure.name} detail=${result.detail ?: "none"}"
        if (result.failure == KeyboardApiClient.Failure.NOT_INSTALLED) {
            AppLog.i("KeyboardApiClient", message)
        } else {
            AppLog.w("KeyboardApiClient", message)
        }
    }
    return result
}
