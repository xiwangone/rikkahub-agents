package me.rerere.rikkahub.ui.pages.security

import me.rerere.rikkahub.ui.components.ui.ScrollableDialogContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.security.AppLockConfig
import me.rerere.rikkahub.data.security.AppLockManager
import me.rerere.rikkahub.data.security.AppLockPolicy
import me.rerere.rikkahub.data.security.AppLockPreferences
import me.rerere.rikkahub.data.security.PinVerifyOutcome
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.FingerPrint
import me.rerere.hugeicons.stroke.LockKey

@Composable
fun AppLockScreen(
    appLockManager: AppLockManager,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by remember(context) { AppLockPreferences.configFlow(context) }
        .collectAsStateWithLifecycle(initialValue = AppLockConfig())

    var pinInput by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var remainingSeconds by remember { mutableLongStateOf(0L) }
    var showRecoveryDialog by remember { mutableStateOf(false) }

    val wrongPinText = stringResource(R.string.app_lock_wrong_pin)
    val biometricTitle = stringResource(R.string.app_lock_biometric_title)
    val biometricSubtitle = stringResource(R.string.app_lock_biometric_subtitle)

    LaunchedEffect(config.lockoutUntilMs) {
        while (true) {
            val remMs = AppLockPolicy.remainingLockoutMs(config.lockoutUntilMs, System.currentTimeMillis())
            remainingSeconds = (remMs + 999L) / 1_000L
            if (remMs <= 0L) break
            delay(500L)
        }
    }

    LaunchedEffect(config.biometricEnabled) {
        if (config.biometricEnabled && remainingSeconds == 0L) {
            appLockManager.authenticateWithBiometric(
                title = biometricTitle,
                subtitle = biometricSubtitle,
            )
        }
    }

    fun submitPin() {
        if (verifying || remainingSeconds > 0L || pinInput.isBlank()) return
        scope.launch {
            verifying = true
            errorMessage = null
            when (val outcome = appLockManager.verifyPinAndUnlock(pinInput)) {
                PinVerifyOutcome.Unlocked -> {
                    pinInput = ""
                }
                is PinVerifyOutcome.WrongPin -> {
                    pinInput = ""
                    errorMessage = wrongPinText
                }
                is PinVerifyOutcome.LockedOut -> {
                    pinInput = ""
                    remainingSeconds = (outcome.remainingMs + 999L) / 1_000L
                }
            }
            verifying = false
        }
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 360.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    modifier = Modifier.size(64.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = HugeIcons.LockKey,
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.app_lock_screen_title),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.app_lock_screen_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )

                Spacer(Modifier.height(4.dp))

                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { value ->
                        if (value.all { it.isDigit() } && value.length <= 16) {
                            pinInput = value
                            errorMessage = null
                        }
                    },
                    label = { Text(stringResource(R.string.app_lock_pin_label)) },
                    singleLine = true,
                    enabled = !verifying && remainingSeconds == 0L,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submitPin() }),
                    isError = errorMessage != null || remainingSeconds > 0L,
                    supportingText = {
                        when {
                            remainingSeconds > 0L -> Text(
                                stringResource(R.string.app_lock_lockout_countdown, remainingSeconds),
                            )
                            errorMessage != null -> Text(errorMessage.orEmpty())
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Button(
                    onClick = { submitPin() },
                    enabled = !verifying && remainingSeconds == 0L && pinInput.length >= AppLockPolicy.MIN_PIN_LENGTH,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.app_lock_unlock_button))
                }

                if (config.biometricEnabled) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                appLockManager.authenticateWithBiometric(
                                    title = biometricTitle,
                                    subtitle = biometricSubtitle,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = HugeIcons.FingerPrint,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(stringResource(R.string.app_lock_biometric_button))
                    }
                }

                TextButton(onClick = { showRecoveryDialog = true }) {
                    Text(stringResource(R.string.app_lock_forgot_pin))
                }
            }
        }
    }

    if (showRecoveryDialog) {
        AppLockPinRecoveryDialog(
            appLockManager = appLockManager,
            onDismiss = { showRecoveryDialog = false },
        )
    }
}

@Composable
private fun AppLockPinRecoveryDialog(
    appLockManager: AppLockManager,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var newPin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var errorText by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val resetTitle = stringResource(R.string.app_lock_recovery_bio_title)
    val resetSubtitle = stringResource(R.string.app_lock_recovery_bio_subtitle)
    val mismatchText = stringResource(R.string.app_lock_pin_mismatch)
    val authFailedText = stringResource(R.string.app_lock_recovery_auth_failed)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.app_lock_recovery_title)) },
        text = {
            ScrollableDialogContent(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.app_lock_recovery_description),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = newPin,
                    onValueChange = { value ->
                        if (value.all { it.isDigit() } && value.length <= 16) {
                            newPin = value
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
                enabled = !busy && AppLockPolicy.isPinValidFormat(newPin) && confirmPin.isNotEmpty(),
                onClick = {
                    if (newPin != confirmPin) {
                        errorText = mismatchText
                        return@TextButton
                    }
                    scope.launch {
                        busy = true
                        errorText = null
                        val ok = appLockManager.resetPinWithBiometric(
                            newPin = newPin,
                            title = resetTitle,
                            subtitle = resetSubtitle,
                        )
                        busy = false
                        if (ok) {
                            onDismiss()
                        } else {
                            errorText = authFailedText
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.app_lock_recovery_verify_button))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) {
                Text(stringResource(R.string.chat_page_cancel))
            }
        },
    )
}

@Composable
fun AppLockGateHost(
    appLockManager: AppLockManager,
    window: android.view.Window,
    onUnlocked: () -> Unit,
    content: @Composable () -> Unit,
) {
    val isAppLocked by appLockManager.isLocked.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { appLockManager.attachToProcessLifecycle() }
    LaunchedEffect(isAppLocked) {
        if (isAppLocked) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            onUnlocked()
        }
    }
    if (isAppLocked) {
        AppLockScreen(appLockManager = appLockManager, modifier = Modifier.fillMaxSize())
    } else {
        content()
    }
}
