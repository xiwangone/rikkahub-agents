package me.rerere.rikkahub.automation

import org.junit.Assert.assertEquals
import org.junit.Test

class ExternalAutomationCallerLabelTest {

    // Process.SHELL_UID / ROOT_UID values, spelled out so the test does not
    // depend on the android stub jar.
    private val shellUid = 2000
    private val rootUid = 0
    private val ownUid = 10123
    private val appUid = 10456

    @Test
    fun `api below 34 sender is unverifiable, never adb`() {
        for (sdk in listOf(26, 30, 33)) {
            assertEquals(
                UNVERIFIED_CALLER_LABEL,
                externalAutomationCallerLabel(sdk, shellUid, null, ownUid),
            )
            assertEquals(
                UNVERIFIED_CALLER_LABEL,
                externalAutomationCallerLabel(sdk, -1, "com.example.app", ownUid),
            )
        }
    }

    @Test
    fun `api 34 shell root and self senders are adb`() {
        assertEquals("<adb>", externalAutomationCallerLabel(34, shellUid, null, ownUid))
        assertEquals("<adb>", externalAutomationCallerLabel(35, rootUid, null, ownUid))
        assertEquals("<adb>", externalAutomationCallerLabel(34, ownUid, null, ownUid))
    }

    @Test
    fun `api 34 app sender is its package, missing package is unverifiable`() {
        assertEquals(
            "com.example.app",
            externalAutomationCallerLabel(34, appUid, "com.example.app", ownUid),
        )
        assertEquals(
            UNVERIFIED_CALLER_LABEL,
            externalAutomationCallerLabel(34, appUid, null, ownUid),
        )
        assertEquals(
            UNVERIFIED_CALLER_LABEL,
            externalAutomationCallerLabel(34, appUid, " ", ownUid),
        )
    }
}
