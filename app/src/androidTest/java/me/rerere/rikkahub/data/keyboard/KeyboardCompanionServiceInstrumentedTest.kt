package me.rerere.rikkahub.data.keyboard

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.ui.pages.assistant.detail.KeyboardCompanionStatus
import me.rerere.rikkahub.ui.pages.assistant.detail.resolveKeyboardCompanionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyboardCompanionServiceInstrumentedTest {
    @Test
    fun realCompanionApiWorksInRequestedMode() = runBlocking {
        // 需真机/模拟器装配套键盘并显式传参才跑；无参时跳过，
        // 不让默认仪器测试集因缺参失败。
        val modeArgument = InstrumentationRegistry.getArguments().getString("foreground")
        assumeNotNull(
            "pass -e foreground true|false to test the selected usage mode",
            modeArgument,
        )
        requireNotNull(modeArgument)
        val foreground = modeArgument.toBooleanStrict()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val selected = KeyboardCompanion.select(KeyboardCompanion.probeAll(context))
        assertNotNull("companion keyboard must be installed", selected)
        requireNotNull(selected)
        assertEquals(KeyboardVariant.COMPANION, selected.target.variant)
        assertTrue("companion signer and API permission must match", selected.usable)
        assertTrue("companion must remain enabled as an IME", selected.enabledAsIme)
        assertEquals("active IME must match the requested mode", foreground, selected.activeIme)

        val preferences = KeyboardModePreferences(context)
        preferences.setForeground(foreground)
        assertEquals(foreground, preferences.foregroundFlow().first())

        val status = resolveKeyboardCompanionStatus(
            installed = true,
            permissionGranted = selected.usable,
            isActiveIme = selected.activeIme,
            foregroundMode = foreground,
            enabledAsIme = selected.enabledAsIme,
        )
        assertEquals(
            if (foreground) KeyboardCompanionStatus.READY
            else KeyboardCompanionStatus.BACKGROUND_READY,
            status,
        )

        val client = KeyboardApiClient(context) { KeyboardThemeMode.SYSTEM }
        val result = client.invoke(
            op = "android_integration_mode_check",
            minApiVersion = KeyboardCompanion.SETTINGS_API_VERSION,
            requireActiveIme = foreground,
        ) { api, _ -> api.getApiVersion() }
        when (result) {
            is KeyboardApiClient.Result.Ok -> {
                assertEquals(KeyboardCompanion.EXPECTED_API_VERSION, result.value)
                assertEquals(KeyboardThemeMode.SYSTEM, client.lastSyncedThemeMode)
            }
            is KeyboardApiClient.Result.Err -> {
                fail("companion API call failed: ${result.failure} ${result.detail.orEmpty()}")
            }
        }

        if (!foreground) {
            val textResult = client.typeText("synthetic background-mode text")
            assertTrue("background mode must reject foreground-only typing", textResult is KeyboardApiClient.Result.Err)
            if (textResult is KeyboardApiClient.Result.Err) {
                assertEquals(KeyboardApiClient.Failure.KEYBOARD_NOT_ACTIVE, textResult.failure)
            }
        }
    }
}
