package me.rerere.rikkahub.ui.pages.extensions.workspace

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
    val transcriptRows = screen.activeTranscriptRows
    val screenRows = screen.activeRows - transcriptRows
    val text = runCatching {
        screen.getSelectedText(0, -transcriptRows, Int.MAX_VALUE, screenRows, false)
    }.getOrNull() ?: return emptyList()
    return findMatchRows(text, query, transcriptRows)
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
