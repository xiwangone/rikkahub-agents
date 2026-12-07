package me.rerere.rikkahub.ui.pages.extensions.workspace

import com.termux.terminal.TerminalBuffer
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView

/**
 * 在终端回滚记录 + 当前屏里找 query（忽略大小写），返回匹配行的绝对行号（从上到下）：
 * 负数 = 回滚区，0..屏高 = 当前屏。读整段文本按行切（不拼折行，行号才对得上），
 * 回滚上限 2000 行，一次全扫在毫秒级。工作区终端与 SSH 主机终端共用。
 */
internal fun findTerminalMatches(session: TerminalSession, query: String): List<Int> {
    if (query.isBlank()) return emptyList()
    val screen = runCatching { session.emulator.screen }.getOrNull() ?: return emptyList()
    val text = runCatching { readTerminalScreenText(screen) }.getOrNull() ?: return emptyList()
    return findMatchRows(text, query, screen.activeTranscriptRows)
}

/**
 * 读回滚区 + 当前屏的整段文本（行内不折行，行号与 [findMatchRows] 对齐）。
 *
 * 右边界只能是 `Int.MAX_VALUE - 1`：TerminalBuffer.getSelectedText 内部要算 `x2 = selX2 + 1`，
 * 传 `Int.MAX_VALUE` 会溢出成 `Int.MIN_VALUE`，最后一行被判成空选区，
 * 于是"当前屏最底下一行"永远读不出来——那正是最新输出和命令行所在的行，
 * 查找时最该命中的就是它。溢出后不抛异常，只静默少一行，所以只能靠这条注释和单测守住。
 */
internal fun readTerminalScreenText(screen: TerminalBuffer): String {
    val transcriptRows = screen.activeTranscriptRows
    val screenRows = screen.activeRows - transcriptRows
    // 必须调 6 参重载并显式传 joinBackLines = false：vendored TerminalBuffer 的 5 参重载
    // 忽略 joinBackLines、固定按 true 转调，软换行行会被拼进下一行（中间不插 \n），
    // 折行以下的行号整体偏小。5 参重载是 Termux 上游代码，不在那边改，免得影响其他调用方。
    return screen.getSelectedText(0, -transcriptRows, Int.MAX_VALUE - 1, screenRows, false, false)
}

/**
 * 纯行匹配：把整段文本按行切，返回含 query（忽略大小写）的行对应的绝对行号。
 * [transcriptRows] 是回滚区行数，首行行号为 -[transcriptRows]。
 */
internal fun findMatchRows(text: String, query: String, transcriptRows: Int): List<Int> {
    if (query.isBlank()) return emptyList()
    val needle = query.lowercase()
    return text.split("\n").mapIndexedNotNull { index, line ->
        if (line.lowercase().contains(needle)) -transcriptRows + index else null
    }
}

/** 把视图滚到指定绝对行：setTopRow 与回滚行号同一坐标系（负数 = 回滚区，0 = 当前屏底）。 */
internal fun jumpToTerminalMatch(view: TerminalView?, session: TerminalSession, row: Int) {
    val terminalView = view ?: return
    val transcriptRows = runCatching { session.emulator.screen.activeTranscriptRows }.getOrNull() ?: 0
    terminalView.setTopRow(row.coerceIn(-transcriptRows, 0))
}

/** 在匹配列表里按步进移动下标，到头尾时循环；列表为空时返回 0（调用方需先判空）。 */
internal fun stepSearchIndex(current: Int, step: Int, size: Int): Int {
    if (size <= 0) return 0
    return ((current + step) % size + size) % size
}
