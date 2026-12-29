package me.rerere.rikkahub.ui.hooks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import me.rerere.rikkahub.data.keyboard.KeyboardThemeMode
import me.rerere.rikkahub.ui.theme.ColorMode

private const val COLOR_MODE_KEY = "colorMode"

@Composable
fun rememberColorMode(): MutableState<ColorMode> {
    val colorModeState = rememberSharedPreferenceString(COLOR_MODE_KEY, ColorMode.SYSTEM.name)
    return remember(colorModeState) {
        object : MutableState<ColorMode> {
            override var value: ColorMode
                get() = colorModeState.value.toColorMode()
                set(value) {
                    colorModeState.value = value.name
                }

            override fun component1(): ColorMode = value

            override fun component2(): (ColorMode) -> Unit = { value = it }
        }
    }
}

@Composable
fun rememberCurrentColorMode(): ColorMode {
    val colorModeValue by rememberSharedPreferenceString(COLOR_MODE_KEY, ColorMode.SYSTEM.name)
    return colorModeValue.toColorMode()
}

@Composable
fun rememberAmoledDarkMode(): MutableState<Boolean> = rememberSharedPreferenceBoolean("amoledDark", false)

private fun String?.toColorMode(): ColorMode = ColorMode.entries.firstOrNull { it.name == this } ?: ColorMode.SYSTEM

/** 应用主题模式 → 键盘主题模式（0=跟随系统，1=浅色，2=深色）。 */
fun ColorMode.toKeyboardThemeMode(): KeyboardThemeMode = when (this) {
    ColorMode.SYSTEM -> KeyboardThemeMode.SYSTEM
    ColorMode.LIGHT -> KeyboardThemeMode.LIGHT
    ColorMode.DARK -> KeyboardThemeMode.DARK
}

/** 从持久化字符串读当前主题模式（非 Compose 场景，如连接握手后同步）。 */
fun currentColorMode(context: android.content.Context): ColorMode =
    context.readStringPreference(COLOR_MODE_KEY, ColorMode.SYSTEM.name).toColorMode()
