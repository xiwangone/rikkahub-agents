package me.rerere.rikkahub.data.notifications

/**
 * Snapshot of a Notification at the moment it was posted. The listener service stores
 * these in a 100-entry ring buffer so the LLM can query history even after the source
 * notification was dismissed by its owning app.
 */
data class NotificationEntry(
    val key: String,
    val packageName: String,
    val label: String,
    val title: String,
    val text: String,
    val subText: String,
    val postTimeMs: Long,
    val actionTitles: List<String>,
    /** True for foreground-service / persistent notifications (FLAG_ONGOING_EVENT). */
    val ongoing: Boolean = false,
    /** 任一文本字段在入环时被字段预算截断。 */
    val truncated: Boolean = false,
    /** 带 RemoteInput 的动作标题，供回复时绑定预期动作。 */
    val replyActionTitles: List<String> = emptyList(),
)
