package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V6: write_text_file split out of the Download group. Stored lists that
 * had download enabled gain the new option once; afterwards the switches
 * are independent.
 */
class PreferenceStoreV6MigrationTest {
    private val migration = PreferenceStoreV6Migration()

    @Test
    fun `download enabled assistants gain write_text_file`() = runBlocking {
        val assistants =
            """[{"id":"a","localTools":[{"type":"download"},{"type":"files"}]},{"id":"b","localTools":[{"type":"files"}]}]"""
        val out = migration.migrate(
            mutablePreferencesOf(SettingsStore.ASSISTANTS to assistants),
        )
        val migrated = out[SettingsStore.ASSISTANTS].orEmpty()
        assertTrue(migrated.contains("write_text_file"))
        assertEquals(6, out[SettingsStore.VERSION])
    }

    @Test
    fun `mcp profiles with download gain write_text_file`() = runBlocking {
        val profiles = """[{"id":"p","allowedTools":[{"type":"download"}]}]"""
        val out = migration.migrate(
            mutablePreferencesOf(SettingsStore.LOCAL_MCP_PROFILES to profiles),
        )
        assertTrue(out[SettingsStore.LOCAL_MCP_PROFILES].orEmpty().contains("write_text_file"))
    }

    @Test
    fun `lists without download are untouched`() {
        val raw = """[{"id":"a","localTools":[{"type":"files"}]}]"""
        assertEquals(null, expandWriteTextFileInToolLists(raw, "localTools"))
        val already = """[{"id":"a","localTools":[{"type":"download"},{"type":"write_text_file"}]}]"""
        assertEquals(null, expandWriteTextFileInToolLists(already, "localTools"))
        assertEquals(null, expandWriteTextFileInToolLists("not json", "localTools"))
    }

    @Test
    fun `shouldMigrate only for missing or older versions`() = runBlocking {
        assertTrue(migration.shouldMigrate(emptyPreferences()))
        assertTrue(migration.shouldMigrate(mutablePreferencesOf(SettingsStore.VERSION to 5)))
        assertFalse(migration.shouldMigrate(mutablePreferencesOf(SettingsStore.VERSION to 6)))
    }
}
