package me.rerere.rikkahub.ui.pages.assistant.detail

import me.rerere.rikkahub.ui.context.rememberSafeLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import me.rerere.rikkahub.data.ai.tools.LocalToolPresets
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Activity01
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.hugeicons.stroke.Archive02
import me.rerere.hugeicons.stroke.Bash
import me.rerere.hugeicons.stroke.Bug01
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.Call02
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.ChartLineData01
import me.rerere.hugeicons.stroke.ClipboardPaste
import me.rerere.hugeicons.stroke.Clock01
import me.rerere.hugeicons.stroke.Clock02
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.CoinsDollar
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Contact
import me.rerere.hugeicons.stroke.Cpu
import me.rerere.hugeicons.stroke.CursorPointer01
import me.rerere.hugeicons.stroke.Database01
import me.rerere.hugeicons.stroke.CheckList
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.File01
import me.rerere.hugeicons.stroke.FingerPrint
import me.rerere.hugeicons.stroke.Flash
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Folder02
import me.rerere.hugeicons.stroke.GlobalSearch
import me.rerere.hugeicons.stroke.Globe
import me.rerere.hugeicons.stroke.Grid
import me.rerere.hugeicons.stroke.Image01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.ImageAdd01
import me.rerere.hugeicons.stroke.JavaScript
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.Key02
import me.rerere.hugeicons.stroke.Keyboard
import me.rerere.hugeicons.stroke.Link01
import me.rerere.hugeicons.stroke.Location01
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Message02
import me.rerere.hugeicons.stroke.MessageQuestion
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.Notification01
import me.rerere.hugeicons.stroke.Notification02
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Rocket01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.SecurityCheck
import me.rerere.hugeicons.stroke.Sent
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.SmartPhone02
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Sun03
import me.rerere.hugeicons.stroke.Tap01
import me.rerere.hugeicons.stroke.Telegram
import me.rerere.hugeicons.stroke.Tools
import me.rerere.hugeicons.stroke.Voice
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.VolumeLow
import me.rerere.hugeicons.stroke.Wifi01
import me.rerere.hugeicons.stroke.WorkflowCircle01
import android.content.Context
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.keyboard.KeyboardCompanion
import me.rerere.rikkahub.data.keyboard.KeyboardGuideAction
import me.rerere.rikkahub.data.keyboard.KeyboardModePreferences
import me.rerere.rikkahub.data.keyboard.KeyboardProbe
import me.rerere.rikkahub.data.keyboard.KeyboardUpdateStatus
import me.rerere.rikkahub.data.keyboard.KeyboardVariant
import me.rerere.rikkahub.data.keyboard.keyboardReleasePageUrl
import me.rerere.rikkahub.data.keyboard.pickKeyboardCompanionAsset
import me.rerere.rikkahub.data.keyboard.resolveKeyboardGuideAction
import me.rerere.rikkahub.data.keyboard.resolveKeyboardUpdate
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.UpdateChecker
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.ai.tools.local.TermuxIntegration
import me.rerere.rikkahub.ui.components.message.tools.ToolIconColor
import me.rerere.rikkahub.ui.components.message.tools.resolve
import me.rerere.rikkahub.ui.components.ui.CardGroupIcon
import me.rerere.rikkahub.ui.components.ui.CardGroupScope
import me.rerere.rikkahub.ui.context.LocalToaster

/** 配套键盘四态：装没装、签名权限授予没、是不是当前输入法，三维缺一不可（#41）。 */
internal enum class KeyboardCompanionStatus {
    NOT_INSTALLED,

    /** 配套包名已检出但证书与本应用不一致，疑似冒充，单列明示。 */
    CERT_MISMATCH,
    SIGNATURE_INCOMPATIBLE,
    NOT_ACTIVE_IME,

    /** 后台模式已启用未设默认：连接与设置可用，文本输入不可用。 */
    BACKGROUND_READY,
    READY,
}

internal fun resolveKeyboardCompanionStatus(
    installed: Boolean,
    permissionGranted: Boolean,
    isActiveIme: Boolean,
    certMismatch: Boolean = false,
    foregroundMode: Boolean = true,
    enabledAsIme: Boolean = false,
): KeyboardCompanionStatus = when {
    !installed -> KeyboardCompanionStatus.NOT_INSTALLED
    // 证书不符是根因且涉及冒充风险，优先于其它状态明示
    certMismatch -> KeyboardCompanionStatus.CERT_MISMATCH
    // 签名不兼容是根因，优先于未设为当前输入法提示，否则用户切了输入法仍绑不上
    !permissionGranted -> KeyboardCompanionStatus.SIGNATURE_INCOMPATIBLE
    isActiveIme -> KeyboardCompanionStatus.READY
    // 后台模式只要求启用：已启用即就绪，不催设为默认输入法
    !foregroundMode && enabledAsIme -> KeyboardCompanionStatus.BACKGROUND_READY
    else -> KeyboardCompanionStatus.NOT_ACTIVE_IME
}

