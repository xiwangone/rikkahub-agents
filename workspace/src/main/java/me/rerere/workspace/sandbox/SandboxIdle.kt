package me.rerere.workspace.sandbox

import java.util.concurrent.ConcurrentHashMap

/**
 * 闲置自动暂停的判定面：记录每个会话的闲置阈值与最近活动时间，
 * 到期返回待暂停清单。调度循环（协程/定时器）由调用方驱动，
 * 本类只做纯判定，便于单测覆盖边界。
 *
 * 语义：暂停保文件、计费随运行时长停表；下次使用自动唤醒。
 * idleTimeoutSeconds 为 0 表示不自动暂停，不登记。
 */
class SandboxIdleTracker {
    private class Entry(
        val idleTimeoutSeconds: Int,
        val lastActiveAtMs: Long,
    )

    private val entries = ConcurrentHashMap<String, Entry>()

    /** 登记/刷新会话活动。阈值为 0 时不登记并清除旧登记。 */
    fun touch(sessionId: String, idleTimeoutSeconds: Int, nowMs: Long) {
        if (idleTimeoutSeconds <= 0) {
            entries.remove(sessionId)
            return
        }
        entries[sessionId] = Entry(idleTimeoutSeconds, nowMs)
    }

    fun forget(sessionId: String) {
        entries.remove(sessionId)
    }

    fun isTracked(sessionId: String): Boolean = entries.containsKey(sessionId)

    /**
     * 返回已闲置到期的会话 id 并将其移出登记（暂停动作由调用方执行；
     * 暂停失败时调用方应重新 [touch] 以便下一轮重试，不静默放弃）。
     */
    fun pollDue(nowMs: Long): List<String> {
        val due = mutableListOf<String>()
        entries.forEach { (sessionId, entry) ->
            val idleMillis = entry.idleTimeoutSeconds * 1000L
            if (nowMs - entry.lastActiveAtMs >= idleMillis && entries.remove(sessionId, entry)) {
                due += sessionId
            }
        }
        return due
    }

    /**
     * 某会话距闲置暂停的剩余毫秒数（详情页倒计时展示）。
     * 未登记（不自动暂停、或本进程尚未记录活动）时返回 null，
     * 调用方明示「倒计时未知」，不拿配置值冒充剩余时间。
     */
    fun remainingMillis(sessionId: String, nowMs: Long): Long? =
        entries[sessionId]?.let { entry ->
            (entry.lastActiveAtMs + entry.idleTimeoutSeconds * 1000L - nowMs)
                .coerceAtLeast(0)
        }

    /** 距最近一个到期会话的毫秒数；无登记时为 null。 */
    fun nextDueInMillis(nowMs: Long): Long? =
        entries.values.minOfOrNull { entry ->
            (entry.lastActiveAtMs + entry.idleTimeoutSeconds * 1000L - nowMs).coerceAtLeast(0)
        }
}
