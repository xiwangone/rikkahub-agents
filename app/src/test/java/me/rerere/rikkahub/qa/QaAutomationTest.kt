package me.rerere.rikkahub.qa

import android.content.pm.ApplicationInfo
import android.os.Process
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.LocalToolPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QaAutomationTest {
    @Test
    fun `isTestBuildFlags detects debug and FLAG_TEST_ONLY while rejecting plain release`() {
        assertTrue(QaBuildPolicy.isTestBuildFlags(isDebug = true, appFlags = 0))
        assertTrue(QaBuildPolicy.isTestBuildFlags(isDebug = false, appFlags = ApplicationInfo.FLAG_TEST_ONLY))
        assertTrue(QaBuildPolicy.isTestBuildFlags(isDebug = true, appFlags = ApplicationInfo.FLAG_TEST_ONLY))
        assertFalse(QaBuildPolicy.isTestBuildFlags(isDebug = false, appFlags = 0))
    }

    @Test
    fun `isTrustedCallerUid allows shell root and self and rejects third party app`() {
        assertTrue(QaBuildPolicy.isTrustedCallerUid(callerUid = Process.SHELL_UID, myUid = 10200))
        assertTrue(QaBuildPolicy.isTrustedCallerUid(callerUid = Process.ROOT_UID, myUid = 10200))
        assertTrue(QaBuildPolicy.isTrustedCallerUid(callerUid = 10200, myUid = 10200))
        assertFalse(QaBuildPolicy.isTrustedCallerUid(callerUid = 10123, myUid = 10200))
    }

    @Test
    fun `isWriteAllowed unlocks on test build and gates release build on toggle`() {
        assertTrue(QaBuildPolicy.isWriteAllowed(isTestBuild = true, aiAutomationModeEnabled = false))
        assertFalse(QaBuildPolicy.isWriteAllowed(isTestBuild = false, aiAutomationModeEnabled = false))
        assertTrue(QaBuildPolicy.isWriteAllowed(isTestBuild = false, aiAutomationModeEnabled = true))
    }

    @Test
    fun `isFullStateAllowed unlocks on test build and gates release build on toggle`() {
        assertTrue(QaBuildPolicy.isFullStateAllowed(isTestBuild = true, aiAutomationModeEnabled = false))
        assertFalse(QaBuildPolicy.isFullStateAllowed(isTestBuild = false, aiAutomationModeEnabled = false))
        assertTrue(QaBuildPolicy.isFullStateAllowed(isTestBuild = false, aiAutomationModeEnabled = true))
    }

    @Test
    fun `dismiss_test_warning shares the mode gate with write methods`() {
        val gated = QaBridgeProvider.MODE_GATED_METHODS
        assertTrue(gated.contains("dismiss_test_warning"))
        assertTrue(gated.contains("configure_provider"))
        assertTrue(gated.contains("enable_local_tools"))
        assertTrue(gated.contains("setup_workspace"))
        assertTrue(gated.contains("set_yolo"))
        assertFalse(gated.contains("restore_backup"))
        assertFalse(gated.contains("get_state"))
    }

    @Test
    fun `dismissTestWarning flips testWarningDismissed flag`() {
        QaBuildPolicy.resetForUnitTest()
        assertFalse(QaBuildPolicy.testWarningDismissed.value)
        QaBuildPolicy.dismissTestWarning()
        assertTrue(QaBuildPolicy.testWarningDismissed.value)
        QaBuildPolicy.resetForUnitTest()
    }

    @Test
    fun `shouldShowReleaseReminder fires only on release build with toggle on`() {
        assertTrue(QaBuildPolicy.shouldShowReleaseReminder(isTestBuild = false, aiAutomationModeEnabled = true))
        assertFalse(QaBuildPolicy.shouldShowReleaseReminder(isTestBuild = true, aiAutomationModeEnabled = true))
        assertFalse(QaBuildPolicy.shouldShowReleaseReminder(isTestBuild = true, aiAutomationModeEnabled = false))
        assertFalse(QaBuildPolicy.shouldShowReleaseReminder(isTestBuild = false, aiAutomationModeEnabled = false))
    }

    @Test
    fun `dismissReleaseReminder flips releaseReminderDismissed flag`() {
        QaBuildPolicy.resetForUnitTest()
        assertFalse(QaBuildPolicy.releaseReminderDismissed.value)
        QaBuildPolicy.dismissReleaseReminder()
        assertTrue(QaBuildPolicy.releaseReminderDismissed.value)
        QaBuildPolicy.resetForUnitTest()
    }

    @Test
    fun `QaEventLogger redacts bearer tokens api keys and truncates long values`() {
        val raw = "Authorization: Bearer " + "z".repeat(24) + " api_key=mysecret123"
        val redacted = QaEventLogger.redactSensitive(raw)
        assertFalse(redacted.contains("z".repeat(24)))
        assertFalse(redacted.contains("mysecret123"))
        assertTrue(redacted.contains("[REDACTED]"))

        val longText = "a".repeat(200)
        val truncated = QaEventLogger.redactSensitive(longText)
        assertTrue(truncated.length <= 121)
        assertTrue(truncated.endsWith("…"))
    }

    @Test
    fun `LocalToolPresets resolve presets and serial ids accurately`() {
        assertEquals(listOf(LocalToolOption.TimeInfo), LocalToolPresets.forPreset(LocalToolPresets.Preset.DEFAULT))
        assertTrue(LocalToolPresets.forPreset(LocalToolPresets.Preset.ALL_TEST).size >= 50)
        assertTrue(LocalToolPresets.forPreset(LocalToolPresets.Preset.DEV_SUITE).contains(LocalToolOption.Ssh))
        assertEquals(
            listOf(LocalToolOption.DeviceInfo, LocalToolOption.Ssh),
            LocalToolPresets.resolveByIds(listOf("device_info", "ssh", "nonexistent_tool")),
        )
        assertEquals("device_info", LocalToolPresets.serialNameOf(LocalToolOption.DeviceInfo))
    }
}
