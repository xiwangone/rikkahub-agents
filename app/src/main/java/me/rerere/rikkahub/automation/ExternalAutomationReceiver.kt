package me.rerere.rikkahub.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.AppScope
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import me.rerere.rikkahub.data.log.AppLog

/**
 * Manifest-registered receiver for ADB-shell callers (`adb shell am broadcast …`).
 *
 * Why a separate receiver in addition to the activity: Android 14+ blocks a manifest
 * broadcast receiver from launching an activity in the background (target SDK 34+ enforces
 * this). The activity path is preferred for app-callers; the receiver path is preserved
 * specifically for ADB workflows where there's no caller-package gating to lean on (ADB
 * shell calls have empty `callingPackage`) — those are denied unless the master toggle is
 * on AND the user explicitly added an empty-string entry to the trusted list (which the
 * v1 Settings UI does not expose). Defaults to silent reject for safety.
 */
class ExternalAutomationReceiver : BroadcastReceiver(), KoinComponent {

    private val config: ExternalAutomationConfig by inject()
    private val dispatcher: ExternalAutomationDispatcher by inject()
    // 命名为 automationScope：避开与其它类 appScope 的同名跨文件误报（同上）
    private val automationScope: AppScope by inject()

    override fun onReceive(context: Context, intent: Intent) {
        val pendingResult = goAsync()
        automationScope.launch(Dispatchers.Default) {
            try {
                withTimeoutOrNull(8_500L) {
                    handle(intent)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.w(TAG, "receiver dispatch failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private suspend fun handle(intent: Intent) {
        val action = intent.action
        val requestId = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_REQUEST_ID)
        val returnAction = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_RETURN_ACTION)
        val returnPackage = intent.getStringExtra(ExternalAutomationDispatcher.EXTRA_RETURN_PACKAGE)
        val callerLabel = externalAutomationCallerLabel(
            sdkInt = Build.VERSION.SDK_INT,
            sentFromUid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                sentFromUid
            } else {
                -1
            },
            sentFromPackage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                sentFromPackage
            } else {
                null
            },
            ownUid = Process.myUid(),
        )

        when (val classification = dispatcher.classifyCaller(callerLabel)) {
            is ExternalAutomationDispatcher.TrustResult.Disabled -> {
                dispatcher.rejectAndCallback(callerLabel, action.orEmpty(), requestId, returnAction, returnPackage, "feature_disabled")
                return
            }
            is ExternalAutomationDispatcher.TrustResult.PendingUserApproval -> {
                dispatcher.rejectAndCallback(callerLabel, action.orEmpty(), requestId, returnAction, returnPackage, "untrusted_caller")
                return
            }
            is ExternalAutomationDispatcher.TrustResult.Trusted -> { /* proceed */ }
        }

        when (action) {
            ExternalAutomationDispatcher.ACTION_RUN_TASK -> {
                val prompt = ExternalAutomationDispatcher.extractPrompt(
                    intent,
                    ExternalAutomationDispatcher.EXTRA_TASK,
                    ExternalAutomationDispatcher.EXTRA_TASK_B64,
                )
                if (prompt.isNullOrBlank()) {
                    dispatcher.rejectAndCallback(callerLabel, action, requestId, returnAction, returnPackage, "missing_prompt")
                    return
                }
                dispatcher.dispatchTask(prompt, callerLabel, requestId, returnAction, returnPackage)
            }
            else -> {
                dispatcher.rejectAndCallback(callerLabel, action.orEmpty(), requestId, returnAction, returnPackage, "unsupported_action_for_broadcast")
            }
        }
    }

    companion object {
        // 类名 ExternalAutomationReceiver 26 字符, 超过 23 字符会被 logcat 截断, Automation 缩写为 Auto。
        private const val TAG = "ExternalAutoReceiver"
    }
}

/** Label for a broadcast whose sender cannot be identified; never trusted. */
internal const val UNVERIFIED_CALLER_LABEL = "<unverified_broadcast>"

/**
 * Caller label for the broadcast path. `sentFromUid` / `sentFromPackage`
 * exist only on API 34+; below that any installed app can send this
 * broadcast, so the sender is unverifiable and must not be labelled `<adb>`
 * (a label the user may have trusted for real ADB workflows, which would
 * let every app inherit that trust). `<adb>` is reserved for senders the
 * platform identifies as shell / root / this app itself.
 */
internal fun externalAutomationCallerLabel(
    sdkInt: Int,
    sentFromUid: Int,
    sentFromPackage: String?,
    ownUid: Int,
): String {
    if (sdkInt < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return UNVERIFIED_CALLER_LABEL
    return when {
        sentFromUid == Process.SHELL_UID ||
            sentFromUid == Process.ROOT_UID ||
            sentFromUid == ownUid -> "<adb>"
        sentFromPackage.isNullOrBlank() -> UNVERIFIED_CALLER_LABEL
        else -> sentFromPackage
    }
}
