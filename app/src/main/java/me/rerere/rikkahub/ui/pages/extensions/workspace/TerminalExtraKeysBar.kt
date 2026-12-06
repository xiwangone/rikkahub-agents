package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
 * 页码步进的边界约定：左滑进下一页（forward=true）页码 +1，右滑回上一页页码 -1；
 * 到边界时夹取，不回绕。HorizontalPager 在手势层同样夹取；抽成纯函数是为单测
 * 覆盖边界，防后续换手势实现时丢边界。
 */
internal fun stepTerminalKeysPage(current: Int, forward: Boolean, pageCount: Int = TERMINAL_KEYS_PAGE_COUNT): Int =
    (current + if (forward) 1 else -1).coerceIn(0, pageCount - 1)

/**
 * 终端扩展键栏，工作区终端与 SSH 主机终端共用。
 *
 * 两页的键位与行为完全一致，只有底色不同：工作区页的栏在 surfaceContainerLow
 * 的通栏上，SSH 页直接落在页面底色上——底色由调用方经 [modifier] 传入。
 * 三页左滑切换（左滑进下一页、右滑回上一页），圆点只指示当前页；粘滞修饰键
 * （CTRL/ALT/SHIFT）的状态在调用方，切页时保持。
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
    modifier: Modifier = Modifier,
) {
    val pagerState = rememberPagerState { TERMINAL_KEYS_PAGE_COUNT }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .then(modifier)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth(),
        ) { page ->
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TERMINAL_KEYS_PAGES[page].forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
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
                                        TerminalExtraKeyAction.TEXT -> onSendText(key.sequence)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        // 页指示圆点：只指示当前页，不可点，翻页只走左滑/右滑。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(TERMINAL_KEYS_PAGE_COUNT) { index ->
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
                // 7 列下长标签（SHIFT）在窄屏上会顶格：5 字及以上再小一号，防裁字。
                style = if (def.label.length >= 5) {
                    MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)
                } else {
                    MaterialTheme.typography.labelSmall
                },
                maxLines = 1,
                softWrap = false,
            )
        },
        modifier = modifier,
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
