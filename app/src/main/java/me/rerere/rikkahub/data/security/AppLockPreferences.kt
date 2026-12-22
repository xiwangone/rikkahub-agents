package me.rerere.rikkahub.data.security

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.appLockDataStore by preferencesDataStore(name = "app_startup_lock")
private const val SYNC_PREFS_NAME = "app_startup_lock_sync"
private const val KEY_ENABLED_SYNC = "enabled"
private const val KEY_TIMEOUT_SYNC = "timeout_seconds"

private val KEY_ENABLED = booleanPreferencesKey("enabled")
private val KEY_TIMEOUT_SECONDS = longPreferencesKey("timeout_seconds")
private val KEY_BIOMETRIC_ENABLED = booleanPreferencesKey("biometric_enabled")
private val KEY_FAILED_ATTEMPTS = intPreferencesKey("failed_attempts")
private val KEY_LOCKOUT_UNTIL_MS = longPreferencesKey("lockout_until_ms")

data class AppLockConfig(
    val enabled: Boolean = false,
    val timeoutSeconds: Long = AppLockTimeout.ONE_MINUTE.seconds,
    val biometricEnabled: Boolean = true,
    val failedAttempts: Int = 0,
    val lockoutUntilMs: Long = 0L,
)

/**
 * Persistence for full-app startup lock settings and PIN failure backoff state.
 * Mirrors [enabled] and [timeoutSeconds] into a tiny synchronous SharedPreferences file
 * so cold-start gate and notification/overlay privacy guards can read synchronously before
 * DataStore finishes loading.
 */
object AppLockPreferences {

    fun configFlow(context: Context): Flow<AppLockConfig> =
        context.appLockDataStore.data.map { prefs ->
            AppLockConfig(
                enabled = prefs[KEY_ENABLED] ?: false,
                timeoutSeconds = prefs[KEY_TIMEOUT_SECONDS] ?: AppLockTimeout.ONE_MINUTE.seconds,
                biometricEnabled = prefs[KEY_BIOMETRIC_ENABLED] ?: true,
                failedAttempts = prefs[KEY_FAILED_ATTEMPTS] ?: 0,
                lockoutUntilMs = prefs[KEY_LOCKOUT_UNTIL_MS] ?: 0L,
            )
        }

    suspend fun currentConfig(context: Context): AppLockConfig = configFlow(context).first()

    fun isEnabledSync(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED_SYNC, false)

    fun timeoutSecondsSync(context: Context): Long =
        context.applicationContext
            .getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_TIMEOUT_SYNC, AppLockTimeout.ONE_MINUTE.seconds)

    suspend fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED_SYNC, enabled)
            .apply()
        context.appLockDataStore.edit { prefs ->
            prefs[KEY_ENABLED] = enabled
            if (!enabled) {
                prefs[KEY_FAILED_ATTEMPTS] = 0
                prefs[KEY_LOCKOUT_UNTIL_MS] = 0L
            }
        }
    }

    suspend fun setTimeoutSeconds(context: Context, timeoutSeconds: Long) {
        context.applicationContext
            .getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_TIMEOUT_SYNC, timeoutSeconds)
            .apply()
        context.appLockDataStore.edit { prefs ->
            prefs[KEY_TIMEOUT_SECONDS] = timeoutSeconds
        }
    }

    suspend fun setBiometricEnabled(context: Context, enabled: Boolean) {
        context.appLockDataStore.edit { prefs ->
            prefs[KEY_BIOMETRIC_ENABLED] = enabled
        }
    }

    suspend fun recordFailedAttempt(context: Context, nowMs: Long): Pair<Int, Long> {
        var newAttempts = 0
        var newLockoutUntil = 0L
        context.appLockDataStore.edit { prefs ->
            newAttempts = (prefs[KEY_FAILED_ATTEMPTS] ?: 0) + 1
            val backoff = AppLockPolicy.backoffDurationMs(newAttempts)
            newLockoutUntil = if (backoff > 0L) nowMs + backoff else 0L
            prefs[KEY_FAILED_ATTEMPTS] = newAttempts
            prefs[KEY_LOCKOUT_UNTIL_MS] = newLockoutUntil
        }
        return newAttempts to newLockoutUntil
    }

    suspend fun resetFailureState(context: Context) {
        context.appLockDataStore.edit { prefs ->
            prefs[KEY_FAILED_ATTEMPTS] = 0
            prefs[KEY_LOCKOUT_UNTIL_MS] = 0L
        }
    }
}
