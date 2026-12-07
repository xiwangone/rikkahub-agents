package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.TerminalCustomKey

/** 键栏页数：主区 / 符号·次要 / F 键。 */
internal const val TERMINAL_KEYS_PAGE_COUNT = 3

/**
 * F 键转义序列（xterm 标准）。核对来源：Termux terminal-emulator 0.118.0 的 KeyHandler：
 * F1–F4 为 SS3（ESC O P/Q/R/S），F5–F12 为 CSI（ESC [ n ~）。
 * 直发进会话后由远端程序按 terminfo 解析，终端模拟器本身不解析输入侧序列。
 */
internal val TERMINAL_FUNCTION_KEY_SEQUENCES: Map<String, String> = mapOf(
    "F1" to "\u001BOP",
    "F2" to "\u001BOQ",
    "F3" to "\u001BOR",
    "F4" to "\u001BOS",
    "F5" to "\u001B[15~",
    "F6" to "\u001B[17~",
    "F7" to "\u001B[18~",
    "F8" to "\u001B[19~",
    "F9" to "\u001B[20~",
    "F10" to "\u001B[21~",
    "F11" to "\u001B[23~",
    "F12" to "\u001B[24~",
)

/** 键的发送方式：直发文本/转义序列，或切换调用方持有的粘滞修饰键。 */
internal enum class TerminalExtraKeyAction {
    TEXT,
    CONTROL_TOGGLE,
    ALT_TOGGLE,
    SHIFT_TOGGLE,
}

/** 扩展键栏里的一个键。highlighted 用于箭头 4 键成组区分。 */
internal data class TerminalExtraKeyDef(
    val label: String,
    val action: TerminalExtraKeyAction = TerminalExtraKeyAction.TEXT,
    val sequence: String = "",
    val highlighted: Boolean = false,
)

private fun textKey(label: String, sequence: String, highlighted: Boolean = false) =
    TerminalExtraKeyDef(label, TerminalExtraKeyAction.TEXT, sequence, highlighted)

private fun toggleKey(label: String, action: TerminalExtraKeyAction) =
    TerminalExtraKeyDef(label, action)

/**
 * 三页键位表：每页两行、每行 7 列。箭头在第 1 页右下角成倒T：↑ 在第 1 行第 6 列，
 * 正对第 2 行第 6 列的 ↓。
 *
 * 第 3 页第 2 行最后两格放 ⌃L 与 -：第 1/2 页已满 7 列无处可放，空着会丢键。
 * PgUp/PgDn、INS/DEL 的序列与 Termux KeyHandler 一致（CSI n ~）。
 */
internal val TERMINAL_KEYS_PAGES: List<List<List<TerminalExtraKeyDef>>> = listOf(
    // 第 1 页：主区
    listOf(
        listOf(
            textKey("ESC", "\u001B"),
            textKey("TAB", "\t"),
            toggleKey("CTRL", TerminalExtraKeyAction.CONTROL_TOGGLE),
            toggleKey("ALT", TerminalExtraKeyAction.ALT_TOGGLE),
            textKey("⌃C", "\u0003"),
            textKey("↑", "\u001B[A", highlighted = true),
            textKey("⌃D", "\u0004"),
        ),
        listOf(
            textKey("HOME", "\u001B[H"),
            textKey("END", "\u001B[F"),
            textKey("PgUp", "\u001B[5~"),
            textKey("PgDn", "\u001B[6~"),
            textKey("←", "\u001B[D", highlighted = true),
            textKey("↓", "\u001B[B", highlighted = true),
            textKey("→", "\u001B[C", highlighted = true),
        ),
    ),
    // 第 2 页：符号·次要
    listOf(
        listOf(
            toggleKey("SHIFT", TerminalExtraKeyAction.SHIFT_TOGGLE),
            textKey("INS", "\u001B[2~"),
            textKey("DEL", "\u001B[3~"),
            textKey(":", ":"),
            textKey("/", "/"),
            textKey("|", "|"),
            textKey("~", "~"),
        ),
        listOf(
            textKey("⌃Z", "\u001A"),
            textKey("`", "`"),
            textKey("\\", "\\"),
            textKey("[", "["),
            textKey("]", "]"),
            textKey("{", "{"),
            textKey("}", "}"),
        ),
    ),
    // 第 3 页：F 键
    listOf(
        listOf("F1", "F2", "F3", "F4", "F5", "F6", "F7").map { label ->
            textKey(label, TERMINAL_FUNCTION_KEY_SEQUENCES.getValue(label))
        },
        listOf("F8", "F9", "F10", "F11", "F12").map { label ->
            textKey(label, TERMINAL_FUNCTION_KEY_SEQUENCES.getValue(label))
        } + listOf(textKey("⌃L", "\u000C"), textKey("-", "-")),
    ),
)

