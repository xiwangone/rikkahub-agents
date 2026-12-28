package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.security.AppLockConfig
import me.rerere.rikkahub.data.security.AppLockManager
import me.rerere.rikkahub.data.security.AppLockPolicy
import me.rerere.rikkahub.data.security.AppLockPreferences
import me.rerere.rikkahub.data.security.AppLockTimeout
import me.rerere.rikkahub.data.vault.VaultAppLock
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FingerPrint
import me.rerere.hugeicons.stroke.Key01
import me.rerere.hugeicons.stroke.LockKey
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.compose.koinInject

@Composable
fun SettingAppLockPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appLockManager = koinInject<AppLockManager>()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    val config by remember(context) { AppLockPreferences.configFlow(context) }
        .collectAsStateWithLifecycle(initialValue = AppLockConfig())
    var hasPin by remember { mutableStateOf(false) }
    var showPinSetupDialog by remember { mutableStateOf(false) }
    var enableAfterPinSetup by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        hasPin = VaultAppLock.hasPin(context)
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.app_lock_setting_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                ) {
                    Text(
                        text = stringResource(R.string.app_lock_vault_shared_note),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }

            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = CustomColors.listItemColors.containerColor,
                ) {
                    ListItem(
                        colors = CustomColors.listItemColors,
                        leadingContent = {
                            Icon(imageVector = HugeIcons.LockKey, contentDescription = null)
                        },
                        headlineContent = {
                            Text(stringResource(R.string.app_lock_setting_enable_title))
                        },
                        supportingContent = {
                            Text(stringResource(R.string.app_lock_setting_enable_desc))
                        },
                        trailingContent = {
                            Switch(
                                checked = config.enabled,
                                onCheckedChange = { wantEnable ->
                                    scope.launch {
                                        if (wantEnable) {
                                            val pinReady = VaultAppLock.hasPin(context)
                                            hasPin = pinReady
                                            if (pinReady) {
                                                appLockManager.enableLock()
                                            } else {
                                                enableAfterPinSetup = true
                                                showPinSetupDialog = true
                                            }
                                        } else {
                                            appLockManager.disableLock()
                                        }
                                    }
                                },
                            )
                        },
                    )
                }
            }

            item {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = CustomColors.listItemColors.containerColor,
                    onClick = {
                        enableAfterPinSetup = false
                        showPinSetupDialog = true
                    },
                ) {
                    ListItem(
                        colors = CustomColors.listItemColors,
                        leadingContent = {
                            Icon(imageVector = HugeIcons.Key01, contentDescription = null)
                        },
                        headlineContent = {
                            Text(
                                stringResource(
                                    if (hasPin) R.string.app_lock_change_pin_title else R.string.app_lock_set_pin_title,
                                ),
                            )
                        },
                        supportingContent = {
                            Text(
                                stringResource(
                                    if (hasPin) R.string.app_lock_pin_configured else R.string.app_lock_pin_not_configured,
                                ),
                            )
                        },
                    )
                }
            }

            if (config.enabled) {
                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = CustomColors.listItemColors.containerColor,
                    ) {
                        ListItem(
                            colors = CustomColors.listItemColors,
                            leadingContent = {
                                Icon(imageVector = HugeIcons.FingerPrint, contentDescription = null)
                            },
                            headlineContent = {
                                Text(stringResource(R.string.app_lock_biometric_setting_title))
                            },
                            supportingContent = {
                                Text(stringResource(R.string.app_lock_biometric_setting_desc))
                            },
                            trailingContent = {
                                Switch(
                                    checked = config.biometricEnabled,
                                    onCheckedChange = { enabled ->
                                        scope.launch {
                                            AppLockPreferences.setBiometricEnabled(context, enabled)
                                        }
                                    },
                                )
                            },
                        )
                    }
                }

                item {
                    Surface(
                        shape = MaterialTheme.shapes.large,
                        color = CustomColors.listItemColors.containerColor,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.app_lock_timeout_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            val selected = AppLockTimeout.fromSeconds(config.timeoutSeconds)
                            AppLockTimeout.entries.forEach { option ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    RadioButton(
                                        selected = selected == option,
                                        onClick = {
                                            scope.launch {
                                                AppLockPreferences.setTimeoutSeconds(context, option.seconds)
                                            }
                                        },
                                    )
                                    Text(
                                        text = stringResource(timeoutLabelRes(option)),
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPinSetupDialog) {
        SetAppLockPinDialog(
            isChange = hasPin,
            onDismiss = {
                showPinSetupDialog = false
                enableAfterPinSetup = false
            },
            onPinSaved = { newPin ->
                scope.launch {
                    VaultAppLock.setPin(context, newPin)
                    hasPin = true
                    if (enableAfterPinSetup) {
                        appLockManager.enableLock()
                    }
                    showPinSetupDialog = false
                    enableAfterPinSetup = false
                }
            },
        )
    }
}

private fun timeoutLabelRes(option: AppLockTimeout): Int = when (option) {
    AppLockTimeout.IMMEDIATELY -> R.string.app_lock_timeout_immediate
    AppLockTimeout.ONE_MINUTE -> R.string.app_lock_timeout_1m
    AppLockTimeout.FIVE_MINUTES -> R.string.app_lock_timeout_5m
    AppLockTimeout.FIFTEEN_MINUTES -> R.string.app_lock_timeout_15m
}

@Composable
private fun SetAppLockPinDialog(
    isChange: Boolean,
    onDismiss: () -> Unit,
    onPinSaved: (String) -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }

    val tooShortMsg = stringResource(R.string.app_lock_pin_too_short, AppLockPolicy.MIN_PIN_LENGTH)
    val mismatchMsg = stringResource(R.string.app_lock_pin_mismatch)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (isChange) R.string.app_lock_change_pin_title else R.string.app_lock_set_pin_title,
                ),
            )
        },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { value ->
                        if (value.all { it.isDigit() } && value.length <= 16) {
                            pin = value
                            errorText = null
                        }
                    },
                    label = { Text(stringResource(R.string.app_lock_new_pin_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = confirmPin,
                    onValueChange = { value ->
                        if (value.all { it.isDigit() } && value.length <= 16) {
                            confirmPin = value
                            errorText = null
                        }
                    },
                    label = { Text(stringResource(R.string.app_lock_confirm_pin_label)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    isError = errorText != null,
                    supportingText = errorText?.let { msg -> { Text(msg) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    when {
                        !AppLockPolicy.isPinValidFormat(pin) -> errorText = tooShortMsg
                        pin != confirmPin -> errorText = mismatchMsg
                        else -> onPinSaved(pin)
                    }
                },
            ) {
                Text(stringResource(R.string.chat_page_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_page_cancel))
            }
        },
    )
}
