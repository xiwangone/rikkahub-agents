package me.rerere.rikkahub.data.ai

/**
 * 时间预算分档提醒的纯判定逻辑。
 *
 * 背景：收尾提醒原来只有一条（ai_wrap_up_notice，在宽限窗内触发一次）。
 * 用户报“有时可以正常收尾，有时又是直连打断”，并问“可以在最后 10 分钟或 5 分钟
 * 提醒预算剩余？”——宽限窗之上再加两档建议性提醒，让模型提前规划，而不是
 * 到宽限窗才第一次听说预算快没了。
 *
 * 与宽限窗的分工（刻意如此）：
 * - 这两档只是建议：不改变工具可用性，工具仍按宽限窗口（预算的 1/5，夹在 30 秒
 *   到 5 分钟之间，见 wrapUpGraceMsForBudget）拦截；收尾保证仍由收尾终端步负责。
 * - 阈值固定，不按比例：总结成本固定，比例会在 60 分钟预算留 6 分钟、10 分钟
 *   预算只留 1 分钟。
 * - 与宽限窗重合的档不发：该区域已有收尾提醒接管，重复发只是刷屏。
 *   例如 30 分钟预算的宽限窗是 5 分钟，5 分钟档与之重合，只发 10 分钟档。
 */
enum class BudgetReminderTier(
    /** 该档触发的剩余时间阈值（毫秒）：剩余额小于等于它时跨过该档。 */
    val thresholdMs: Long,
) {
    /** 剩 10 分钟：规划口径，别启动耗时超过剩余时间的任务。 */
    PLAN_10_MIN(10 * 60_000L),

    /** 剩 5 分钟：收尾口径，收尾手头工作、不要再启动新任务、准备总结。 */
    WRAP_UP_5_MIN(5 * 60_000L),
}

/**
 * 下一个该发的预算提醒档位，没有则返回 null。
 *
 * 规则（逐档触发、跳窗补发、最紧急一档）：
 * - 仅当阈值 < 预算时该档生效（10 分钟预算不发 10 分钟档；1 分钟预算两档都不发）。
 * - 仅当阈值 > 宽限窗时该档生效（与宽限窗重合的档由收尾提醒覆盖）。
 * - 剩余额小于等于阈值即算跨过该档；一次跳过两档时只发最紧急（阈值最小）的一档。
 * - 已发过的档不再发；剩余额已进宽限窗时不发（收尾提醒接管该边界）。
 * - 调用方保证每步边界只调一次；返回非空时调用方负责记下该档已发。
 */
internal fun nextBudgetReminderTier(
    remainingMs: Long,
    turnBudgetMs: Long,
    wrapUpGraceMs: Long,
    sent: Set<BudgetReminderTier>,
): BudgetReminderTier? {
    if (remainingMs <= wrapUpGraceMs) return null
    return BudgetReminderTier.values()
        .filter { it.thresholdMs < turnBudgetMs }
        .filter { it.thresholdMs > wrapUpGraceMs }
        .filter { it !in sent }
        .filter { remainingMs <= it.thresholdMs }
        .minByOrNull { it.thresholdMs }
}

/** 预算撞线（step 边界发现 elapsed 已超预算）时的处置。 */
enum class BudgetExhaustedAction {
    /** 收尾提醒还没发过：补发收尾提醒，走一次终端总结。 */
    INJECT_WRAP_UP_NOTICE,

    /** 收尾已触发：终端总结步无工具，本轮按正常收尾结束，不再标成超时中断。 */
    END_AS_COMPLETED,

    /** 收尾已触发却不在收尾态（按现有调用关系到不了，防御性保留）：硬停并标超时。 */
    HARD_STOP_TIMEOUT,
}

/**
 * 预算撞线时该怎么处置。
 *
 * 旧行为的漏洞：边界发现预算已超、且收尾提醒已发过时直接硬停并标 TIMEOUT。
 * 但收尾提醒已发即意味着收尾终端步已经（或即将）跑过——总结已产出、或零文本兜底
 * 已补行说明。此时再标“超时中断”，用户看到的是“总结在眼前、轮次却显示被掐断”，
 * 与工具派发路径（收尾总结步后正常结束）表现不一致，这正是“有时正常收尾、有时
 * 直连打断”交替出现的一半原因。改成按正常收尾结束；模型若在终端步继续幻觉调
 * 工具，由收尾步数上限兜底，仍会结束。
 */
internal fun budgetExhaustedAction(
    wrapUpInjected: Boolean,
    wrapUpTerminalStep: Boolean,
): BudgetExhaustedAction =
    when {
        !wrapUpInjected -> BudgetExhaustedAction.INJECT_WRAP_UP_NOTICE
        wrapUpTerminalStep -> BudgetExhaustedAction.END_AS_COMPLETED
        else -> BudgetExhaustedAction.HARD_STOP_TIMEOUT
    }