/**
 * 键栏内置键按粘滞修饰键改写后的序列（xterm 惯例，与 Termux KeyHandler 同口径）。
 *
 * 键栏的键是直接把固定序列写进会话的，不经过 TerminalView 的 KeyEvent 路径，
 * TerminalView 读到的 SHIFT/CTRL/ALT 对它们不起作用，所以在这里自己拼：
 * 修饰键参数 mod = 1 + shift + 2*alt + 4*ctrl（同 [terminalCustomKeySendText]），有修饰键时
 * - 方向键/HOME/END（CSI <letter>）→ CSI 1;<mod><letter>，如 Shift+↑ = ESC[1;2A；
 * - PgUp/PgDn/INS/DEL/F5–F12（CSI <n>~）→ CSI <n>;<mod>~；
 * - F1–F4（SS3 <letter>）→ CSI 1;<mod><letter>（Termux/xterm 带修饰时改走 CSI）；
 * - TAB：Shift → 反向制表 CSI Z，Alt → 前缀 ESC，Ctrl 不改。
 * 其余键（ESC、⌃C/⌃D 等控制码、符号）原样发出，不受修饰键影响。
 */
internal fun terminalExtraKeyModifiedSequence(
    sequence: String,
    ctrl: Boolean,
    alt: Boolean,
    shift: Boolean,
): String {
    val mod = 1 + (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
    if (mod == 1) return sequence
    if (sequence == "\t") {
        val tab = if (shift) "\u001B[Z" else "\t"
        return if (alt) "\u001B$tab" else tab
    }
    TERMINAL_CSI_LETTER_KEY.matchEntire(sequence)?.let { return "\u001B[1;$mod${it.groupValues[1]}" }
    TERMINAL_CSI_TILDE_KEY.matchEntire(sequence)?.let { return "\u001B[${it.groupValues[1]};$mod~" }
    TERMINAL_SS3_KEY.matchEntire(sequence)?.let { return "\u001B[1;$mod${it.groupValues[1]}" }
    return sequence
}

private val TERMINAL_CSI_LETTER_KEY = Regex("\u001B\\[([ABCDHF])")
private val TERMINAL_CSI_TILDE_KEY = Regex("\u001B\\[(\\d+)~")
private val TERMINAL_SS3_KEY = Regex("\u001BO([PQRS])")

/**
 * 页码步进的边界约定：左滑进下一页（forward=true）页码 +1，右滑回上一页页码 -1；
 * 到边界时夹取，不回绕。HorizontalPager 在手势层同样夹取；抽成纯函数是为单测
 * 覆盖边界，防后续换手势实现时丢边界。
 */
internal fun stepTerminalKeysPage(current: Int, forward: Boolean, pageCount: Int = TERMINAL_KEYS_PAGE_COUNT): Int =
    (current + if (forward) 1 else -1).coerceIn(0, pageCount - 1)

/**
 * 键标签字号：按标签长度分档（7 列等宽芯片，标签越长字越小）。
 *
 * 11sp 是 labelSmall 的默认字号；8sp 是下限，再小就看不清了，超长标签
 * 靠省略号兜底（见 [TerminalExtraKey]）。分档只看字符数：键标签全是
 * 短词/符号，最长的是自定义键的任意文本，9 字以内都能完整显示。
 */
internal fun terminalKeyLabelFontSize(label: String): TextUnit =
    when (label.length) {
        in 0..2 -> 11.sp
        in 3..4 -> 10.sp
        in 5..6 -> 9.sp
        else -> 8.sp
    }

/**
 * 键栏切页签时恢复的页码：存的页码夹取到当前总页数内（自定义键删光/隐藏后
 * 总页数回落，存的页码可能越界）；没存过的页签从第 1 页开始。
 */
internal fun terminalKeyBarRestorePage(savedPage: Int, totalPages: Int): Int =
    savedPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))

