package me.rerere.rikkahub.data.datastore.migration

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "MigrationFailures"

/**
 * Failed settings migrations awaiting retry, persisted as a comma-separated
 * version list under [SettingsStore.MIGRATION_FAILURES].
 *
 * A migration that cannot transform its input must not claim completion by
 * raising the stored version: the untransformed value would then be treated
 * as migrated forever. Later migrations still run and raise the version past
 * the failed one, so the version alone cannot express "retry this step";
 * this marker does. The failed step is retried on every startup until it
 * succeeds, and the original value is left untouched meanwhile so no data
 * is lost while the failure persists.
 */
internal fun Preferences.failedMigrationVersions(): Set<Int> =
    this[SettingsStore.MIGRATION_FAILURES]
        ?.split(',')
        ?.mapNotNull { it.trim().toIntOrNull() }
        ?.toSet()
        .orEmpty()

internal fun Preferences.shouldRunMigration(version: Int): Boolean {
    val current = this[SettingsStore.VERSION]
    return current == null || current < version || version in failedMigrationVersions()
}

/** Record [version] as failed: keep the data as-is and retry on next startup. */
internal fun MutablePreferences.markMigrationFailed(version: Int, cause: Throwable) {
    val failed = failedMigrationVersions() + version
    this[SettingsStore.MIGRATION_FAILURES] = failed.sorted().joinToString(",")
    AppLog.e(
        TAG,
        "settings migration V$version failed; original value kept, " +
            "will retry on next startup",
        cause,
    )
}

/**
 * Record [version] as done: clear its failure marker and raise the stored
 * version to at least [version] (never lower it, so retrying an old step
 * after later migrations have run does not rewind the schema version).
 */
internal fun MutablePreferences.markMigrationSucceeded(version: Int) {
    val failed = failedMigrationVersions() - version
    if (failed.isEmpty()) {
        remove(SettingsStore.MIGRATION_FAILURES)
    } else {
        this[SettingsStore.MIGRATION_FAILURES] = failed.sorted().joinToString(",")
    }
    val current = this[SettingsStore.VERSION] ?: 0
    if (current < version) {
        this[SettingsStore.VERSION] = version
    }
}
