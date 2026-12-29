package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.takeOrElse

private const val MATH_INLINE_ID = "math"

/**
 * 公式复制时得到的源码文本：已有定界符的原样保留，裸公式按块级/行内补齐定界符。
 * 块级收到单美元定界时升为双美元，避免复制回去变成行内公式。
 */
internal fun mathSourceText(
    latex: String,
    display: Boolean,
): String {
    val trimmed = latex.trim()
    if (trimmed.isEmpty()) return trimmed
    val isDisplayDelimited =
        (trimmed.length >= 4 && trimmed.startsWith("$$") && trimmed.endsWith("$$")) ||
            (trimmed.startsWith("\\[") && trimmed.endsWith("\\]"))
    val isInlineDelimited =
        (trimmed.startsWith("\\(") && trimmed.endsWith("\\)")) ||
            (trimmed.length >= 2 && trimmed.startsWith("$") && trimmed.endsWith("$") && !trimmed.startsWith("$$"))
    return when {
        isDisplayDelimited -> trimmed
        isInlineDelimited && display && trimmed.startsWith("$") -> {
            "$$" + trimmed.removeSurrounding("$").trim() + "$$"
        }

        isInlineDelimited -> trimmed
        display -> "$$" + trimmed + "$$"
        else -> "$" + trimmed + "$"
    }
}

/**
 * 把公式画成文本里的占位内容，底层文本是公式源码。
 * 这样外层选择容器长按能选中、全选能带上，复制得到的是源码而不是空白；
 * 占位尺寸沿用行内公式已有的 [assumeLatexSize] 估算，绘制仍走 [MathInline]。
 * 尺寸估算失败（公式画不出来）时直接显示源码文本，同样可选中复制。
 */
@Composable
private fun SelectableMathText(
    latex: String,
    display: Boolean,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
) {
    val resolvedFontSize =
        fontSize
            .takeOrElse { LocalTextStyle.current.fontSize }
            .takeOrElse { 16.sp }
    val density = LocalDensity.current
    val source = remember(latex, display) { mathSourceText(latex, display) }
    val size =
        remember(latex, resolvedFontSize, density) {
            with(density) { assumeLatexSize(latex = latex, fontSize = resolvedFontSize.toPx()) }
        }
    // 空公式没有占位底文可写（appendInlineContent 的 alternateText 不能为空串），
    // 直接按普通文本显示，避免空行内占位抛 IllegalArgumentException。
    if (source.isEmpty() || size.width() <= 0 || size.height() <= 0) {
        Text(
            text = source,
            color = LocalContentColor.current,
            fontSize = resolvedFontSize,
            modifier = modifier,
        )
        return
    }
    val annotated =
        remember(source) {
            buildAnnotatedString { appendInlineContent(MATH_INLINE_ID, source) }
        }
    val inlineContent =
        remember(latex, resolvedFontSize, size, density) {
            mapOf(
                MATH_INLINE_ID to
                    InlineTextContent(
                        placeholder =
                            Placeholder(
                                width = with(density) { size.width().toSp() },
                                height = with(density) { size.height().toSp() },
                                placeholderVerticalAlign = PlaceholderVerticalAlign.TextCenter,
                            ),
                        children = { MathInline(latex = latex, fontSize = resolvedFontSize) },
                    ),
            )
        }
    Text(
        text = annotated,
        inlineContent = inlineContent,
        fontSize = resolvedFontSize,
        softWrap = false,
        modifier = modifier,
    )
}

@Composable
fun MathInline(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    selectable: Boolean = false,
) {
    if (selectable) {
        // 独立成段的行内公式（不在段落文本流里）走占位文本，才能被选中复制；
        // 段落内的行内公式由调用方放进文本流占位，这里保持纯绘制避免嵌套占位。
        SelectableMathText(
            latex = latex,
            display = false,
            modifier = modifier,
            fontSize = fontSize,
        )
    } else {
        LatexText(
            latex = latex,
            color = LocalContentColor.current,
            fontSize = fontSize.takeOrElse { LocalTextStyle.current.fontSize },
            modifier = modifier,
        )
    }
}

@Composable
fun MathBlock(
    latex: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
) {
    Box(
        modifier = modifier.padding(8.dp),
    ) {
        SelectableMathText(
            latex = latex,
            display = true,
            fontSize = fontSize,
            modifier =
                Modifier
                    .align(Alignment.Center)
                    .horizontalScroll(
                        rememberScrollState(),
                    ),
        )
    }
}
