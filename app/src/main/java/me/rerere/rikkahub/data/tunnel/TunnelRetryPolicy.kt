package me.rerere.rikkahub.data.tunnel

/**
 * 隧道自动重连退避策略（纯函数，无状态）。
 *
 * 退避阶梯 5s / 15s / 60s / 300s，300s 封顶；连续失败达到
 * [MAX_CONSECUTIVE_FAILURES] 次后停止自动重试，避免确定性失败时
 * 无限唤醒耗电。停止后由网络变化、App 回前台或手动开关恢复，
 * 恢复与建连成功都会把连续失败计数清零（清零动作在守护循环里）。
 */
object TunnelRetryPolicy {
    /** 退避阶梯（毫秒），最后一档为封顶值。 */
    val delaysMs: LongArray = longArrayOf(5_000L, 15_000L, 60_000L, 300_000L)

    /** 连续失败上限：达到后不再自动重试。 */
    const val MAX_CONSECUTIVE_FAILURES: Int = 8

    /**
     * 第 [consecutiveFailures] 次连续失败后、下一次自动重试前的等待毫秒数。
     * 已达上限时返回 null，表示停止自动重试。
     * 计数小于 1 时按首次失败处理（防御调用方传错）。
     */
    fun delayAfterFailure(consecutiveFailures: Int): Long? {
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return null
        val index = (consecutiveFailures - 1).coerceIn(0, delaysMs.lastIndex)
        return delaysMs[index]
    }

    /** 连续失败是否已达上限（应停止自动重试）。 */
    fun shouldStop(consecutiveFailures: Int): Boolean =
        consecutiveFailures >= MAX_CONSECUTIVE_FAILURES
}
