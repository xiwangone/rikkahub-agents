package me.rerere.rikkahub.data.permissions

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import me.rerere.rikkahub.service.RikkaAccessibilityService
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.RikkaNotificationListenerService

/**
 * Auto-discovered inventory of every permission this app requires, grouped by how the
 * user grants it. Reads <uses-permission> entries at runtime via PackageManager so
 * future-added perms appear automatically — only the friendly-label lookup is hand-curated;
 * any unmapped perm falls back to humanizing the constant name.
 *
 * On top of <uses-permission>, two virtual rows surface service bindings the user must enable
 * via dedicated Android UIs (AccessibilityService, NotificationListenerService) — these are
 * not real permissions but behave the same from the user's standpoint.
 */
object PermissionInventory {

    enum class Group { ServicesAndIntegrations, SpecialAccess, Runtime, AutoGranted }

    enum class Status { GRANTED, DENIED, AUTO_GRANTED, UNKNOWN }

    sealed class GrantAction {
        /** No action required — install-time / signature-level / always granted. */
        object None : GrantAction()
        /** Request via ActivityResultContracts.RequestPermission. */
        data class Runtime(val permission: String) : GrantAction()
        /** Open this Intent, user toggles in system Settings. */
        data class SystemSettings(val intent: Intent) : GrantAction()
    }

    data class Row(
        val id: String,
        val label: String,
        val description: String,
        val status: Status,
        val group: Group,
        val grant: GrantAction,
    )

    fun build(context: Context): List<Row> {
        val rows = mutableListOf<Row>()
        rows += accessibilityServiceRow(context)
        rows += notificationListenerRow(context)

        val declared = readDeclaredPermissions(context)
        for (perm in declared) {
            rows += classify(context, perm) ?: continue
        }
        return rows.sortedWith(
            compareBy({ it.group.ordinal }, { if (it.status == Status.DENIED) 0 else 1 }, { it.label })
        )
    }