/** 检出款式的展示名，状态文案据此区分「可用」与「已检出但签名不兼容」。 */
@Composable
private fun keyboardVariantLabel(variant: KeyboardVariant): String = stringResource(
    when (variant) {
        KeyboardVariant.COMPANION ->
            R.string.assistant_page_local_tools_keyboard_variant_companion
        KeyboardVariant.AGENT_KEYBOARD ->
            R.string.assistant_page_local_tools_keyboard_variant_agent
        KeyboardVariant.FLORISBOARD_PREVIEW ->
            R.string.assistant_page_local_tools_keyboard_variant_preview
    },
)

/** 探测选中的键盘目标，回到前台时刷新（装完/切换回来状态即更新）。 */
@Composable
internal fun rememberKeyboardProbe(): KeyboardProbe? {
    val ctx = LocalContext.current
    var resumeTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) resumeTick++
            }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    return remember(resumeTick) {
        KeyboardCompanion.select(KeyboardCompanion.probeAll(ctx))
    }
}

/**
 * 键盘卡片 supporting 区的状态行（圆点 + 状态文案）。模式开关、共存说明
 * 等详情放卡片下方全宽区（[KeyboardStatusDetails]），不挤在 supporting
 * 中列里，否则模式开关与主开关不在同一右列、说明文案被挤成窄列。
 */
