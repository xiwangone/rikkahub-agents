package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

/**
 * 终端自定义键：[label] 是键栏上 chip 的短名，[enabled] 关掉后栏上不显示、
 * 但仍存在设置里，管理页里能再打开。
 *
 * 两种内容（二选一，由 [kind] 定）：
 * - KEY：按键组合，[ctrl]/[alt]/[shift] 修饰键 + [mainKey] 主键（如 "C"、"DEL"、"F5")，
 *   点按时按 xterm 惯例拼成转义序列发进会话，不带换行；
 * - TEXT：一段原始文本（如 "git status"），点按时原样发进会话并加一个换行执行，
 *   与快捷命令同一机制。
 *
 * 与快捷命令分开存：自定义键全局一套，所有终端通用，不按连接。
 */
@Serializable
data class TerminalCustomKey(
    val label: String,
    val kind: TerminalCustomKeyKind,
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
    val mainKey: String = "",
    val text: String = "",
    val enabled: Boolean = true,
)

@Serializable
enum class TerminalCustomKeyKind {
    KEY,
    TEXT,
}