    private fun readDeclaredPermissions(context: Context): List<String> {
        val pm = context.packageManager
        val info: PackageInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
                )
            } else {
                        pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return emptyList()
        }
        return info.requestedPermissions?.toList() ?: emptyList()
    }

    private fun classify(context: Context, perm: String): Row? {
        val pm = context.packageManager
        val pkgUri: Uri = ("package:" + context.packageName).toUri()

        specialAccessRow(context, perm, pm, pkgUri)?.let { return it }

        // Generic classification: ask PackageManager about the protection level. Dangerous =>
        // runtime grant. Anything else (normal, signature, signatureOrSystem) is auto-granted
        // at install time and only listed for transparency.
        val info: PermissionInfo? = try {
            pm.getPermissionInfo(perm, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }

        if (info == null) {
            // Unknown to this device — typically a custom perm declared by an app that isn't
            // installed (e.g. com.termux.permission.RUN_COMMAND when Termux isn't installed).
            // Best we can do is check checkSelfPermission and offer no grant flow.
            val granted = ContextCompat.checkSelfPermission(context, perm) ==
                PackageManager.PERMISSION_GRANTED
            return Row(
                id = perm,
                label = labelOrHumanize(perm, context),
                description = DESCRIPTIONS[perm]?.let { context.getString(it) }
                    ?: context.getString(R.string.perm_custom_desc),
                status = if (granted) Status.GRANTED else Status.DENIED,
                group = Group.Runtime,
                grant = GrantAction.Runtime(perm),
            )
        }

        // getProtection() 自 API 28 起提供，minSdk 26–27 只能从 protectionLevel
        // 提取基础位，否则清单构建在旧系统上直接失败。
        val protectionBase = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.protection
        } else {
            // protectionLevel 在 API 28 起标记弃用，但 26–27 只有这一条读取路径。
            protectionBaseFromLevel(info.protectionLevel)
        }
        val isDangerous = protectionBase == PermissionInfo.PROTECTION_DANGEROUS
        val granted = ContextCompat.checkSelfPermission(context, perm) ==
            PackageManager.PERMISSION_GRANTED

        return if (isDangerous) {
            Row(
                id = perm,
                label = labelOrHumanize(perm, context),
                description = describeRuntime(perm, context),
                status = if (granted) Status.GRANTED else Status.DENIED,
                group = Group.Runtime,
                grant = GrantAction.Runtime(perm),
            )
        } else {
            autoRow(perm, labelOrHumanize(perm, context), context)
        }
    }

    private fun accessibilityServiceRow(context: Context): Row {
        val component = ComponentName(context, RikkaAccessibilityService::class.java)
            .flattenToString()
        val enabled = (Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: "").split(":").any { it.equals(component, ignoreCase = true) }
        return Row(
            id = "rikkahub.SERVICE_ACCESSIBILITY",
            label = context.getString(R.string.perm_accessibility_label),
            description = context.getString(R.string.perm_accessibility_desc),
            status = if (enabled) Status.GRANTED else Status.DENIED,
            group = Group.ServicesAndIntegrations,
            grant = GrantAction.SystemSettings(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ),
        )
    }

    private fun notificationListenerRow(context: Context): Row {
        val component = ComponentName(context, RikkaNotificationListenerService::class.java)
            .flattenToString()
        val enabled = (Settings.Secure.getString(
            context.contentResolver, "enabled_notification_listeners"
        ) ?: "").split(":").any { it.equals(component, ignoreCase = true) }
        return Row(
            id = "rikkahub.SERVICE_NOTIFICATION_LISTENER",
            label = context.getString(R.string.perm_notif_listener_label),
            description = context.getString(R.string.perm_notif_listener_desc),
            status = if (enabled) Status.GRANTED else Status.DENIED,
            group = Group.ServicesAndIntegrations,
            grant = GrantAction.SystemSettings(
                Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ),
        )
    }

    // -- Friendly labels for every dangerous permission we currently request ------------------

    private val LABELS: Map<String, Int> = mapOf(
        Manifest.permission.CAMERA to R.string.perm_label_camera,
        Manifest.permission.RECORD_AUDIO to R.string.perm_label_mic,
        Manifest.permission.READ_PHONE_STATE to R.string.perm_label_phone_state,
        Manifest.permission.ACCESS_FINE_LOCATION to R.string.perm_label_fine_location,
        Manifest.permission.ACCESS_COARSE_LOCATION to R.string.perm_label_coarse_location,
        Manifest.permission.ACCESS_BACKGROUND_LOCATION to R.string.perm_label_background_location,
        Manifest.permission.READ_CONTACTS to R.string.perm_label_contacts,
        Manifest.permission.READ_CALL_LOG to R.string.perm_label_call_log,
        Manifest.permission.READ_SMS to R.string.perm_label_sms,
        Manifest.permission.SEND_SMS to R.string.perm_label_send_sms,
        Manifest.permission.ACCESS_LOCAL_NETWORK to R.string.perm_label_local_network,
        Manifest.permission.BLUETOOTH_CONNECT to R.string.perm_label_bluetooth_connect,
        Manifest.permission.NEARBY_WIFI_DEVICES to R.string.perm_label_nearby_wifi,
        Manifest.permission.READ_CALENDAR to R.string.perm_label_read_calendar,
        Manifest.permission.WRITE_CALENDAR to R.string.perm_label_write_calendar,
        Manifest.permission.INTERNET to R.string.perm_label_internet,
        Manifest.permission.ACCESS_NETWORK_STATE to R.string.perm_label_network_state,
        Manifest.permission.ACCESS_WIFI_STATE to R.string.perm_label_wifi_state,
        Manifest.permission.CHANGE_WIFI_MULTICAST_STATE to R.string.perm_label_wifi_multicast,
        Manifest.permission.FOREGROUND_SERVICE to R.string.perm_label_foreground_service,
        Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC to R.string.perm_label_fgs_data_sync,
        Manifest.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK to R.string.perm_label_fgs_media,
        Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE to R.string.perm_label_fgs_special,
        Manifest.permission.VIBRATE to R.string.perm_label_vibrate,
        Manifest.permission.WAKE_LOCK to R.string.perm_label_wake_lock,
        Manifest.permission.RECEIVE_BOOT_COMPLETED to R.string.perm_label_boot_completed,
        Manifest.permission.USE_BIOMETRIC to R.string.perm_label_biometric,
        Manifest.permission.NFC to R.string.perm_label_nfc,
        Manifest.permission.SET_WALLPAPER to R.string.perm_label_set_wallpaper,
        Manifest.permission.QUERY_ALL_PACKAGES to R.string.perm_label_query_all_packages,
        Manifest.permission.WRITE_EXTERNAL_STORAGE to R.string.perm_label_write_external_storage,
        "android.permission.POST_PROMOTED_NOTIFICATIONS" to R.string.perm_label_promoted_notifications,
        "com.termux.permission.RUN_COMMAND" to R.string.perm_label_termux_cmd,
        "moe.shizuku.manager.permission.API_V23" to R.string.perm_label_shizuku,
        "wo.yao.keyboard.permission.AGENT_KEYBOARD_API" to R.string.perm_label_keyboard_api,
        "dev.patrickgold.florisboard.permission.AGENT_KEYBOARD_API" to R.string.perm_label_keyboard_api,
        "dev.patrickgold.florisboard.beta.permission.AGENT_KEYBOARD_API" to R.string.perm_label_keyboard_api,
        Manifest.permission.POST_NOTIFICATIONS to R.string.perm_post_notifications_label,
    )

    private val DESCRIPTIONS: Map<String, Int> = mapOf(
        Manifest.permission.CAMERA to R.string.perm_desc_camera,
        Manifest.permission.RECORD_AUDIO to R.string.perm_desc_mic,
        Manifest.permission.READ_PHONE_STATE to R.string.perm_desc_phone_state,
        Manifest.permission.ACCESS_FINE_LOCATION to R.string.perm_desc_fine_location,
        Manifest.permission.ACCESS_COARSE_LOCATION to R.string.perm_desc_coarse_location,
        Manifest.permission.ACCESS_BACKGROUND_LOCATION to R.string.perm_desc_background_location,
        Manifest.permission.READ_CONTACTS to R.string.perm_desc_contacts,
        Manifest.permission.READ_CALL_LOG to R.string.perm_desc_call_log,
        Manifest.permission.READ_SMS to R.string.perm_desc_sms,
        Manifest.permission.SEND_SMS to R.string.perm_desc_send_sms,
        Manifest.permission.ACCESS_LOCAL_NETWORK to R.string.perm_desc_local_network,
        Manifest.permission.BLUETOOTH_CONNECT to R.string.perm_desc_bluetooth_connect,
        Manifest.permission.NEARBY_WIFI_DEVICES to R.string.perm_desc_nearby_wifi,
        Manifest.permission.READ_CALENDAR to R.string.perm_desc_read_calendar,
        Manifest.permission.WRITE_CALENDAR to R.string.perm_desc_write_calendar,
        Manifest.permission.INTERNET to R.string.perm_desc_internet,
        Manifest.permission.ACCESS_NETWORK_STATE to R.string.perm_desc_network_state,
        Manifest.permission.ACCESS_WIFI_STATE to R.string.perm_desc_wifi_state,
        Manifest.permission.CHANGE_WIFI_MULTICAST_STATE to R.string.perm_desc_wifi_multicast,
        Manifest.permission.FOREGROUND_SERVICE to R.string.perm_desc_foreground_service,
        Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC to R.string.perm_desc_fgs_data_sync,
        Manifest.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK to R.string.perm_desc_fgs_media,
        Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE to R.string.perm_desc_fgs_special,
        Manifest.permission.VIBRATE to R.string.perm_desc_vibrate,
        Manifest.permission.WAKE_LOCK to R.string.perm_desc_wake_lock,
        Manifest.permission.RECEIVE_BOOT_COMPLETED to R.string.perm_desc_boot_completed,
        Manifest.permission.USE_BIOMETRIC to R.string.perm_desc_biometric,
        Manifest.permission.NFC to R.string.perm_desc_nfc,
        Manifest.permission.SET_WALLPAPER to R.string.perm_desc_set_wallpaper,
        Manifest.permission.QUERY_ALL_PACKAGES to R.string.perm_desc_query_all_packages,
        Manifest.permission.WRITE_EXTERNAL_STORAGE to R.string.perm_desc_write_external_storage,
        "android.permission.POST_PROMOTED_NOTIFICATIONS" to R.string.perm_desc_promoted_notifications,
        "com.termux.permission.RUN_COMMAND" to R.string.perm_desc_termux_cmd,
        "moe.shizuku.manager.permission.API_V23" to R.string.perm_desc_shizuku,
        "wo.yao.keyboard.permission.AGENT_KEYBOARD_API" to R.string.perm_desc_keyboard_api,
        "dev.patrickgold.florisboard.permission.AGENT_KEYBOARD_API" to R.string.perm_desc_keyboard_api,
        "dev.patrickgold.florisboard.beta.permission.AGENT_KEYBOARD_API" to R.string.perm_desc_keyboard_api,
    )

    private fun labelOrHumanize(perm: String, context: Context): String =
        LABELS[perm]?.let { context.getString(it) }
            ?: if (isBindServicePerm(perm)) {
                context.getString(R.string.perm_label_bind_service)
            } else {
                humanize(perm)
            }

    private fun describeRuntime(perm: String, context: Context): String =
        DESCRIPTIONS[perm]?.let { context.getString(it) }
            ?: if (isBindServicePerm(perm)) {
                context.getString(R.string.perm_desc_bind_service)
            } else {
                context.getString(R.string.perm_desc_fallback)
            }

    /** e.g. BIND_ACCESSIBILITY_SERVICE-style perms from merged library manifests. */
    private fun isBindServicePerm(perm: String): Boolean =
        perm.substringAfterLast('.').startsWith("BIND_")

    internal fun descriptionResOrNull(perm: String): Int? = DESCRIPTIONS[perm]

    private fun humanize(perm: String): String {
        val tail = perm.substringAfterLast('.')
        return tail.lowercase().split('_').joinToString(" ") {
            it.replaceFirstChar { c -> c.uppercase() }
        }
    }
}

