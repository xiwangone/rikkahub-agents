package me.rerere.rikkahub.ui.pages.assistant.detail

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardCompanionStatusTest {
    @Test
    fun notInstalledWins() {
        assertEquals(
            KeyboardCompanionStatus.NOT_INSTALLED,
            resolveKeyboardCompanionStatus(installed = false, permissionGranted = false, isActiveIme = false),
        )
    }

    @Test
    fun signatureIncompatibleBeatsNotActiveIme() {
        // #41：装了不同签名键盘包、甚至已设为当前输入法，权限未授予仍绑不上，不能报可用
        assertEquals(
            KeyboardCompanionStatus.SIGNATURE_INCOMPATIBLE,
            resolveKeyboardCompanionStatus(installed = true, permissionGranted = false, isActiveIme = true),
        )
        assertEquals(
            KeyboardCompanionStatus.SIGNATURE_INCOMPATIBLE,
            resolveKeyboardCompanionStatus(installed = true, permissionGranted = false, isActiveIme = false),
        )
    }

    @Test
    fun certMismatchBeatsSignatureAndNotActiveIme() {
        // 配套包名证书不符（疑似冒充）优先明示，即使已设为当前输入法
        assertEquals(
            KeyboardCompanionStatus.CERT_MISMATCH,
            resolveKeyboardCompanionStatus(
                installed = true,
                permissionGranted = false,
                isActiveIme = true,
                certMismatch = true,
            ),
        )
        assertEquals(
            KeyboardCompanionStatus.NOT_INSTALLED,
            resolveKeyboardCompanionStatus(
                installed = false,
                permissionGranted = false,
                isActiveIme = false,
                certMismatch = true,
            ),
        )
    }

    @Test
    fun grantedButNotActiveIme() {
        assertEquals(
            KeyboardCompanionStatus.NOT_ACTIVE_IME,
            resolveKeyboardCompanionStatus(installed = true, permissionGranted = true, isActiveIme = false),
        )
    }

    @Test
    fun allThreeReady() {
        assertEquals(
            KeyboardCompanionStatus.READY,
            resolveKeyboardCompanionStatus(installed = true, permissionGranted = true, isActiveIme = true),
        )
    }
}
