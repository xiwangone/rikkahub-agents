package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.log.AppLog

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.notifications.NotificationEntry
import me.rerere.rikkahub.data.notifications.NotificationListenerPreferences
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import me.rerere.rikkahub.data.telegram.TelegramBotPreferences
import org.koin.android.ext.android.inject

// 类名 RikkaNotificationListenerService 过长, Notification 缩写为 Notif, Service 后缀省略。
private const val TAG = "RikkaNotifListener"

// Generous ring so a busy morning (school bus app + Slack + WhatsApp + Instagram +
// dozen others piling notifications on while the user wakes up) does not silently roll
// over within ~10 minutes. The ring is held in memory only; entries cost ~200 bytes
// each so 500 entries is ~100KB — well below the per-process Java heap budget.
private const val RING_SIZE = 500
private const val MAX_TEXT_CHARS = 4096
private const val MAX_TITLE_CHARS = 512
private const val MAX_LABEL_CHARS = 128
private const val MAX_ACTION_TITLES = 8
private const val MAX_ACTION_TITLE_CHARS = 128

// Cache window for [RikkaNotificationListenerService.listActive]'s mapped entries.
// Short enough that a freshly posted notification appears on the next user turn (loop
// guard's freshness TTL is 5 s) but long enough that a single LLM tool turn that calls
// list_active_notifications + dismiss_notification + list_active_notifications again
// only pays the binder IPC + per-entry packageManager.getApplicationLabel() once.
private const val ACTIVE_LIST_CACHE_TTL_MS = 1_000L

/**
 * Reads notifications from every app the user has granted us access to. Maintains an
 * in-memory ring buffer (100 entries) for LLM lookup AND auto-forwards whitelisted
 * packages' notifications to the default Telegram chat as a plain text summary.
 *
 * Bound by the OS once the user enables Yao in Settings -> Notification access.
 * The companion singleton lets tool factories reach the live instance synchronously.
 */
class RikkaNotificationListenerService : NotificationListenerService() {

    private val whitelistPrefs: NotificationListenerPreferences by inject()
    private val telegramPrefs: TelegramBotPreferences by inject()
    private val telegramClient: TelegramBotClient by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _bound = MutableStateFlow(false)
    val bound = _bound.asStateFlow()

    private val _recent = MutableStateFlow<List<NotificationEntry>>(emptyList())
    val recent = _recent.asStateFlow()

    // Tracks the last (key -> "title|text" hash) we forwarded so progressive updates of
    // the same notification don't spam Telegram. Mutated from per-notification IO
    // coroutines (one launched per onNotificationPosted), so it must be concurrent-safe;
    // a plain HashMap here can ConcurrentModificationException on burst notifications.
    private val lastForwarded = java.util.concurrent.ConcurrentHashMap<String, Int>()

    // Tracks the very last (package + title + text) we forwarded across ALL keys. Persistent
    // notifications (Termux, music players, etc.) sometimes flap between identical content
    // under different StatusBarNotification keys; per-key dedup misses those, so this
    // global dedup catches "exact same payload as the previous forward" regardless of key.
    @Volatile private var lastForwardedGlobalSig: Int = 0