/** 页签 → 页码表的保存形式：按 [页签 id, 页码, 页签 id, 页码, …] 拍平成 Long 列表。 */
private val TERMINAL_PAGE_BY_TAB_SAVER: Saver<SnapshotStateMap<Long, Int>, Any> =
    listSaver(
        save = { map -> map.flatMap { (tab, page) -> listOf(tab, page.toLong()) } },
        restore = { flat ->
            mutableStateMapOf<Long, Int>().apply {
                flat.chunked(2).forEach { pair -> if (pair.size == 2) put(pair[0], pair[1].toInt()) }
            }
        },
    )

/**
 * 终端扩展键栏，工作区终端与 SSH 主机终端共用。
 *
 * 两页的键位与行为完全一致，只有底色不同：工作区页的栏在 surfaceContainerLow
 * 的通栏上，SSH 页直接落在页面底色上——底色由调用方经 [modifier] 传入。
 * 三页左滑切换（左滑进下一页、右滑回上一页），圆点只指示当前页；粘滞修饰键
 * （CTRL/ALT/SHIFT）的状态在调用方，切页时保持。
 *
 * 自定义键在内置三页之后另起页：可见自定义键每 14 个一页，没有可见键时
 * 只有内置三页（不留空白页）；圆点随总页数变。自定义键与内置键同一样式，
 * 按键即发：组合键发转义序列（不带换行），文本键原样加换行执行。
 * 圆点行右端的 + 号进自定义键管理页——常驻入口，零自定义键时也进得去。
 *
 * 页码按页签记（[tabId]）：工作区终端切页签时，回来恢复该页签上次的页码；
 * 不传页签 id（SSH 单会话）则不记，只在总页数回落时拉回最后一页。
 *
 * 手势不冲突：键栏是终端视图下方的独立区域，左滑只在键栏内生效；终端视图的
 * 点按聚焦、长按选择、滚动回滚在各自区域内，不经过键栏。
 */
