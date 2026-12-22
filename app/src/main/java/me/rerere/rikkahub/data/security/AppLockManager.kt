package me.rerere.rikkahub.data.security

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.rikkahub.data.ai.tools.local.BiometricResultBuffer
import me.rerere.rikkahub.data.vault.VaultAppLock
import me.rerere.rikkahub.data.vault.VaultBiometric
import java.util.concurrent.atomic.AtomicBoolean

sealed interface PinVerifyOutcome {
    data object Unlocked : PinVerifyOutcome
    data class WrongPin(val failedAttempts: Int, val lockoutUntilMs: Long) : PinVerifyOutcome
    data class LockedOut(val remainingMs: Long) : PinVerifyOutcome
}

/**
 * Coordinates cold-start locking, foreground/background timeout re-locking,
 * PIN verification with backoff, and biometric/device-credential fallback.
 *
 * Shares the PBKDF2-HMAC-SHA256 PIN credential with [VaultAppLock] so users do not
 * have to maintain two separate app PINs.
 */
class AppLockManager(
    private val context: Context,
    private val biometricResultBuffer: BiometricResultBuffer,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : DefaultLifecycleObserver {

    private val _isLocked = MutableStateFlow(AppLockPreferences.isEnabledSync(context))
    val isLocked: StateFlow<Boolean> = _isLocked.asStateFlow()

    @Volatile
    private var lastBackgroundedAtMs: Long? = null

    private val biometricInProgress = AtomicBoolean(false)
    private val lifecycleAttached = AtomicBoolean(false)

    fun attachToProcessLifecycle() {
        if (lifecycleAttached.compareAndSet(false, true)) {
            ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        }
    }

    fun isLockEnabledSync(): Boolean = AppLockPreferences.isEnabledSync(context)

    fun isLockedNow(): Boolean = _isLocked.value

    override fun onStop(owner: LifecycleOwner) {
        if (biometricInProgress.get()) return
        if (AppLockPreferences.isEnabledSync(context)) {
            lastBackgroundedAtMs = clockMs()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        if (biometricInProgress.get()) return
        val enabled = AppLockPreferences.isEnabledSync(context)
        val timeoutSeconds = AppLockPreferences.timeoutSecondsSync(context)
        val shouldLock = AppLockPolicy.shouldRelockOnForeground(
            enabled = enabled,
            alreadyLocked = _isLocked.value,
            lastBackgroundedAtMs = lastBackgroundedAtMs,
            timeoutSeconds = timeoutSeconds,
            nowMs = clockMs(),
        )
        if (shouldLock) {
            _isLocked.value = true
        }
    }

    fun lockNow() {
        if (AppLockPreferences.isEnabledSync(context)) {
            _isLocked.value = true
        }
    }

    suspend fun enableLock(): Boolean {
        val hasPin = VaultAppLock.hasPin(context)
        if (!AppLockPolicy.canEnable(hasPin)) return false
        AppLockPreferences.setEnabled(context, true)
        lastBackgroundedAtMs = null
        _isLocked.value = false
        return true
    }

    suspend fun disableLock() {
        AppLockPreferences.setEnabled(context, false)
        lastBackgroundedAtMs = null
        _isLocked.value = false
    }

    suspend fun verifyPinAndUnlock(pin: String): PinVerifyOutcome {
        val now = clockMs()
        val config = AppLockPreferences.currentConfig(context)
        val remaining = AppLockPolicy.remainingLockoutMs(config.lockoutUntilMs, now)
        if (remaining > 0L) {
            return PinVerifyOutcome.LockedOut(remaining)
        }
        val matched = VaultAppLock.verifyPin(context, pin)
        if (matched) {
            AppLockPreferences.resetFailureState(context)
            lastBackgroundedAtMs = null
            _isLocked.value = false
            return PinVerifyOutcome.Unlocked
        }
        val (attempts, lockoutUntil) = AppLockPreferences.recordFailedAttempt(context, now)
        return PinVerifyOutcome.WrongPin(attempts, lockoutUntil)
    }

    suspend fun authenticateWithBiometric(title: String, subtitle: String?): Boolean {
        if (!biometricInProgress.compareAndSet(false, true)) return false
        return try {
            val ok = VaultBiometric.authenticate(
                context = context.applicationContext,
                buffer = biometricResultBuffer,
                title = title,
                subtitle = subtitle,
            )
            if (ok) {
                AppLockPreferences.resetFailureState(context)
                lastBackgroundedAtMs = null
                _isLocked.value = false
            }
            ok
        } finally {
            biometricInProgress.set(false)
        }
    }

    /**
     * Recovery path when the user forgets their PIN:
     * verifies identity via system biometric / device credential, then sets a new PIN and unlocks.
     */
    suspend fun resetPinWithBiometric(
        newPin: String,
        title: String,
        subtitle: String?,
    ): Boolean {
        if (!AppLockPolicy.isPinValidFormat(newPin)) return false
        if (!biometricInProgress.compareAndSet(false, true)) return false
        return try {
            val ok = VaultBiometric.authenticate(
                context = context.applicationContext,
                buffer = biometricResultBuffer,
                title = title,
                subtitle = subtitle,
            )
            if (ok) {
                VaultAppLock.setPin(context, newPin)
                AppLockPreferences.resetFailureState(context)
                lastBackgroundedAtMs = null
                _isLocked.value = false
            }
            ok
        } finally {
            biometricInProgress.set(false)
        }
    }
}