    @Volatile private var lastForwardedGlobalAtMs: Long = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        _bound.value = true
        AppLog.i(TAG, "listener connected")
    }

    override fun onListenerDisconnected() {
        instance = null
        _bound.value = false
        lastForwarded.clear()
        AppLog.i(TAG, "listener disconnected")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        instance = null
        _bound.value = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val entry = sbn.toEntry(packageManager) ?: return
        if (shouldDrop(entry)) return

        // Active-list cache is now stale — force the next listActive() to re-fetch.
        invalidateActiveCache()

        // Append / replace by key (dedup updates of the same notification).
        appendToRing(entry)

        // Auto-route to Telegram if package is whitelisted and a default chat is set.
        scope.launch { tryForwardToTelegram(entry) }

        // Phase 12 — fan out to the workflow notification trigger dispatcher. The dispatcher
        // checks the matching workflows itself; with zero matching, this is a no-op.
        runCatching {
            me.rerere.rikkahub.workflow.trigger.NotificationTriggerDispatcher.onPosted(
                packageName = entry.packageName,
                title = entry.title,
                text = entry.text,
            )
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Active-list cache no longer reflects reality — force re-fetch on the next read.
        // (Ring buffer is intentionally retained — it's "history" and removed
        // notifications stay visible to the LLM's history lookup.)
        invalidateActiveCache()
    }

    private fun appendToRing(entry: NotificationEntry) {
        val cur = _recent.value
        val withoutOld = cur.filterNot { it.key == entry.key }
        val next = (withoutOld + entry).takeLast(RING_SIZE)
        _recent.value = next
    }

    private suspend fun tryForwardToTelegram(entry: NotificationEntry) {
        val cfg =
            try {
                whitelistPrefs.current()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.w(TAG, "whitelist prefs read failed; skipping forward", t)
                return
            }
        if (entry.packageName !in cfg.whitelist) return

        val tg =
            try {
                telegramPrefs.current()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLog.w(TAG, "telegram prefs read failed; skipping forward", t)
                return
            }
        val chatId = tg.defaultChatId ?: return
        if (!tg.enabled) return

        // Drop forwards for *ongoing* (foreground-service) notifications from packages the
        // agent itself just kicked off — Termux's "X sessions" pill flaps every time we run
        // a command, and the user does not need a Telegram ping for each. Non-ongoing
        // notifications (e.g. a termux-notification the user explicitly asked the agent
        // to send) still go through.
        if (entry.ongoing &&
            me.rerere.rikkahub.data.ai.AgentTurnTracker
                .isFreshlyTouched(entry.packageName)
        ) {
            return
        }

        val signature = (entry.title + "|" + entry.text).hashCode()
        if (lastForwarded[entry.key] == signature) return // identical update; skip

        // Global dedup: if the previous forward (any key) had the exact same package + title
        // + text within the last 5 minutes, skip. Catches Termux's persistent notification
        // re-posting identical content under shifting keys.
        val globalSig = (entry.packageName + "|" + entry.title + "|" + entry.text).hashCode()
        val now = System.currentTimeMillis()
        if (globalSig == lastForwardedGlobalSig && (now - lastForwardedGlobalAtMs) < 5 * 60_000) {
            return
        }

        val body =
            buildString {
                append("🔔 [").append(entry.label).append("] ")
                if (entry.title.isNotBlank()) append(entry.title)
                if (entry.text.isNotBlank()) {
                    if (entry.title.isNotBlank()) append('\n')
                    append(entry.text)
                }
            }.take(3500)

        try {
            telegramClient.sendMessage(chatId, body)
            // Record dedup state ONLY AFTER successful send. Previously these were set
            // before sendMessage, so a transient network error meant the user never saw
            // that notification re-forwarded — the dedup map said "already done" forever.
            lastForwarded[entry.key] = signature
            lastForwardedGlobalSig = globalSig
            lastForwardedGlobalAtMs = now
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Throwable) {
            AppLog.w(TAG, "auto-route failed for ${entry.packageName}", e)
        }
    }

    enum class DismissResult { SUBMITTED, NOT_FOUND, SNAPSHOT_UNAVAILABLE }

    /**
     * 按 key 提交取消请求。单参 cancelNotification(key) 自 API 21 起可用，
     * minSdk 26 全版本统一走它；三参数重载对 targetSdk 为 Android 5.0 及以上
     * 的应用不再取消通知，不能用。快照取不到时返回 SNAPSHOT_UNAVAILABLE，与 key 不在
     * 活动集合中区分。SUBMITTED 只表示请求已提交，移除由系统异步完成。
     */
    fun dismissByKey(key: String): DismissResult {
        val active = activeNotifications ?: return DismissResult.SNAPSHOT_UNAVAILABLE
        if (active.none { it.key == key }) return DismissResult.NOT_FOUND
        cancelNotification(key)
        return DismissResult.SUBMITTED
    }

    /**
     * Fire one of a notification's action PendingIntents. Lookup precedence:
     * 1. action_title (case-insensitive, exact match)
     * 2. action_index (0-based)
     */
    fun triggerAction(
        key: String,
        actionIndex: Int?,
        actionTitle: String?,
    ): TriggerResult {
        val active = activeNotifications ?: return TriggerResult.Unavailable
        val sbn =
            active.firstOrNull { it.key == key }
                ?: return TriggerResult.NotFound
        val actions = sbn.notification.actions ?: emptyArray()
        if (actions.isEmpty()) return TriggerResult.NoAction
        val normalizedActionTitle = actionTitle?.trim()

        val matched: Notification.Action =
            when {
                !normalizedActionTitle.isNullOrBlank() -> {
                    actions.firstOrNull { matchesNotificationActionTitle(it.title?.toString(), normalizedActionTitle) }
                }

                actionIndex != null -> {
                    actions.getOrNull(actionIndex)
                }

                else -> {
                    null
                }
            } ?: return TriggerResult.NoAction

        val remoteInputs = matched.remoteInputs
        if (remoteInputs != null && remoteInputs.isNotEmpty()) {
            return TriggerResult.RequiresInput(matched.title?.toString().orEmpty())
        }

        val pi = matched.actionIntent ?: return TriggerResult.NoAction
        return try {
            pi.send()
            TriggerResult.Success(matched.title?.toString().orEmpty())
        } catch (t: Throwable) {
            TriggerResult.SendFailed(t.message ?: t::class.java.simpleName)
        }
    }

    /**
     * Fill a notification's reply action's RemoteInput with [text] and fire its
     * PendingIntent — the one-call equivalent of launch_app + set_text + click_node for
     * apps that expose a direct-reply action (WhatsApp, Messages, Telegram, etc.).
     *
     * 执行时重新核对目标：[expectedPackage] 给出时发布包必须一致；动作由
     * [actionTitle]/[actionIndex] 选定时必须仍是带输入的动作，未选定且存在
     * 多个输入动作时返回 Ambiguous 要求重新选择，不猜第一个。只填自由文本
     * 输入，选项型输入不填。
     */
    fun triggerReplyAction(
        key: String,
        text: String,
        expectedPackage: String? = null,
        actionTitle: String? = null,
        actionIndex: Int? = null,
    ): TriggerResult {
        val active = activeNotifications ?: return TriggerResult.Unavailable
        val sbn =
            active.firstOrNull { it.key == key }
                ?: return TriggerResult.NotFound
        if (!expectedPackage.isNullOrBlank() && sbn.packageName != expectedPackage) {
            return TriggerResult.TargetChanged(
                "notification package is ${sbn.packageName}, expected $expectedPackage"
            )
        }
        val actions = sbn.notification.actions ?: emptyArray()
        if (actions.isEmpty()) return TriggerResult.NoAction

        val replyActions = actions.filter { !it.remoteInputs.isNullOrEmpty() }
        if (replyActions.isEmpty()) return TriggerResult.NoAction
        val (matched, selectionError) =
            selectReplyAction(actions, replyActions, actionTitle, actionIndex)
        if (matched == null) return selectionError ?: TriggerResult.NoAction
        val remoteInputs = matched.remoteInputs ?: return TriggerResult.NoAction
        val freeFormInputs = remoteInputs.filter { it.allowFreeFormInput }
        if (freeFormInputs.isEmpty()) return TriggerResult.NoAction
        val pi = matched.actionIntent ?: return TriggerResult.NoAction
        creatorMismatch(pi, expectedPackage, sbn.packageName)?.let { return it }
        return sendReply(matched, pi, freeFormInputs, text)
    }

    /** PendingIntent 创建包与预期发布包不一致时返回 TargetChanged，否则 null。 */
    private fun creatorMismatch(
        pi: android.app.PendingIntent,
        expectedPackage: String?,
        notificationPackage: String,
    ): TriggerResult? {
        if (expectedPackage.isNullOrBlank()) return null
        val creator = pi.creatorPackage ?: return null
        if (creator == expectedPackage || creator == notificationPackage) return null
        return TriggerResult.TargetChanged(
            "reply PendingIntent creator is $creator, expected $expectedPackage"
        )
    }

    /** 把回复文本填入选定的自由文本输入并触发 PendingIntent。 */
    private fun sendReply(
        matched: Notification.Action,
        pi: android.app.PendingIntent,
        freeFormInputs: List<android.app.RemoteInput>,
        text: String,
    ): TriggerResult = try {
        val intent = android.content.Intent()
        val bundle = android.os.Bundle()
        for (ri in freeFormInputs) {
            bundle.putCharSequence(ri.resultKey, text)
        }
        android.app.RemoteInput.addResultsToIntent(
            freeFormInputs.toTypedArray(),
            intent,
            bundle,
        )
        pi.send(this, 0, intent)
        TriggerResult.Success(matched.title?.toString().orEmpty())
    } catch (t: Throwable) {
        TriggerResult.SendFailed(t.message ?: t::class.java.simpleName)
    }

    /**
     * 回复动作选定：标题/下标选定时必须仍是带输入的动作；未选定且多个
     * 输入动作时返回 Ambiguous 要求重新选择，不猜第一个。
     * 返回（选定动作， 失败结果），恰有一个非空。
     */
    private fun selectReplyAction(
        actions: Array<Notification.Action>,
        replyActions: List<Notification.Action>,
        actionTitle: String?,
        actionIndex: Int?,
    ): Pair<Notification.Action?, TriggerResult?> = when {
        !actionTitle.isNullOrBlank() -> {
            val matched = replyActions.firstOrNull {
                matchesNotificationActionTitle(it.title?.toString(), actionTitle)
            }
            if (matched != null) {
                matched to null
            } else {
                null to TriggerResult.TargetChanged(
                    "reply action '$actionTitle' no longer present"
                )
            }
        }
        actionIndex != null -> {
            val matched = actions.getOrNull(actionIndex)
                ?.takeIf { !it.remoteInputs.isNullOrEmpty() }
            if (matched != null) {
                matched to null
            } else {
                null to TriggerResult.TargetChanged(
                    "action at index $actionIndex is not a reply action"
                )
            }
        }
        replyActions.size == 1 -> replyActions.single() to null
        else -> null to TriggerResult.Ambiguous(
            replyActions.map { it.title?.toString().orEmpty() }
        )
    }

    /** null 表示监听器当前取不到活动通知快照，与「快照为空」区分。 */
    fun listActive(): List<NotificationEntry>? {
        // Short cache so back-to-back tool calls (the LLM often calls list_active +
        // dismiss_notification in the same turn) and rapid Compose recomps don't each
        // pay the binder IPC + the per-entry packageManager.getApplicationLabel().
        // 1 second is short enough that a fresh post is visible by the next user
        // turn (the loop guard's freshness TTL is 5s).
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = activeListCache
        if (cached != null && now - cached.cachedAtMs < ACTIVE_LIST_CACHE_TTL_MS) {
            return cached.entries
        }
        val active = activeNotifications ?: return null
        val entries = active.mapNotNull { it.toEntry(packageManager) }.filterNot { shouldDrop(it) }
        activeListCache = ActiveListCacheEntry(now, entries)
        return entries
    }

    /** Drop the cache so the next [listActive] call re-fetches via binder. Called from the
     *  posted/removed callbacks so a fresh notification is reflected immediately. */
    private fun invalidateActiveCache() {
        activeListCache = null
    }

    private data class ActiveListCacheEntry(
        val cachedAtMs: Long,
        val entries: List<NotificationEntry>,
    )

    @Volatile private var activeListCache: ActiveListCacheEntry? = null

    sealed class TriggerResult {
        data class Success(
            val actionTitle: String,
        ) : TriggerResult()

        data object NotFound : TriggerResult()

        /** 监听器取不到活动通知快照，无法判断 key 是否存在。 */
        data object Unavailable : TriggerResult()

        /** 执行时核对发现发布包/动作/PendingIntent 创建包与预期不一致。 */
        data class TargetChanged(
            val reason: String,
        ) : TriggerResult()

        /** 多个输入动作且调用方未选定，列出标题要求重新选择。 */
        data class Ambiguous(
            val actionTitles: List<String>,
        ) : TriggerResult()

        data object NoAction : TriggerResult()

        data class RequiresInput(
            val actionTitle: String,
        ) : TriggerResult()

        data class SendFailed(
            val reason: String,
        ) : TriggerResult()
    }

    private fun shouldDrop(entry: NotificationEntry): Boolean {
        if (entry.packageName == BuildConfig.APPLICATION_ID) return true
        if (entry.packageName == "com.android.systemui") return true
        if (entry.title.isEmpty() && entry.text.isEmpty()) return true
        return false
    }

    companion object {
        @Volatile
        var instance: RikkaNotificationListenerService? = null
            private set
    }
}

