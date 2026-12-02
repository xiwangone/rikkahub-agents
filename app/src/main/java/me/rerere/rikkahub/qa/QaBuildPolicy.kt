package me.rerere.rikkahub.qa

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.rikkahub.BuildConfig

/**
 * AI 自动化与测试构建策略判定中心。
 *
 * - debug 或携带 [ApplicationInfo.FLAG_TEST_ONLY]（如 `-Pandroid.injected.testOnly=true`）的包
 *   自动识别为测试包：冷启动弹出大字红字警告，同时免去前置开关直接开放 QaBridge 与 YAO_QA_EVENT。
 * - 普通正式包默认静默无弹窗；QaBridge 仅接受 SHELL_UID / ROOT_UID / 本应用自身调用，
 *   且所有写操作必须先在设置中显式开启「AI 自动化模式（实验）」。
 * - HARDLINE 危险命令底线在所有构建中始终保留，不可被本策略绕过。
 */
object QaBuildPolicy {
    /**
     * 正式包开关开着时冷启动是否弹出常驻提醒：仅正式包 + 开关开；测试包已有冷启动警告，不重复弹。
     */
    fun shouldShowReleaseReminder(
        isTestBuild: Boolean,
        aiAutomationModeEnabled: Boolean,
    ): Boolean = !isTestBuild && aiAutomationModeEnabled

    fun isTestBuild(context: Context): Boolean =
        isTestBuildFlags(
            isDebug = BuildConfig.DEBUG,
            appFlags = context.applicationInfo.flags,
        )

    internal fun isTestBuildFlags(
        isDebug: Boolean,
        appFlags: Int,
    ): Boolean = isDebug || (appFlags and ApplicationInfo.FLAG_TEST_ONLY) != 0

    fun isTrustedCallerUid(
        callerUid: Int,
        myUid: Int = Process.myUid(),
    ): Boolean = callerUid == Process.SHELL_UID || callerUid == Process.ROOT_UID || callerUid == myUid

    fun isWriteAllowed(
        isTestBuild: Boolean,
        aiAutomationModeEnabled: Boolean,
    ): Boolean = isTestBuild || aiAutomationModeEnabled

    /**
     * 读取完整桥状态（提供商 / 助手 / 工作区数量、YOLO 状态、当前助手 id、shell 后端）是否放行。
     * 开关关且非测试包时只允许最小状态（包名、是否测试包、开关状态）；测试包与开关开时保持完整状态。
     */
    fun isFullStateAllowed(
        isTestBuild: Boolean,
        aiAutomationModeEnabled: Boolean,
    ): Boolean = isTestBuild || aiAutomationModeEnabled

    fun isEventLoggingEnabled(
        isTestBuild: Boolean,
        aiAutomationModeEnabled: Boolean,
    ): Boolean = isTestBuild || aiAutomationModeEnabled
}

/**
 * 提醒确认状态。
 *
 * 与 [QaBuildPolicy] 的判定逻辑分开放：判定是纯函数，这里只管"用户是否已确认过"。
 * 拆开也避免单个 object 函数过多。
 */
object QaReminder {
    private val _testWarningDismissed = MutableStateFlow(false)
    val testWarningDismissed: StateFlow<Boolean> = _testWarningDismissed.asStateFlow()

    private val _releaseReminderDismissed = MutableStateFlow(false)
    val releaseReminderDismissed: StateFlow<Boolean> = _releaseReminderDismissed.asStateFlow()

    fun dismissTestWarning() {
        _testWarningDismissed.value = true
    }

    fun dismissReleaseReminder() {
        _releaseReminderDismissed.value = true
    }

    /** 开关状态变化时重置：保证「关掉再打开」仍会提醒一次，而不是被上次的确认永久压住。 */
    fun resetReleaseReminder() {
        _releaseReminderDismissed.value = false
    }

    internal fun resetForUnitTest() {
        _testWarningDismissed.value = false
        _releaseReminderDismissed.value = false
    }
}
