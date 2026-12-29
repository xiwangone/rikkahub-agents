package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.keyboard.KeyboardApiClient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardSettingsBackupTest {

    @Test
    fun `settings json round trips verbatim`() {
        val settings = """{"layout":"qwerty","theme":{"dark":true},"nested":[1,2,3]}"""
        val encoded = encodeKeyboardSettingsBackup(settings)
        assertEquals(settings, encoded?.let { parseKeyboardSettingsBackup(it) })
    }

    @Test
    fun `blank or oversized settings are not encoded as an empty section`() {
        assertNull(encodeKeyboardSettingsBackup(""))
        assertNull(encodeKeyboardSettingsBackup("   "))
        assertNull(
            encodeKeyboardSettingsBackup(
                "x".repeat(KeyboardSettingsBackup.MAX_SETTINGS_CHARS + 1),
            ),
        )
    }

    @Test
    fun `invalid section is not treated as empty settings`() {
        assertNull(parseKeyboardSettingsBackup("this is not json"))
        assertNull(parseKeyboardSettingsBackup("""{"format":99,"settingsJson":"{}"}"""))
        assertNull(parseKeyboardSettingsBackup("""{"format":1,"settingsJson":""}"""))
        assertNull(parseKeyboardSettingsBackup("""{"format":1}"""))
    }

    @Test
    fun `keyboard settings count as logical and expand from settings and database`() {
        assertTrue(LogicalDomains.anySelected(listOf(LogicalDomains.KEYBOARD_SETTINGS)))
        assertTrue(
            LogicalDomains.KEYBOARD_SETTINGS in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf("SETTINGS")),
        )
        assertTrue(
            LogicalDomains.KEYBOARD_SETTINGS in
                LogicalDomains.expandImpliedForEncryptedBackup(listOf("DATABASE")),
        )
        val entry = "${MigrationPackage.DIR}/${MigrationPackage.KEYBOARD_SETTINGS_NAME}"
        assertTrue(LogicalDomains.shouldRestoreEntry(entry, setOf("KEYBOARD_SETTINGS")))
        assertTrue(LogicalDomains.shouldRestoreEntry(entry, setOf("SETTINGS")))
        assertTrue(LogicalDomains.shouldRestoreEntry(entry, setOf("DATABASE")))
        assertFalse(LogicalDomains.shouldRestoreEntry(entry, setOf("AVATARS")))
        assertTrue(
            MigrationPackage.hasLogicalPayload(
                listOf("migration/keyboard_settings.json"),
            ),
        )
    }

    @Test
    fun `manifest v5 is current and older manifests still parse`() {
        assertEquals(5, MigrationPackage.CURRENT_VERSION)
        val v4 = """{"version":4,"exportedAt":1,"items":[],"encryption":"password"}"""
        assertEquals(4, MigrationPackage.parseManifest(v4)?.version)
        val v6 = """{"version":6,"exportedAt":1,"items":[],"encryption":"password"}"""
        assertNull(MigrationPackage.parseManifest(v6))
    }

    @Test
    fun `cert mismatch is its own backup error, not a generic failure`() {
        assertEquals(
            KeyboardSettingsBackupError.CERT_MISMATCH,
            keyboardSettingsBackupErrorFor(KeyboardApiClient.Failure.CERT_MISMATCH),
        )
        assertEquals(
            KeyboardSettingsBackupError.NOT_INSTALLED,
            keyboardSettingsBackupErrorFor(KeyboardApiClient.Failure.NOT_INSTALLED),
        )
        assertEquals(
            KeyboardSettingsBackupError.NEEDS_UPGRADE,
            keyboardSettingsBackupErrorFor(KeyboardApiClient.Failure.KEYBOARD_API_TOO_OLD),
        )
        assertEquals(
            KeyboardSettingsBackupError.FAILED,
            keyboardSettingsBackupErrorFor(KeyboardApiClient.Failure.OPERATION_FAILED),
        )
    }
}
