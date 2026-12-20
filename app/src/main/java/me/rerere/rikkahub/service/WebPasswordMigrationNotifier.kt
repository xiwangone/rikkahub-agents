package me.rerere.rikkahub.service

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.WEB_SERVER_NOTIFICATION_CHANNEL_ID
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.vault.VaultProviderKeyRefs

private const val TAG = "WebPasswordMigration"
private const val NOTIFICATION_ID = 2004

/**
 * True when the Web service is enabled but no access password is set.
 * Authentication is always on and fails closed in that state, so an
 * upgraded install that had the service running without a password
 * would otherwise only see unexplained 403s. Pure for unit tests.
 */
/**
 * Whether the configured access password counts as blank. An unresolved
 * `$$` reference only counts once the credential cache has loaded
 * ([vaultInstalled]); before that it means "not loaded yet" and the
 * caller re-checks on cache revision changes. Pure for unit tests.
 */
internal fun webPasswordAccessBlank(
    resolution: VaultProviderKeyRefs.Resolution,
    vaultInstalled: Boolean,
): Boolean = when (resolution) {
    is VaultProviderKeyRefs.Resolution.Literal -> resolution.value.isBlank()
    is VaultProviderKeyRefs.Resolution.Resolved -> resolution.value.isBlank()
    VaultProviderKeyRefs.Resolution.Empty -> true
    is VaultProviderKeyRefs.Resolution.Unresolved -> vaultInstalled
}

internal fun webPasswordMigrationNeeded(
    settingsLoaded: Boolean,
    webServerEnabled: Boolean,
    accessPasswordBlank: Boolean,
): Boolean = settingsLoaded && webServerEnabled && accessPasswordBlank

/**
 * Visible migration guidance for [webPasswordMigrationNeeded]: one
 * notification, shown only when the state changes into "enabled
 * without a password" and cancelled when it changes out (password set
 * or service disabled). Tapping it opens the Web server settings page.
 * The fail-closed behavior itself is unchanged; this only explains it.
 */
class WebPasswordMigrationNotifier(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settingsStore: SettingsStore,
) {
    fun start() {
        scope.launch {
            // Re-evaluate whenever the credential cache refreshes: at cold
            // start a `$$` password reference cannot resolve yet, and
            // settings alone may never re-emit once it can, which would
            // leave a stale "no password" notification up for good.
            combine(
                settingsStore.settingsFlow,
                VaultProviderKeyRefs.revision,
            ) { settings, _ ->
                webPasswordMigrationNeeded(
                    settingsLoaded = !settings.init,
                    webServerEnabled = settings.webServerEnabled,
                    accessPasswordBlank = resolvedPasswordBlank(settings.webServerAccessPassword),
                )
            }
                .distinctUntilChanged()
                .collect { needed ->
                    if (needed) show() else cancel()
                }
        }
    }

    private fun resolvedPasswordBlank(raw: String): Boolean =
        webPasswordAccessBlank(
            VaultProviderKeyRefs.resolveStrict(raw),
            VaultProviderKeyRefs.installed,
        )

    private fun show() {
        AppLog.w(TAG, "web server enabled without access password; guiding user to set one")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val openIntent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(RouteActivity.EXTRA_OPEN_WEB_SERVER_SETTINGS, true)
        }
        val contentPending = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val body = context.getString(R.string.web_password_migration_body)
        val notification = NotificationCompat.Builder(context, WEB_SERVER_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(me.rerere.rikkahub.utils.AppIconManager.currentStatIconRes)
            .setContentTitle(context.getString(R.string.web_password_migration_title))
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(contentPending)
            .build()
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }.onFailure { AppLog.w(TAG, "migration notification failed: ${it.message}") }
    }

    private fun cancel() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }
}
