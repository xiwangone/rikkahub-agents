package me.rerere.rikkahub.data.keyboard

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.keyboardModeDataStore by
    preferencesDataStore(name = "keyboard_mode")

/**
 * 配套键盘使用模式（设备级偏好，默认后台模式）：
 * - 后台模式：键盘只启用、不设为默认输入法，主用输入法继续打字；
 *   连接、状态、设置导出/导入与主题下发可用，文本输入类操作
 *   （typeText/pressKey/删除/读取/光标）依赖当前输入连接，
 *   非当前输入法时明确报不可用，不抢前台。
 * - 前台模式：键盘设为默认输入法，正常打字且智能体可直接输入。
 */
class KeyboardModePreferences(private val context: Context) {
    private val store = context.keyboardModeDataStore
    private val foregroundKey = booleanPreferencesKey("foreground_mode")

    /** true 为前台模式；未设置时默认后台模式（不抢默认输入法）。 */
    fun foregroundFlow(): Flow<Boolean> =
        store.data.map { prefs -> prefs[foregroundKey] == true }

    suspend fun setForeground(foreground: Boolean) {
        store.edit { it[foregroundKey] = foreground }
    }
}
