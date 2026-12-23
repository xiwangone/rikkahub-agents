package me.rerere.rikkahub.data.sync

/**
 * 一次恢复的实际暂存结果：按真正落入暂存区的内容生成，不按包内条目猜测。
 * 零命中时恢复直接失败，不会走到这里；[skippedEntryCount] 大于 0 表示
 * 部分条目因未勾选或不受支持被跳过，[snapshotUndecryptableCredentials]
 * 大于 0 表示覆盖前快照里有凭证未能进入逻辑段、快照不完整。
 * 内容在下次启动安装/写回，[pendingRestart] 恒为 true。
 */
data class RestoreOutcome(
    val stagedDatabase: Boolean = false,
    val stagedFileCount: Int = 0,
    val logicalSectionCount: Int = 0,
    val skippedEntryCount: Int = 0,
    val skippedEntryNames: List<String> = emptyList(),
    val snapshotCreated: Boolean = false,
    val snapshotUndecryptableCredentials: Int = 0,
) {
    val pendingRestart: Boolean get() = true
    val isPartial: Boolean
        get() = skippedEntryCount > 0 || snapshotUndecryptableCredentials > 0
}

/** 覆盖前快照的生成结果：文件与完整性统计一起回传，不丢弃缺失信息。 */
data class RestoreSnapshotResult(
    val file: java.io.File,
    val undecryptableCredentials: Int = 0,
    val excludedEntryCount: Int = 0,
)
