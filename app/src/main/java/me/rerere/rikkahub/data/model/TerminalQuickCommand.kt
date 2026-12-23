package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

/**
 * 终端快捷命令：[label] 是栏上 chip 的短名，[command] 是实际写进会话的命令。
 *
 * SSH 主机终端与工作区终端共用同一模型：两边的预设与用户自定义都存成这个形状，
 * 栏上只显示 label，点按时把 command 原样写进会话（加一个换行）。
 */
@Serializable
data class TerminalQuickCommand(
    val label: String,
    val command: String,
    /** 分组名，空 = 未分组；旧数据无此字段时按空读。 */
    val group: String = "",
)