private fun specialRow(
    context: Context,
    perm: String,
    labelRes: Int,
    descRes: Int,
    status: PermissionInventory.Status,
    intent: Intent,
) = PermissionInventory.Row(
    id = perm,
    label = context.getString(labelRes),
    description = context.getString(descRes),
    status = status,
    group = PermissionInventory.Group.SpecialAccess,
    grant = PermissionInventory.GrantAction.SystemSettings(intent),
)

private fun specialAccessRow(context: Context, perm: String, pm: PackageManager, pkgUri: Uri): PermissionInventory.Row? {
    // Special-access permissions are not runtime permissions. Their actual state comes
    // from AppOps or the matching Settings API, never checkSelfPermission().
    when (perm) {
        Manifest.permission.SYSTEM_ALERT_WINDOW -> {
            val status = runCatching { statusFromBoolean(Settings.canDrawOverlays(context)) }
                .getOrDefault(PermissionInventory.Status.UNKNOWN)
            return PermissionInventory.Row(
                id = perm,
                label = context.getString(R.string.perm_float_window_label),
                description = context.getString(R.string.perm_float_window_desc),
                status = status,
                group = PermissionInventory.Group.SpecialAccess,
                grant = PermissionInventory.GrantAction.SystemSettings(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri)
                ),
            )
        }
        Manifest.permission.WRITE_SETTINGS -> {
            val status = runCatching { statusFromBoolean(Settings.System.canWrite(context)) }
                .getOrDefault(PermissionInventory.Status.UNKNOWN)
            return PermissionInventory.Row(
                id = perm,
                label = context.getString(R.string.perm_write_settings_label),
                description = context.getString(R.string.perm_write_settings_desc),
                status = status,
                group = PermissionInventory.Group.SpecialAccess,
                grant = PermissionInventory.GrantAction.SystemSettings(
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkgUri)
                ),
            )
        }
        Manifest.permission.ACCESS_NOTIFICATION_POLICY -> {
            val nm = context.getSystemService(NotificationManager::class.java)
            val status = runCatching { statusFromBoolean(nm?.isNotificationPolicyAccessGranted) }
                .getOrDefault(PermissionInventory.Status.UNKNOWN)
            return PermissionInventory.Row(
                id = perm,
                label = context.getString(R.string.perm_notification_policy_label),
                description = context.getString(R.string.perm_notification_policy_desc),
                status = status,
                group = PermissionInventory.Group.SpecialAccess,
                grant = PermissionInventory.GrantAction.SystemSettings(
                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                ),
            )
        }
        Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS -> {
            val pwm = context.getSystemService(PowerManager::class.java)
            val status = runCatching {
                statusFromBoolean(pwm?.isIgnoringBatteryOptimizations(context.packageName))
            }.getOrDefault(PermissionInventory.Status.UNKNOWN)
            return PermissionInventory.Row(
                id = perm,
                label = context.getString(R.string.perm_battery_label),
                description = context.getString(R.string.perm_battery_desc),
                status = status,
                group = PermissionInventory.Group.SpecialAccess,
                // ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS pops a system dialog asking
                // for the exemption directly — better UX than the long settings list.
                grant = PermissionInventory.GrantAction.SystemSettings(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                ),
            )
        }
        Manifest.permission.PACKAGE_USAGE_STATS -> return specialRow(
            context, perm, R.string.perm_usage_stats_label, R.string.perm_usage_stats_desc,
            usageStatsStatus(context), Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
        )
        Manifest.permission.MANAGE_EXTERNAL_STORAGE -> return specialRow(
            context, perm, R.string.perm_all_files_label, R.string.perm_all_files_desc,
            allFilesAccessStatus(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkgUri)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
            },
        )
        Manifest.permission.REQUEST_INSTALL_PACKAGES -> return specialRow(
            context, perm, R.string.perm_install_unknown_apps_label,
            R.string.perm_install_unknown_apps_desc,
            runCatching { statusFromBoolean(pm.canRequestPackageInstalls()) }
                .getOrDefault(PermissionInventory.Status.UNKNOWN),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri),
        )
        Manifest.permission.POST_NOTIFICATIONS -> {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(context, perm) ==
                    PackageManager.PERMISSION_GRANTED
                PermissionInventory.Row(
                    id = perm,
                    label = context.getString(R.string.perm_post_notifications_label),
                    description = context.getString(R.string.perm_post_notifications_desc),
                    status = if (granted) PermissionInventory.Status.GRANTED else PermissionInventory.Status.DENIED,
                    group = PermissionInventory.Group.Runtime,
                    grant = PermissionInventory.GrantAction.Runtime(perm),
                )
            } else {
                autoRow(perm, "Post notifications", context)
            }
        }
        else -> return null
    }
}