@Composable
internal fun TerminalExtraKeysBar(
    controlDown: Boolean,
    altDown: Boolean,
    shiftDown: Boolean,
    onControlToggle: () -> Unit,
    onAltToggle: () -> Unit,
    onShiftToggle: () -> Unit,
    onSendText: (String) -> Unit,
    customKeys: List<TerminalCustomKey> = emptyList(),
    onManageCustomKeys: () -> Unit = {},
    tabId: Long? = null,
    modifier: Modifier = Modifier,
) {
    val visibleCustomKeys = visibleTerminalCustomKeys(customKeys)
    val customPageCount = terminalCustomKeysPageCount(visibleCustomKeys.size)
    val totalPages = TERMINAL_KEYS_PAGE_COUNT + customPageCount
    // 自定义页的键位表：可见键每 14 个一页、每页两行每行 7 列，与内置页同格。
    val customPages: List<List<List<TerminalExtraKeyDef>>> =
        visibleCustomKeys.chunked(TERMINAL_CUSTOM_KEYS_PER_PAGE).map { pageKeys ->
            pageKeys.chunked(7).map { rowKeys ->
                rowKeys.map { key ->
                    textKey(key.label, terminalCustomKeySendText(key) ?: "")
                }
            }
        }
    val pagerState = rememberPagerState { totalPages }
    // 页码按页签记：切页签时恢复该页签上次的页码；总页数回落（自定义键删光/隐藏）
    // 时存的页码可能越界，夹取到最后一页。没有页签记忆时（SSH 单会话）保持
    // 当前页，只在越界时拉回最后一页。
    // 用 rememberSaveable：进快捷命令/自定义键管理页再返回时 composition 会重建，
    // 只用 remember 的话记录丢失，回来就被拉回第 1 页（pagerState 自己是能恢复的）。
    val pageByTab = rememberSaveable(saver = TERMINAL_PAGE_BY_TAB_SAVER) { mutableStateMapOf<Long, Int>() }
    LaunchedEffect(tabId, totalPages) {
        val target = if (tabId == null) {
            pagerState.currentPage.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
        } else {
            terminalKeyBarRestorePage(pageByTab[tabId] ?: 0, totalPages)
        }
        if (pagerState.currentPage != target) pagerState.scrollToPage(target)
    }
    // 用户翻页后把页码记到当前页签名下，下次切回来恢复。
    LaunchedEffect(pagerState.currentPage) {
        tabId?.let { pageByTab[it] = pagerState.currentPage }
    }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(modifier)
                .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth(),
        ) { page ->
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val rows =
                    if (page < TERMINAL_KEYS_PAGE_COUNT) {
                        TERMINAL_KEYS_PAGES[page]
                    } else {
                        customPages[page - TERMINAL_KEYS_PAGE_COUNT]
                    }
                rows.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        row.forEach { key ->
                            TerminalExtraKey(
                                def = key,
                                selected = when (key.action) {
                                    TerminalExtraKeyAction.CONTROL_TOGGLE -> controlDown
                                    TerminalExtraKeyAction.ALT_TOGGLE -> altDown
                                    TerminalExtraKeyAction.SHIFT_TOGGLE -> shiftDown
                                    TerminalExtraKeyAction.TEXT -> false
                                },
                                onClick = {
                                    when (key.action) {
                                        TerminalExtraKeyAction.CONTROL_TOGGLE -> onControlToggle()
                                        TerminalExtraKeyAction.ALT_TOGGLE -> onAltToggle()
                                        TerminalExtraKeyAction.SHIFT_TOGGLE -> onShiftToggle()
                                        // 内置键按粘滞修饰键改写（SHIFT+TAB、CTRL+↑ 等）；修饰键保持点亮，
                                        // 与 CTRL/ALT 现有行为一致（再点一次才熄灭）。自定义键自带修饰组合，原样发。
                                        TerminalExtraKeyAction.TEXT -> onSendText(
                                            if (page < TERMINAL_KEYS_PAGE_COUNT) {
                                                terminalExtraKeyModifiedSequence(
                                                    key.sequence,
                                                    ctrl = controlDown,
                                                    alt = altDown,
                                                    shift = shiftDown,
                                                )
                                            } else {
                                                key.sequence
                                            },
                                        )
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        // 自定义页末行不满 7 个时用空白占位补齐：键宽与内置行一致，
                        // 不会因键少而被拉宽；内置行恒为 7 个，补 0 个。
                        repeat((7 - row.size).coerceAtLeast(0)) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        // 页指示圆点：只指示当前页，不可点，翻页只走左滑/右滑；右端 + 号进管理页。
        Box(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.align(Alignment.Center),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(totalPages) { index ->
                    Box(
                        modifier =
                            Modifier
                                .padding(horizontal = 3.dp)
                                .size(6.dp)
                                .background(
                                    color = if (index == pagerState.currentPage) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                                    },
                                    shape = CircleShape,
                                ),
                    )
                }
            }
            IconButton(
                onClick = onManageCustomKeys,
                modifier =
                    Modifier
                        .align(Alignment.CenterEnd)
                        .size(28.dp),
            ) {
                Icon(
                    HugeIcons.Add01,
                    contentDescription = stringResource(R.string.terminal_custom_keys_add_title),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun TerminalExtraKey(
    def: TerminalExtraKeyDef,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                def.label,
                // 标签按长度分档缩小（见 terminalKeyLabelFontSize），再加居中与省略号兜底。
                // 芯片默认的标签侧边距是 contentPadding（8dp）+ 排列间距（8dp）共 16dp，
                // 7 列等宽芯片只剩约 15dp 给标签，3 字标签都会被切；改成 2dp + 0dp 后
                // 标签有约 46dp，SHIFT（5 字）与 gitstatus（9 字）都能完整显示。
                // 标签在芯片内居中：默认是左对齐，超长时只切右沿，居中 + 省略号
                // 才不会出现半个字贴在芯片边上的样子。
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = terminalKeyLabelFontSize(def.label),
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        },
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(0.dp),
        contentPadding = PaddingValues(horizontal = 2.dp),
        colors = if (def.highlighted) {
            // 箭头 4 键成组：容器色用 secondaryContainer，在亮/暗主题下都可读。
            FilterChipDefaults.filterChipColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                labelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        } else {
            FilterChipDefaults.filterChipColors()
        },
    )
}
