package me.rerere.rikkahub.ui.hooks

import me.rerere.rikkahub.data.keyboard.KeyboardThemeMode
import me.rerere.rikkahub.ui.theme.ColorMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ColorModeKeyboardThemeTest {

    @Test
    fun colorModeMapsToKeyboardThemeMode() {
        assertEquals(KeyboardThemeMode.SYSTEM, ColorMode.SYSTEM.toKeyboardThemeMode())
        assertEquals(KeyboardThemeMode.LIGHT, ColorMode.LIGHT.toKeyboardThemeMode())
        assertEquals(KeyboardThemeMode.DARK, ColorMode.DARK.toKeyboardThemeMode())
        // 数值契约：0=跟随系统，1=浅色，2=深色
        assertEquals(0, ColorMode.SYSTEM.toKeyboardThemeMode().value)
        assertEquals(1, ColorMode.LIGHT.toKeyboardThemeMode().value)
        assertEquals(2, ColorMode.DARK.toKeyboardThemeMode().value)
    }
}
