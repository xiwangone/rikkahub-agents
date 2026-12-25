package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A failed V2/V3 migration must not raise the schema version over
 * untransformed data: the original value stays, a retry marker is recorded,
 * and the step runs again on the next startup even after later migrations
 * have raised the version past it.
 */
class PreferenceStoreMigrationFailureTest {

    @Test
    fun `v2 failure keeps original assistants and records retry marker`() = runBlocking {
        val migration = PreferenceStoreV2Migration()
        val out = migration.migrate(
            mutablePreferencesOf(
                SettingsStore.VERSION to 1,
                SettingsStore.ASSISTANTS to "not-json",
            ),
        )

        assertEquals("not-json", out[SettingsStore.ASSISTANTS])
        assertEquals(1, out[SettingsStore.VERSION])
        assertEquals("2", out[SettingsStore.MIGRATION_FAILURES])
        assertTrue(migration.shouldMigrate(out))
    }

    @Test
    fun `v2 retry marker survives later version bumps until it succeeds`() = runBlocking {
        val migration = PreferenceStoreV2Migration()
        val failedAtV5 = mutablePreferencesOf(
            SettingsStore.VERSION to 5,
            SettingsStore.ASSISTANTS to "[]",
            SettingsStore.MIGRATION_FAILURES to "2",
        )
        assertTrue(migration.shouldMigrate(failedAtV5))

        val out = migration.migrate(failedAtV5)
        assertEquals(5, out[SettingsStore.VERSION])
        assertFalse(out.contains(SettingsStore.MIGRATION_FAILURES))
        assertFalse(migration.shouldMigrate(out))
    }

    @Test
    fun `v2 non-array assistants is a failure not a pass-through`() = runBlocking {
        val out = PreferenceStoreV2Migration().migrate(
            mutablePreferencesOf(
                SettingsStore.VERSION to 1,
                SettingsStore.ASSISTANTS to "{}",
            ),
        )

        assertEquals("{}", out[SettingsStore.ASSISTANTS])
        assertEquals(1, out[SettingsStore.VERSION])
        assertEquals("2", out[SettingsStore.MIGRATION_FAILURES])
    }

    @Test
    fun `v3 corrupt quick messages are kept and version does not advance`() = runBlocking {
        val migration = PreferenceStoreV3Migration()
        val out = migration.migrate(
            mutablePreferencesOf(
                SettingsStore.VERSION to 2,
                SettingsStore.ASSISTANTS to "[]",
                SettingsStore.QUICK_MESSAGES to "not-json",
            ),
        )

        assertEquals("not-json", out[SettingsStore.QUICK_MESSAGES])
        assertEquals(2, out[SettingsStore.VERSION])
        assertEquals("3", out[SettingsStore.MIGRATION_FAILURES])
        assertTrue(migration.shouldMigrate(out))
    }

    @Test
    fun `v3 success clears only its own marker`() = runBlocking {
        val out = PreferenceStoreV3Migration().migrate(
            mutablePreferencesOf(
                SettingsStore.VERSION to 5,
                SettingsStore.ASSISTANTS to "[]",
                SettingsStore.MIGRATION_FAILURES to "2,3",
            ),
        )

        assertEquals(5, out[SettingsStore.VERSION])
        assertEquals("2", out[SettingsStore.MIGRATION_FAILURES])
    }
}
