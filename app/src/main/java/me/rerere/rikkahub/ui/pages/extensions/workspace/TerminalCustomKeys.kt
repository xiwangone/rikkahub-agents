package me.rerere.rikkahub.ui.pages.extensions.workspace

import me.rerere.rikkahub.data.model.TerminalCustomKey
import me.rerere.rikkahub.data.model.TerminalCustomKeyKind

/** 自定义键每页最多放几个：与内置三页同口径，每页两行、每行 7 列。 */
internal const val TERMINAL_CUSTOM_KEYS_PER_PAGE = 14

/**
 * 自定义按键组合可选的主键：字母 A–Z + 常用特殊键。
 *
 * 数字没进表：Ctrl+数字没有统一的映射（随键盘布局变，2/6 在美式键盘上
 * 分别对应 @/^ 才有控制码），Alt+数字又极少用；字母与特殊键已覆盖真实的组合需求。
 */
internal enum class TerminalCustomMainKeyKind {
    /** 字母：控制码 / ESC 前缀 / 大小写，见 [terminalCustomKeySequence]。 */
    LETTER,
    /** CSI <code>[;<mod>]~：DEL/INS/PgUp/PgDn/F5–F12。 */
    CSI_TILDE,
    /** CSI 1[;<mod>]<letter>：方向键/Home/End。 */
    CSI_LETTER,
    /** ESC O [1;<mod>]<letter>：F1–F4。 */
    SS3,
    ESC,
    TAB,
    ENTER,
    BACKSPACE,
    SPACE,
}

/** 自定义组合的一个主键：[id] 存进 [TerminalCustomKey.mainKey]，[code] 供序列拼装用。 */
internal data class TerminalCustomMainKeyDef(
    val id: String,
    val display: String,
    val kind: TerminalCustomMainKeyKind,
    val code: String = "",
)

internal val TERMINAL_CUSTOM_MAIN_KEYS: List<TerminalCustomMainKeyDef> =
    buildList {
        for (letter in 'A'..'Z') {
            add(TerminalCustomMainKeyDef(letter.toString(), letter.toString(), TerminalCustomMainKeyKind.LETTER))
        }
        add(TerminalCustomMainKeyDef("ESC", "Esc", TerminalCustomMainKeyKind.ESC))
        add(TerminalCustomMainKeyDef("TAB", "Tab", TerminalCustomMainKeyKind.TAB))
        add(TerminalCustomMainKeyDef("ENTER", "Enter", TerminalCustomMainKeyKind.ENTER))
        add(TerminalCustomMainKeyDef("BACKSPACE", "Bksp", TerminalCustomMainKeyKind.BACKSPACE))
        add(TerminalCustomMainKeyDef("SPACE", "Space", TerminalCustomMainKeyKind.SPACE))
        add(TerminalCustomMainKeyDef("INS", "Ins", TerminalCustomMainKeyKind.CSI_TILDE, "2"))
        add(TerminalCustomMainKeyDef("DEL", "Del", TerminalCustomMainKeyKind.CSI_TILDE, "3"))
        add(TerminalCustomMainKeyDef("UP", "↑", TerminalCustomMainKeyKind.CSI_LETTER, "A"))
        add(TerminalCustomMainKeyDef("DOWN", "↓", TerminalCustomMainKeyKind.CSI_LETTER, "B"))
        add(TerminalCustomMainKeyDef("RIGHT", "→", TerminalCustomMainKeyKind.CSI_LETTER, "C"))
        add(TerminalCustomMainKeyDef("LEFT", "←", TerminalCustomMainKeyKind.CSI_LETTER, "D"))
        add(TerminalCustomMainKeyDef("HOME", "Home", TerminalCustomMainKeyKind.CSI_LETTER, "H"))
        add(TerminalCustomMainKeyDef("END", "End", TerminalCustomMainKeyKind.CSI_LETTER, "F"))
        add(TerminalCustomMainKeyDef("PGUP", "PgUp", TerminalCustomMainKeyKind.CSI_TILDE, "5"))
        add(TerminalCustomMainKeyDef("PGDN", "PgDn", TerminalCustomMainKeyKind.CSI_TILDE, "6"))
        add(TerminalCustomMainKeyDef("F1", "F1", TerminalCustomMainKeyKind.SS3, "P"))
        add(TerminalCustomMainKeyDef("F2", "F2", TerminalCustomMainKeyKind.SS3, "Q"))
        add(TerminalCustomMainKeyDef("F3", "F3", TerminalCustomMainKeyKind.SS3, "R"))
        add(TerminalCustomMainKeyDef("F4", "F4", TerminalCustomMainKeyKind.SS3, "S"))
        // F5–F12 的 CSI 码与 TERMINAL_FUNCTION_KEY_SEQUENCES 一致（无修饰键时
        // 两边算出的序列相同，单测逐个比对，防两边漂移）。
        listOf(
            "F5" to "15",
            "F6" to "17",
            "F7" to "18",
            "F8" to "19",
            "F9" to "20",
            "F10" to "21",
            "F11" to "23",
            "F12" to "24",
        ).forEach { (id, code) ->
            add(TerminalCustomMainKeyDef(id, id, TerminalCustomMainKeyKind.CSI_TILDE, code))
        }
    }

/**
 * 自定义键发进会话的内容：KEY 拼转义序列（不带换行，按键即发），TEXT 原样加换行执行。
 *
 * 无效返回 null（调用方不发）：KEY 没选主键、主键不在表里、TEXT 文本空白。
 * 序列按 xterm 惯例拼：修饰键参数 mod = 1 + shift + 2*alt + 4*ctrl，有修饰键时
 * 才带 `;mod`；字母的控制码是小写字母序（Ctrl+C = 3），Shift 只改大小写、
 * 不改变控制码；Tab/Enter/Backspace/Space 的修饰形态各按惯例取（Shift+Tab 是
 * 反向制表 CSI Z，Ctrl+Space 是 NUL）。
 */