@Composable
internal fun KeyboardStatusLine() {
    val selected = rememberKeyboardProbe()
    val modePreferences = org.koin.compose.koinInject<KeyboardModePreferences>()
    val foregroundMode by modePreferences.foregroundFlow()
        .collectAsStateWithLifecycle(initialValue = false)
    val status = resolveKeyboardCompanionStatus(
        installed = selected != null,
        // 可用维度含同签名/白名单放行：检出但不可用一律明示签名不兼容，不报可用
        permissionGranted = selected?.usable == true,
        isActiveIme = selected?.activeIme == true,
        certMismatch = selected?.certMismatch == true,
        foregroundMode = foregroundMode,
        enabledAsIme = selected?.enabledAsIme == true,
    )
    val variantLabel = selected?.let { keyboardVariantLabel(it.target.variant) }.orEmpty()

    val (dotColor, label) =
        when (status) {
            KeyboardCompanionStatus.NOT_INSTALLED -> {
                androidx.compose.ui.graphics
                    .Color(0xFFEF4444) to
                    stringResource(R.string.assistant_page_local_tools_keyboard_status_not_installed)
            }

            KeyboardCompanionStatus.CERT_MISMATCH -> {
                androidx.compose.ui.graphics
                    .Color(0xFFEF4444) to
                    stringResource(
                        R.string.assistant_page_local_tools_keyboard_status_cert_mismatch,
                        variantLabel,
                    )
            }

            KeyboardCompanionStatus.SIGNATURE_INCOMPATIBLE -> {
                androidx.compose.ui.graphics
                    .Color(0xFFEF4444) to
                    stringResource(
                        R.string.assistant_page_local_tools_keyboard_status_signature_incompatible,
                        variantLabel,
                    )
            }

            KeyboardCompanionStatus.NOT_ACTIVE_IME -> {
                androidx.compose.ui.graphics
                    .Color(0xFFF59E0B) to
                    stringResource(
                        R.string.assistant_page_local_tools_keyboard_status_installed,
                        variantLabel,
                    )
            }

            KeyboardCompanionStatus.BACKGROUND_READY -> {
                androidx.compose.ui.graphics
                    .Color(0xFF22C55E) to
                    stringResource(
                        R.string
                            .assistant_page_local_tools_keyboard_status_background_ready,
                        variantLabel,
                    )
            }

            KeyboardCompanionStatus.READY -> {
                androidx.compose.ui.graphics
                    .Color(0xFF22C55E) to
                    stringResource(
                        R.string.assistant_page_local_tools_keyboard_status_ready,
                        variantLabel,
                    )
            }
        }

    androidx.compose.foundation.layout.Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        androidx.compose.foundation.Canvas(modifier = Modifier.size(10.dp)) {
            drawCircle(color = dotColor)
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 键盘卡片下方全宽详情区：引导按钮、模式开关、共存说明、版本更新。 */
@Composable
internal fun KeyboardStatusDetails() {
    val selected = rememberKeyboardProbe()
    val modePreferences = org.koin.compose.koinInject<KeyboardModePreferences>()
    val foregroundMode by modePreferences.foregroundFlow()
        .collectAsStateWithLifecycle(initialValue = false)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        KeyboardGuideButton(selected, foregroundMode)
        KeyboardModeRow(selected, foregroundMode, modePreferences)
        KeyboardCoexistNote(selected, foregroundMode)
        KeyboardVersionUpdateRow(selected)
    }
}

/**
 * 已装配套键盘的版本与更新检查：版本来自 PackageManager，最新版复用更新
 * 检查的同发行版附件（附件名含 keyboard），有新版给下载按钮，无新版 /
 * 检查失败 / 发行版无键盘附件都明示，不静默。未装配套键盘时状态行与
 * 引导按钮已明示，这里不重复。
 */
@Composable
internal fun KeyboardVersionUpdateRow(selected: KeyboardProbe?) {
    if (selected?.target?.variant != KeyboardVariant.COMPANION) return
    val installedVersion = selected.installedVersionName
    val ctx = LocalContext.current
    val updateChecker = org.koin.compose.koinInject<UpdateChecker>()
    val updateState by updateChecker.updateState.collectAsStateWithLifecycle()

    if (!installedVersion.isNullOrBlank()) {
        Text(
            text = stringResource(
                R.string.assistant_page_local_tools_keyboard_version_installed,
                installedVersion,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    when (val state = updateState) {
        is UiState.Loading, is UiState.Idle -> Text(
            text = stringResource(
                R.string.assistant_page_local_tools_keyboard_update_checking,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        is UiState.Error -> Text(
            text = stringResource(
                R.string.assistant_page_local_tools_keyboard_update_check_failed,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )

        is UiState.Success -> {
            val check = resolveKeyboardUpdate(
                installedVersion = installedVersion,
                releaseVersion = state.data.version,
                downloads = state.data.downloads,
            )
            when (check.status) {
                KeyboardUpdateStatus.UPDATE_AVAILABLE -> {
                    Text(
                        text = stringResource(
                            R.string.assistant_page_local_tools_keyboard_update_available,
                            check.latestVersion,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    check.asset?.let { asset ->
                        TextButton(
                            onClick = { updateChecker.downloadUpdate(ctx, asset) },
                        ) {
                            Text(
                                stringResource(
                                    R.string
                                        .assistant_page_local_tools_keyboard_update_download,
                                ),
                            )
                        }
                    }
                }

                KeyboardUpdateStatus.UP_TO_DATE -> Text(
                    text = stringResource(
                        R.string.assistant_page_local_tools_keyboard_update_up_to_date,
                        check.latestVersion,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                KeyboardUpdateStatus.NO_ASSET -> Text(
                    text = stringResource(
                        R.string.assistant_page_local_tools_keyboard_update_no_asset,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )

                // 未装已由状态行明示，这里不重复
                KeyboardUpdateStatus.NOT_INSTALLED -> Unit
            }
        }
    }
}

/**
 * 一键引导按钮：未安装/签名不兼容给同发行版配套键盘下载入口，
 * 已安装未启用跳系统输入法设置，未设当前弹出切换面板，就绪时不显示。
 * 下载入口复用更新检查的发行附件列表，挑不到键盘附件时打开发行页。
 */
@Composable
internal fun KeyboardGuideButton(
    selected: KeyboardProbe?,
    foregroundMode: Boolean = true,
) {
    val action = resolveKeyboardGuideAction(selected, foregroundMode)
    if (action == KeyboardGuideAction.NONE) return
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val updateChecker = org.koin.compose.koinInject<UpdateChecker>()
    val guideFailedText =
        stringResource(R.string.assistant_page_local_tools_keyboard_guide_failed)
    val label = stringResource(
        when (action) {
            KeyboardGuideAction.DOWNLOAD_COMPANION ->
                R.string.assistant_page_local_tools_keyboard_guide_download
            KeyboardGuideAction.OPEN_IME_SETTINGS ->
                R.string.assistant_page_local_tools_keyboard_guide_enable
            KeyboardGuideAction.SHOW_IME_PICKER ->
                R.string.assistant_page_local_tools_keyboard_guide_switch
            KeyboardGuideAction.NONE ->
                R.string.assistant_page_local_tools_keyboard_guide_download
        },
    )
    TextButton(
        onClick = {
            when (action) {
                KeyboardGuideAction.DOWNLOAD_COMPANION -> {
                    val downloads =
                        (updateChecker.updateState.value as? UiState.Success)
                            ?.data?.downloads.orEmpty()
                    val asset = pickKeyboardCompanionAsset(downloads)
                    if (asset != null) {
                        updateChecker.downloadUpdate(ctx, asset)
                    } else {
                        ctx.openUrl(keyboardReleasePageUrl(BuildConfig.UPDATE_API_URL))
                    }
                }

                KeyboardGuideAction.OPEN_IME_SETTINGS -> {
                    val opened = runCatching {
                        ctx.startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS,
                            ),
                        )
                    }.isSuccess
                    if (!opened) toaster.show(guideFailedText, type = ToastType.Error)
                }

                KeyboardGuideAction.SHOW_IME_PICKER -> {
                    if (!showImePicker(ctx)) {
                        toaster.show(guideFailedText, type = ToastType.Error)
                    }
                }

                KeyboardGuideAction.NONE -> Unit
            }
        },
    ) {
        Text(label)
    }
}

/** 弹出系统输入法切换面板；失败返回 false，调用方明示，不静默。 */
private fun showImePicker(ctx: Context): Boolean = runCatching {
    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE)
        as android.view.inputmethod.InputMethodManager
    imm.showInputMethodPicker()
}.isSuccess

/**
 * 共存说明与常驻入口：系统同一时间只有一个默认输入法，配套键盘与主用
 * 输入法轮流使用。就绪时引导按钮隐藏，这里补「切换输入法」方便切回
 * 主用输入法（未就绪时引导按钮已是切换入口，不重复出两个按钮）；
 * 已装配套键盘时另给连接状态页入口（状态页不占桌面图标，从这里进）。
 */
@Composable
internal fun KeyboardCoexistNote(
    selected: KeyboardProbe?,
    foregroundMode: Boolean = true,
) {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val guideFailedText =
        stringResource(R.string.assistant_page_local_tools_keyboard_guide_failed)
    Text(
        text = stringResource(
            R.string.assistant_page_local_tools_keyboard_coexist_note,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (resolveKeyboardGuideAction(selected, foregroundMode) ==
        KeyboardGuideAction.NONE
    ) {
        TextButton(
            onClick = {
                if (!showImePicker(ctx)) {
                    toaster.show(guideFailedText, type = ToastType.Error)
                }
            },
        ) {
            Text(
                stringResource(
                    R.string.assistant_page_local_tools_keyboard_guide_switch,
                ),
            )
        }
    }
    if (selected?.target?.variant == KeyboardVariant.COMPANION) {
        TextButton(
            onClick = {
                val opened = runCatching {
                    ctx.startActivity(
                        android.content.Intent().setClassName(
                            selected.target.packageName,
                            "dev.patrickgold.florisboard.api.ApiStatusActivity",
                        ),
                    )
                }.isSuccess
                if (!opened) toaster.show(guideFailedText, type = ToastType.Error)
            },
        ) {
            Text(
                stringResource(
                    R.string.assistant_page_local_tools_keyboard_open_status,
                ),
            )
        }
    }
}

/**
 * 前台/后台使用模式开关：开为前台（设为默认输入法正常打字），关为
 * 后台（只启用不设默认，主用输入法继续打字，文本输入类明确不可用）。
 * 系统不允许应用代设默认输入法，切换时弹出系统切换面板由用户选定。
 */
@Composable
internal fun KeyboardModeRow(
    selected: KeyboardProbe?,
    foregroundMode: Boolean,
    modePreferences: KeyboardModePreferences,
) {
    if (selected?.usable != true) return
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val guideFailedText =
        stringResource(R.string.assistant_page_local_tools_keyboard_guide_failed)
    // 标题 + 开关一行，开关右对齐与卡片主开关同列；说明文案在下方全宽
    // 分段，不与开关同行挤成窄列。
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    R.string
                        .assistant_page_local_tools_keyboard_mode_foreground_title,
                ),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = foregroundMode,
                onCheckedChange = { foreground ->
                    scope.launch { modePreferences.setForeground(foreground) }
                    if (!showImePicker(ctx)) {
                        toaster.show(guideFailedText, type = ToastType.Error)
                    }
                },
            )
        }
        Text(
            text = stringResource(
                R.string
                    .assistant_page_local_tools_keyboard_mode_foreground_desc,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun PermissionedSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    requiredRuntimePerms: List<String> = emptyList(),
    requiresWriteSettings: Boolean = false,
    requiresDndAccess: Boolean = false,
    requiresAccessibilityService: Boolean = false,
    requiresNotificationListener: Boolean = false,
    requiresAllFilesAccess: Boolean = false,
    enabled: Boolean = true,
    testTag: String? = null,
) {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val deniedToastFmt = stringResource(R.string.assistant_page_local_tools_perm_denied_toast)
    val permWriteSettingsLabel = stringResource(R.string.assistant_page_local_tools_perm_write_settings)
    val permDndLabel = stringResource(R.string.assistant_page_local_tools_perm_dnd_access)
    val permAccessibilityLabel = stringResource(R.string.assistant_page_local_tools_perm_accessibility_service)
    val permNotificationLabel = stringResource(R.string.assistant_page_local_tools_perm_notification_access)
    val permAllFilesLabel = stringResource(R.string.assistant_page_local_tools_perm_all_files_access)

    var showDialog by remember { mutableStateOf(false) }
    var pendingSpecialResume by remember { mutableStateOf(false) }
    var resumeTrigger by remember { mutableStateOf(0) }

    val runtimePermLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions(),
        ) { results ->
            val denied = results.filter { !it.value }.keys
            if (denied.isEmpty()) {
                onCheckedChange(true)
            } else {
                toaster.show(
                    message = String.format(deniedToastFmt, denied.joinToString(", ")),
                    type = ToastType.Error,
                )
            }
        }

    val specialPermLauncher =
        rememberSafeLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult(),
        ) {
        }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    resumeTrigger++
                    if (pendingSpecialResume) {
                        val granted =
                            when {
                                requiresWriteSettings -> PermissionHelper.hasWriteSettings(ctx)
                                requiresDndAccess -> PermissionHelper.hasDndAccess(ctx)
                                requiresAccessibilityService -> PermissionHelper.hasAccessibilityService(ctx)
                                requiresNotificationListener -> PermissionHelper.hasNotificationListener(ctx)
                                requiresAllFilesAccess -> PermissionHelper.hasAllFilesAccess(ctx)
                                else -> false
                            }
                        pendingSpecialResume = false
                        if (granted) {
                            onCheckedChange(true)
                        } else {
                            val name =
                                when {
                                    requiresWriteSettings -> permWriteSettingsLabel
                                    requiresDndAccess -> permDndLabel
                                    requiresAccessibilityService -> permAccessibilityLabel
                                    requiresNotificationListener -> permNotificationLabel
                                    requiresAllFilesAccess -> permAllFilesLabel
                                    else -> ""
                                }
                            toaster.show(
                                message = String.format(deniedToastFmt, name),
                                type = ToastType.Error,
                            )
                        }
                    }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    fun requestPermission() {
        when {
            requiresNotificationListener -> {
                if (PermissionHelper.hasNotificationListener(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresAccessibilityService -> {
                if (PermissionHelper.hasAccessibilityService(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresWriteSettings -> {
                if (PermissionHelper.hasWriteSettings(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresDndAccess -> {
                if (PermissionHelper.hasDndAccess(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiresAllFilesAccess -> {
                if (PermissionHelper.hasAllFilesAccess(ctx)) {
                    onCheckedChange(true)
                } else {
                    showDialog = true
                }
            }

            requiredRuntimePerms.isNotEmpty() -> {
                if (PermissionHelper.hasRuntime(ctx, requiredRuntimePerms)) {
                    onCheckedChange(true)
                } else {
                    runtimePermLauncher.launch(requiredRuntimePerms.toTypedArray())
                }
            }

            else -> {
                onCheckedChange(true)
            }
        }
    }

    val permsKey = remember(requiredRuntimePerms) { requiredRuntimePerms.joinToString(",") }
    val permissionMissing =
        remember(
            checked,
            resumeTrigger,
            permsKey,
            requiresWriteSettings,
            requiresDndAccess,
            requiresAccessibilityService,
            requiresNotificationListener,
            requiresAllFilesAccess,
        ) {
            checked &&
                when {
                    requiredRuntimePerms.isNotEmpty() -> !PermissionHelper.hasRuntime(ctx, requiredRuntimePerms)
                    requiresWriteSettings -> !PermissionHelper.hasWriteSettings(ctx)
                    requiresDndAccess -> !PermissionHelper.hasDndAccess(ctx)
                    requiresAccessibilityService -> !PermissionHelper.hasAccessibilityService(ctx)
                    requiresNotificationListener -> !PermissionHelper.hasNotificationListener(ctx)
                    requiresAllFilesAccess -> !PermissionHelper.hasAllFilesAccess(ctx)
                    else -> false
                }
        }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            title = {
                Text(stringResource(R.string.assistant_page_local_tools_perm_special_dialog_title))
            },
            text = {
                Text(stringResource(R.string.assistant_page_local_tools_perm_special_dialog_message))
            },
            confirmButton = {
                TextButton(onClick = {
                    showDialog = false
                    val intent =
                        when {
                            requiresWriteSettings -> PermissionHelper.writeSettingsIntent(ctx)
                            requiresDndAccess -> PermissionHelper.dndAccessIntent(ctx)
                            requiresAccessibilityService -> PermissionHelper.accessibilitySettingsIntent()
                            requiresNotificationListener -> PermissionHelper.notificationListenerSettingsIntent()
                            requiresAllFilesAccess -> PermissionHelper.allFilesAccessIntent(ctx)
                            else -> null
                        }
                    if (intent != null) {
                        pendingSpecialResume = true
                        specialPermLauncher.launch(intent)
                    }
                }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    Column(horizontalAlignment = Alignment.End) {
        Switch(
            checked = checked,
            enabled = enabled,
            modifier = if (testTag != null) Modifier.testTag(testTag) else Modifier,
            onCheckedChange = { newChecked ->
                if (!newChecked) {
                    onCheckedChange(false)
                    return@Switch
                }
                requestPermission()
            },
        )
        if (permissionMissing) {
            Text(
                text = stringResource(R.string.assistant_page_local_tools_perm_needed),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.clickable { requestPermission() },
            )
        }
    }
}

@Composable
internal fun TermuxStatusRowSubtitle(enabled: Boolean) {
    val ctx = LocalContext.current
    val toaster = LocalToaster.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    var resumeTick by remember { mutableStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) resumeTick++
            }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val staticState = remember(resumeTick) { TermuxIntegration.state(ctx) }

    var verifying by remember { mutableStateOf(false) }
    var lastVerifyError by remember { mutableStateOf<String?>(null) }

    val lastVerifiedOkAt = remember(resumeTick) { TermuxIntegration.lastVerifiedOkAtMs }
    val verifiedRecently =
        lastVerifiedOkAt > 0 &&
            (System.currentTimeMillis() - lastVerifiedOkAt) < 60L * 60 * 1000

    val (dotColor, label) =
        when {
            staticState == TermuxIntegration.State.NOT_INSTALLED -> {
                androidx.compose.ui.graphics
                    .Color(0xFFEF4444) to
                    stringResource(R.string.assistant_page_local_tools_termux_status_not_installed)
            }

            staticState == TermuxIntegration.State.NO_PERMISSION -> {
                androidx.compose.ui.graphics
                    .Color(0xFFF59E0B) to
                    stringResource(R.string.assistant_page_local_tools_termux_status_no_permission)
            }

            verifiedRecently -> {
                androidx.compose.ui.graphics
                    .Color(0xFF22C55E) to
                    stringResource(R.string.assistant_page_local_tools_termux_status_ok)
            }

            lastVerifyError != null -> {
                androidx.compose.ui.graphics
                    .Color(0xFFEF4444) to (lastVerifyError ?: "")
            }

            else -> {
                androidx.compose.ui.graphics
                    .Color(0xFFEAB308) to
                    stringResource(R.string.assistant_page_local_tools_termux_status_untested)
            }
        }

    val verifyHint = stringResource(R.string.assistant_page_local_tools_termux_verify)
    val verifyingHint = stringResource(R.string.assistant_page_local_tools_termux_verifying)
    val verifyOkMsg = stringResource(R.string.assistant_page_local_tools_termux_verify_ok)
    val verifyPropsMissingMsg = stringResource(R.string.assistant_page_local_tools_termux_verify_props_missing)
    val verifyNoPermissionMsg = stringResource(R.string.assistant_page_local_tools_termux_verify_no_permission)
    val verifyNotInstalledMsg = stringResource(R.string.assistant_page_local_tools_termux_status_not_installed)
    val verifyUnexpectedFmt = stringResource(R.string.assistant_page_local_tools_termux_verify_unexpected)

    val canVerify = !verifying && enabled && staticState == TermuxIntegration.State.READY

    androidx.compose.foundation.layout.Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            Modifier
                .let {
                    if (canVerify) {
                        it.clickable {
                            if (verifying) return@clickable
                            verifying = true
                            lastVerifyError = null
                            scope.launch {
                                val result = TermuxIntegration.verify(ctx)
                                verifying = false
                                when (result) {
                                    TermuxIntegration.VerifyResult.Ok -> {
                                        TermuxIntegration.markVerifiedOk()
                                        resumeTick++
                                        toaster.show(
                                            verifyOkMsg,
                                        )
                                    }

                                    TermuxIntegration.VerifyResult.AllowExternalAppsMissing -> {
                                        TermuxIntegration.clearVerified()
                                        resumeTick++
                                        lastVerifyError = verifyPropsMissingMsg
                                        toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                                    }

                                    TermuxIntegration.VerifyResult.NoPermission -> {
                                        TermuxIntegration.clearVerified()
                                        resumeTick++
                                        lastVerifyError = verifyNoPermissionMsg
                                        toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                                    }

                                    TermuxIntegration.VerifyResult.NotInstalled -> {
                                        TermuxIntegration.clearVerified()
                                        resumeTick++
                                        lastVerifyError = verifyNotInstalledMsg
                                    }

                                    is TermuxIntegration.VerifyResult.UnexpectedOutput -> {
                                        TermuxIntegration.clearVerified()
                                        resumeTick++
                                        lastVerifyError =
                                            verifyUnexpectedFmt.format(result.stdout.take(60))
                                        toaster.show(lastVerifyError ?: "", type = ToastType.Error)
                                    }

                                    is TermuxIntegration.VerifyResult.OtherError -> {
                                        TermuxIntegration.clearVerified()
                                        resumeTick++
                                        lastVerifyError = result.message
                                        toaster.show(result.message, type = ToastType.Error)
                                    }
                                }
                            }
                        }
                    } else {
                        it
                    }
                },
    ) {
        androidx.compose.foundation.Canvas(
            modifier = Modifier.size(10.dp),
        ) {
            drawCircle(color = dotColor)
        }
        Text(
            text =
                if (verifying) {
                    verifyingHint
                } else if (canVerify && !verifiedRecently) {
                    "$label · $verifyHint"
                } else {
                    label
                },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

// 60 个本地工具枚举项一对一映射图标，分支数与密封类子类数一致
@Suppress("CyclomaticComplexMethod")
internal fun iconForLocalToolOption(option: LocalToolOption): ImageVector =
    when (option) {
        LocalToolOption.JavascriptEngine -> HugeIcons.JavaScript
        LocalToolOption.TimeInfo -> HugeIcons.Clock01
        LocalToolOption.Clipboard -> HugeIcons.ClipboardPaste
        LocalToolOption.Tts -> HugeIcons.VolumeHigh
        LocalToolOption.AskUser -> HugeIcons.MessageQuestion
        LocalToolOption.ScreenTime -> HugeIcons.SmartPhone01
        LocalToolOption.Diagnostics -> HugeIcons.Bug01
        LocalToolOption.ModelTesting -> HugeIcons.Activity01
        LocalToolOption.ProviderIcon -> HugeIcons.Image01
        LocalToolOption.AppIcon -> HugeIcons.ImageAdd01
        LocalToolOption.DeviceInfo -> HugeIcons.Cpu
        LocalToolOption.SystemIntents -> HugeIcons.Calendar03
        LocalToolOption.Toast -> HugeIcons.Message02
        LocalToolOption.Notification -> HugeIcons.Notification02
        LocalToolOption.Share -> HugeIcons.Share01
        LocalToolOption.ChartDisplay -> HugeIcons.ChartLineData01
        LocalToolOption.Location -> HugeIcons.Location01
        LocalToolOption.Contacts -> HugeIcons.Contact
        LocalToolOption.CallLog -> HugeIcons.Call02
        LocalToolOption.SmsInbox -> HugeIcons.Message01
        LocalToolOption.CameraPhoto -> HugeIcons.Camera01
        LocalToolOption.MicRecorder -> HugeIcons.Mic01
        LocalToolOption.SpeechToText -> HugeIcons.Voice
        LocalToolOption.Fingerprint -> HugeIcons.FingerPrint
        LocalToolOption.NotificationListener -> HugeIcons.Notification01
        LocalToolOption.Files -> HugeIcons.Folder01
        LocalToolOption.Download -> HugeIcons.Download04
        LocalToolOption.WriteTextFile -> HugeIcons.PencilEdit01
        LocalToolOption.ComposeSteps -> HugeIcons.CheckList
        LocalToolOption.MediaPlayer -> HugeIcons.Play
        LocalToolOption.MediaScanner -> HugeIcons.Search01
        LocalToolOption.Ssh -> HugeIcons.Connect
        LocalToolOption.TelegramBot -> HugeIcons.Telegram
        LocalToolOption.Browser -> HugeIcons.GlobalSearch
        LocalToolOption.WebFetch -> HugeIcons.Globe
        LocalToolOption.CronJobs -> HugeIcons.Clock02
        LocalToolOption.Workflows -> HugeIcons.WorkflowCircle01
        LocalToolOption.SubAgents -> HugeIcons.AiBrain01
        LocalToolOption.AcpSubagent -> HugeIcons.Robot01
        LocalToolOption.SkillImport -> HugeIcons.Sparkles
        LocalToolOption.JsSkills -> HugeIcons.Code
        LocalToolOption.McpControl -> HugeIcons.Link01
        LocalToolOption.ExternalAutomation -> HugeIcons.Rocket01
        LocalToolOption.Reliability -> HugeIcons.SecurityCheck
        LocalToolOption.CostGuards -> HugeIcons.CoinsDollar
        LocalToolOption.ScreenAutomation -> HugeIcons.CursorPointer01
        LocalToolOption.PhoneUse -> HugeIcons.Tap01
        LocalToolOption.AppLauncher -> HugeIcons.Grid
        LocalToolOption.Termux -> HugeIcons.ComputerTerminal01
        LocalToolOption.KeyboardControl -> HugeIcons.Keyboard
        LocalToolOption.Torch -> HugeIcons.Flash
        LocalToolOption.Vibrate -> HugeIcons.SmartPhone02
        LocalToolOption.Brightness -> HugeIcons.Sun03
        LocalToolOption.Volume -> HugeIcons.VolumeLow
        LocalToolOption.SmsSend -> HugeIcons.Sent
        LocalToolOption.Wallpaper -> HugeIcons.Image02
        LocalToolOption.Keystore -> HugeIcons.Key01
        LocalToolOption.Shizuku -> HugeIcons.Bash
        LocalToolOption.VaultTools -> HugeIcons.Database01
        LocalToolOption.VaultExportEnv -> HugeIcons.Key02
        LocalToolOption.Nfc -> HugeIcons.Wifi01
        LocalToolOption.ExternalStorage -> HugeIcons.Folder02
        LocalToolOption.Archive -> HugeIcons.Archive02
        LocalToolOption.AppBackup -> HugeIcons.File01
    }

/**
 * 60 个本地工具枚举项一对一映射图标颜色（家族色组），与 [iconForLocalToolOption] 并列。
 *
 * 未选中态用家族色，选中态保持 onPrimaryContainer（见 [ToolOptionGroupIcon]）。
 * 色组是语义键，解析到 ExtendColors 的对应档位（见 ToolIconColor.resolve）。
 * when 按色组归并（每组一行一个选项），分支数 7，复杂度在阈值内，不需要 Suppress。
 */
internal fun colorForLocalToolOption(option: LocalToolOption): ToolIconColor =
    when (option) {
        LocalToolOption.TelegramBot,
        LocalToolOption.Toast,
        LocalToolOption.Notification,
        LocalToolOption.NotificationListener,
        LocalToolOption.Contacts,
        LocalToolOption.CallLog,
        LocalToolOption.SmsInbox,
        LocalToolOption.SmsSend,
        LocalToolOption.AskUser,
        LocalToolOption.Share,
        LocalToolOption.Browser,
        LocalToolOption.WebFetch,
        LocalToolOption.MediaScanner -> ToolIconColor.BLUE
        LocalToolOption.Files,
        LocalToolOption.Download,
        LocalToolOption.WriteTextFile,
        LocalToolOption.ExternalStorage,
        LocalToolOption.Archive,
        LocalToolOption.AppBackup -> ToolIconColor.GREEN
        LocalToolOption.JavascriptEngine,
        LocalToolOption.ModelTesting,
        LocalToolOption.Ssh,
        LocalToolOption.Shizuku,
        LocalToolOption.Workflows,
        LocalToolOption.ComposeSteps,
        LocalToolOption.SubAgents,
        LocalToolOption.AcpSubagent,
        LocalToolOption.SkillImport,
        LocalToolOption.JsSkills,
        LocalToolOption.McpControl,
        LocalToolOption.Termux -> ToolIconColor.PURPLE
        LocalToolOption.ScreenAutomation,
        LocalToolOption.PhoneUse,
        LocalToolOption.AppLauncher,
        LocalToolOption.ExternalAutomation,
        LocalToolOption.KeyboardControl -> ToolIconColor.ORANGE
        LocalToolOption.TimeInfo,
        LocalToolOption.ScreenTime,
        LocalToolOption.ChartDisplay,
        LocalToolOption.CronJobs,
        LocalToolOption.CostGuards -> ToolIconColor.TEAL
        LocalToolOption.Tts,
        LocalToolOption.CameraPhoto,
        LocalToolOption.MicRecorder,
        LocalToolOption.SpeechToText,
        LocalToolOption.MediaPlayer,
        LocalToolOption.Wallpaper -> ToolIconColor.PINK
        LocalToolOption.Clipboard,
        LocalToolOption.Diagnostics,
        LocalToolOption.DeviceInfo,
        LocalToolOption.ProviderIcon,
        LocalToolOption.AppIcon,
        LocalToolOption.SystemIntents,
        LocalToolOption.Location,
        LocalToolOption.Fingerprint,
        LocalToolOption.Reliability,
        LocalToolOption.Torch,
        LocalToolOption.Vibrate,
        LocalToolOption.Brightness,
        LocalToolOption.Volume,
        LocalToolOption.Keystore,
        LocalToolOption.VaultTools,
        LocalToolOption.VaultExportEnv,
        LocalToolOption.Nfc -> ToolIconColor.GRAY
    }

@Composable
internal fun ToolOptionGroupIcon(
    option: LocalToolOption,
    checked: Boolean = false,
) {
    CardGroupIcon(
        icon = iconForLocalToolOption(option),
        containerColor =
            if (checked) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        contentColor =
            if (checked) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                colorForLocalToolOption(option).resolve()
            },
    )
}

internal fun CardGroupScope.toolSwitchItem(
    titleRes: Int,
    descRes: Int,
    checked: Boolean,
    option: LocalToolOption? = null,
    icon: ImageVector? = null,
    permissions: List<String> = emptyList(),
    usePermissionedSwitch: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val resolvedIcon = icon ?: option?.let(::iconForLocalToolOption) ?: HugeIcons.Tools
    item(
        leadingContent = {
            CardGroupIcon(
                icon = resolvedIcon,
                containerColor =
                    if (checked) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                contentColor =
                    if (checked) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        option?.let { colorForLocalToolOption(it).resolve() }
                            ?: MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        },
        headlineContent = { Text(stringResource(titleRes)) },
        supportingContent = { Text(stringResource(descRes)) },
        trailingContent = {
            val switchTag = option?.let { "local_tool_switch_${LocalToolPresets.serialNameOf(it)}" }
            if (usePermissionedSwitch) {
                PermissionedSwitch(
                    checked = checked,
                    requiredRuntimePerms = permissions,
                    testTag = switchTag,
                    onCheckedChange = onCheckedChange,
                )
            } else {
                Switch(
                    checked = checked,
                    modifier = if (switchTag != null) Modifier.testTag(switchTag) else Modifier,
                    onCheckedChange = onCheckedChange,
                )
            }
        },
    )
}