private fun autoRow(perm: String, label: String, context: Context) = PermissionInventory.Row(
    id = perm,
    label = label,
    description = PermissionInventory.descriptionResOrNull(perm)?.let {
        context.getString(it) + " " + context.getString(R.string.perm_auto_granted_desc)
    } ?: context.getString(R.string.perm_auto_granted_desc),
    status = PermissionInventory.Status.AUTO_GRANTED,
    group = PermissionInventory.Group.AutoGranted,
    grant = PermissionInventory.GrantAction.None,
)


/** Pure state conversion kept separate so tests need no real user/system permissions. */
internal fun statusFromBoolean(granted: Boolean?): PermissionInventory.Status = when (granted) {
    true -> PermissionInventory.Status.GRANTED
    false -> PermissionInventory.Status.DENIED
    null -> PermissionInventory.Status.UNKNOWN
}

/** MODE_DEFAULT/ignored/errored are not user grants for special-access permissions. */
internal fun statusFromAppOpMode(mode: Int?): PermissionInventory.Status = when {
    mode == null -> PermissionInventory.Status.UNKNOWN
    mode == AppOpsManager.MODE_ALLOWED -> PermissionInventory.Status.GRANTED
    else -> PermissionInventory.Status.DENIED
}

private fun allFilesAccessStatus(): PermissionInventory.Status = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        statusFromBoolean(Environment.isExternalStorageManager())
    } else {
        PermissionInventory.Status.UNKNOWN
    }
}.getOrDefault(PermissionInventory.Status.UNKNOWN)

private fun usageStatsStatus(context: Context): PermissionInventory.Status = runCatching {
    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        ?: return@runCatching PermissionInventory.Status.UNKNOWN
    val uid = context.applicationInfo.uid
    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, context.packageName)
    } else {
        appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, uid, context.packageName)
    }
    statusFromAppOpMode(mode)
}.getOrDefault(PermissionInventory.Status.UNKNOWN)

/** API 28 前的等价提取：基础保护级别是 protectionLevel 的低位掩码部分。 */
internal fun protectionBaseFromLevel(protectionLevel: Int): Int =
    protectionLevel and PermissionInfo.PROTECTION_MASK_BASE

private fun String.toUri(): Uri = Uri.parse(this)