internal fun terminalCustomKeySendText(key: TerminalCustomKey): String? {
    if (key.kind == TerminalCustomKeyKind.TEXT) {
        return key.text.takeIf { it.isNotBlank() }?.let { "$it\n" }
    }
    val main = TERMINAL_CUSTOM_MAIN_KEYS.firstOrNull { it.id == key.mainKey } ?: return null
    val mod = terminalCustomKeyModifier(key)
    val suffix = if (mod > 1) ";$mod" else ""
    return when (main.kind) {
        TerminalCustomMainKeyKind.LETTER -> terminalCustomKeyLetterSequence(main, key)
        TerminalCustomMainKeyKind.CSI_TILDE -> "\u001B[${main.code}$suffix~"
        // 方向键/Home/End：无修饰键时是 CSI <letter>（不带默认参数 1，与内置键栏一致），
        // 有修饰键时才是 CSI 1;<mod><letter>。
        TerminalCustomMainKeyKind.CSI_LETTER ->
            if (mod > 1) "\u001B[1;$mod${main.code}" else "\u001B[${main.code}"
        TerminalCustomMainKeyKind.SS3 ->
            if (mod > 1) "\u001BO1;$mod${main.code}" else "\u001BO${main.code}"
        TerminalCustomMainKeyKind.ESC -> "\u001B"
        TerminalCustomMainKeyKind.TAB -> terminalCustomKeyTabSequence(key)
        TerminalCustomMainKeyKind.ENTER -> if (key.alt) "\u001B\r" else "\r"
        TerminalCustomMainKeyKind.BACKSPACE -> terminalCustomKeyBackspaceSequence(key)
        TerminalCustomMainKeyKind.SPACE -> terminalCustomKeySpaceSequence(key)
    }
}

/** 修饰键参数 mod（xterm 惯例）：1 + shift + 2*alt + 4*ctrl。 */
private fun terminalCustomKeyModifier(key: TerminalCustomKey): Int =
    1 + (if (key.shift) 1 else 0) + (if (key.alt) 2 else 0) + (if (key.ctrl) 4 else 0)

/** 字母键的序列：控制码是小写字母序（Ctrl+C = 3），Shift 只改大小写、不改变控制码。 */
private fun terminalCustomKeyLetterSequence(
    main: TerminalCustomMainKeyDef,
    key: TerminalCustomKey,
): String {
    val lower = main.id.lowercase()[0]
    val upper = main.id[0]
    return when {
        key.ctrl -> (if (key.alt) "\u001B" else "") + (lower - 'a' + 1).toChar().toString()
        key.alt -> "\u001B" + if (key.shift) upper else lower
        key.shift -> upper.toString()
        else -> lower.toString()
    }
}

/** Tab 的修饰形态：Shift+Tab 是反向制表 CSI Z，Alt+Tab 带 ESC 前缀。 */
private fun terminalCustomKeyTabSequence(key: TerminalCustomKey): String =
    when {
        key.shift && !key.ctrl && !key.alt -> "\u001B[Z"
        key.alt -> "\u001B\t"
        else -> "\t"
    }

/** Backspace 的修饰形态：Ctrl 是 0x08，Alt 带 ESC 前缀，无修饰是 DEL（0x7F）。 */
private fun terminalCustomKeyBackspaceSequence(key: TerminalCustomKey): String =
    when {
        key.ctrl && !key.alt -> "\u0008"
        key.alt -> "\u001B\u007F"
        else -> "\u007F"
    }

/** Space 的修饰形态：Ctrl+Space 是 NUL，Alt 带 ESC 前缀。 */
private fun terminalCustomKeySpaceSequence(key: TerminalCustomKey): String =
    when {
        key.ctrl && !key.alt -> "\u0000"
        key.alt -> "\u001B "
        else -> " "
    }

/**
 * 自定义键在管理页行里显示的内容：KEY 显示组合名（如 "Ctrl+Alt+Del"），
 * TEXT 直接显示文本本身（调用方截断）。
 */
internal fun terminalCustomKeyDisplay(key: TerminalCustomKey): String {
    if (key.kind == TerminalCustomKeyKind.TEXT) return key.text
    val main = TERMINAL_CUSTOM_MAIN_KEYS.firstOrNull { it.id == key.mainKey }
        ?: return key.mainKey.ifBlank { "?" }
    return buildList {
        if (key.ctrl) add("Ctrl")
        if (key.alt) add("Alt")
        if (key.shift) add("Shift")
        add(main.display)
    }.joinToString("+")
}

/**
 * 栏上显示的自定义键：只取开关打开的、内容有效的，顺序即管理页里的顺序。
 * 内容无效的（如主键不在表里，旧数据或以后版本才有的主键）不显示在栏上，
 * 但仍存在设置里，管理页里能看到、能改、能删——栏上不留按了没反应的死键。
 */
internal fun visibleTerminalCustomKeys(keys: List<TerminalCustomKey>): List<TerminalCustomKey> =
    keys.filter { it.enabled && terminalCustomKeySendText(it) != null }

/** 可见自定义键占几页：每页 14 个；没有可见键时 0 页，键栏保持原来的 3 页。 */
internal fun terminalCustomKeysPageCount(visibleCount: Int): Int =
    (visibleCount + TERMINAL_CUSTOM_KEYS_PER_PAGE - 1) / TERMINAL_CUSTOM_KEYS_PER_PAGE