internal fun matchesNotificationActionTitle(
    actual: String?,
    requested: String?,
): Boolean =
    !requested.isNullOrBlank() &&
        actual?.trim()?.equals(requested.trim(), ignoreCase = true) == true

private fun StatusBarNotification.toEntry(pm: PackageManager): NotificationEntry? {
    val n = notification ?: return null
    val extras = n.extras ?: return null

    // 各字段独立预算：单条通知的标题/正文/动作名都由发布方控制，
    // 数量上限约束不了单条大小；截断必须留标记，调用方才知道内容不完整。
    var truncated = false
    fun capped(value: String, maxChars: Int): String {
        if (value.length <= maxChars) return value
        truncated = true
        return value.take(maxChars)
    }

    fun extraText(): String {
        val direct = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (direct.isNotEmpty()) return capped(direct, MAX_TEXT_CHARS)
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        if (big.isNotEmpty()) return capped(big, MAX_TEXT_CHARS)
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (lines != null && lines.isNotEmpty()) {
            // 先逐行限长再拼接，避免先拼出整段大字符串。
            val joined = lines.joinToString("\n") { it.toString().take(MAX_TEXT_CHARS) }
            return capped(joined, MAX_TEXT_CHARS)
        }
        return ""
    }

    val title = capped(
        extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
        MAX_TITLE_CHARS,
    )
    val text = extraText()
    val subText = capped(
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty(),
        MAX_TITLE_CHARS,
    )
    val rawLabel =
        try {
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        } catch (t: PackageManager.NameNotFoundException) {
            // Uninstalled / restricted package — fall back to the raw package name.
            AppLog.d(TAG, "getApplicationLabel failed for $packageName", t)
            packageName
        }
    val label = capped(rawLabel, MAX_LABEL_CHARS)
    val allActions = n.actions?.toList() ?: emptyList()
    if (allActions.size > MAX_ACTION_TITLES) truncated = true
    val actionTitles = allActions.take(MAX_ACTION_TITLES)
        .mapNotNull { it.title?.toString() }
        .map { capped(it, MAX_ACTION_TITLE_CHARS) }
    val replyActionTitles = allActions
        .filter { !it.remoteInputs.isNullOrEmpty() }
        .take(MAX_ACTION_TITLES)
        .map { capped(it.title?.toString().orEmpty(), MAX_ACTION_TITLE_CHARS) }
    val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
    return NotificationEntry(
        key = key,
        packageName = packageName,
        label = label,
        title = title,
        text = text,
        subText = subText,
        postTimeMs = postTime,
        actionTitles = actionTitles,
        ongoing = ongoing,
        truncated = truncated,
        replyActionTitles = replyActionTitles,
    )
}
