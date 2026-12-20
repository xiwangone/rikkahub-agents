package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.unit.dp

/**
 * 全局间距与圆角刻度：设置类页面、多级详情页、编辑器与弹窗共用，
 * 与对话页的卡片/徽标视觉对齐。页面不要再逐处硬编码新的间距数字，
 * 需要新档位先加到这里。
 */
object UiSpacing {
    /** 页面左右边距 */
    val pageHorizontal = 16.dp

    /** 分组（CardGroup）之间 */
    val group = 20.dp

    /** 分组内条目之间 */
    val item = 3.dp

    /** 卡片/表单项内边距 */
    val cardHorizontal = 16.dp
    val cardVertical = 14.dp

    /** 表单字段之间 */
    val field = 12.dp

    /** 同行元素之间 */
    val inline = 10.dp

    /** 紧凑间距（图标与文字、芯片之间） */
    val tight = 8.dp

    /** 更紧凑（标签内元素） */
    val compact = 6.dp

    /** 极小间距（标题行内） */
    val micro = 2.dp

    /** 段落级间距 */
    val section = 16.dp

    /** 标题与正文之间 */
    val titleGap = 4.dp

    /** 分组大圆角（与对话页卡片一致） */
    val cornerLarge = 18.dp

    /** 分组内侧小圆角 */
    val cornerInner = 5.dp

    /** 输入框圆角 */
    val cornerField = 14.dp

    /** 列表图标圆底与字形 */
    val iconContainer = 36.dp
    val iconGlyph = 18.dp
}
