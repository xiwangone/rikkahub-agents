package me.rerere.rikkahub.ui.components.ai

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.toPath
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon

/**
 * 档位文字要不要播过渡动画。拖动中（手指按住滑块）返回 false：档位文字直接画静态
 * 文本，随滑块值即时切换；松手后返回 true，恢复 AnimatedContent 过渡。
 * 拖动中播过渡会让新旧两档文字同帧共存、旧文字溢出压到说明行（重影），见 PickerValueLabel。
 * 真正的 AnimatedContent/静态分支是 Compose 渲染，纯函数测不到判定以外的接线，
 * 接线正确性走模拟器复验（快拖无重影）。
 */
internal fun shouldAnimateLabel(isDragging: Boolean): Boolean = !isDragging

// sheet 的头部：左侧标题与说明，右侧放操作
@Composable
internal fun PickerHeader(
    title: String,
    hint: String,
    modifier: Modifier = Modifier,
    hero: @Composable () -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                autoSize = TextAutoSize.StepBased(minFontSize = 20.sp, maxFontSize = 28.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style =
                    MaterialTheme.typography.headlineMediumEmphasized.copy(
                        fontWeight = FontWeight.Black,
                        lineHeight = 1.2.em,
                        lineBreak = LineBreak.Heading,
                    ),
            )
            Text(
                text = hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        hero()
    }
}

// 选择器 sheet 的紧凑头部：左侧依次是小标题（可省略）、当前选项和说明，右侧放随选项变形的形状
@Composable
internal fun <T : Comparable<T>> PickerValueHeader(
    title: String?,
    value: T,
    hint: String,
    modifier: Modifier = Modifier,
    label: @Composable (T) -> String,
    // 拖动期间档位文字不播过渡动画（见 PickerValueLabel）：调用方在拖动时传 false。
    animateLabel: Boolean = true,
    hero: @Composable () -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            if (title != null) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PickerValueLabel(value = value, label = label, animate = animateLabel)
            Text(
                text = hint,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        hero()
    }
}

// 形状随 index 切换，相邻形状之间用 Morph 连续过渡（收敛为 60.dp 底 + 26.dp 图标）
@Composable
internal fun PickerHero(
    shapes: List<RoundedPolygon>,
    index: Int,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    val morphs = remember(shapes) { shapes.zipWithNext { from, to -> Morph(from, to) } }
    val path = remember { Path() }
    val position by animateFloatAsState(
        targetValue = index.toFloat(),
        animationSpec = MaterialTheme.motionScheme.slowSpatialSpec(),
    )
    val animatedContainerColor by animateColorAsState(
        targetValue = containerColor,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
    )
    val animatedContentColor by animateColorAsState(
        targetValue = contentColor,
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
    )
    val iconSpatialSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val iconEffectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()

    Box(
        modifier =
            modifier
                .size(60.dp)
                .drawBehind {
                    val segment = position.toInt().coerceIn(0, morphs.lastIndex)
                    morphs[segment].toPath(
                        progress = (position - segment).coerceIn(0f, 1f),
                        path = path,
                    )
                    withTransform({
                        rotate(position * 30f)
                        scale(size.width, size.height, pivot = Offset.Zero)
                    }) {
                        drawPath(path, animatedContainerColor)
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = icon,
            transitionSpec = {
                (fadeIn(iconEffectsSpec) + scaleIn(iconSpatialSpec, initialScale = 0.6f)) togetherWith
                    (fadeOut(iconEffectsSpec) + scaleOut(iconSpatialSpec, targetScale = 0.6f))
            },
        ) { targetIcon ->
            Icon(
                imageVector = targetIcon,
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = animatedContentColor,
            )
        }
    }
}

@Composable
private fun <T : Comparable<T>> PickerValueLabel(
    value: T,
    modifier: Modifier = Modifier,
    label: @Composable (T) -> String,
    // 为 false 时不播过渡动画，直接画静态文字。AnimatedContent 的 slide + fade 会让
    // 新旧两档文字同帧共存，快拖时每跨一档就重启一次过渡，滑出的旧文字还会溢出压到
    // 下面的说明行，看起来就是重影。拖动中文字随滑块值即时切换，不需要过渡。
    animate: Boolean = true,
) {
    if (!animate) {
        PickerValueText(value = value, label = label, modifier = modifier)
        return
    }
    val spatialSpec = MaterialTheme.motionScheme.fastSpatialSpec<IntOffset>()
    val effectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = value,
        modifier = modifier,
        transitionSpec = {
            val direction = if (targetState > initialState) 1 else -1
            (slideInVertically(spatialSpec) { it * direction / 2 } + fadeIn(effectsSpec)) togetherWith
                (slideOutVertically(spatialSpec) { -it * direction / 2 } + fadeOut(effectsSpec)) using
                SizeTransform(clip = false)
        },
    ) {
        PickerValueText(value = it, label = label)
    }
}

@Composable
private fun <T : Comparable<T>> PickerValueText(
    value: T,
    modifier: Modifier = Modifier,
    label: @Composable (T) -> String,
) {
    Text(
        text = label(value),
        modifier = modifier,
        autoSize = TextAutoSize.StepBased(minFontSize = 18.sp, maxFontSize = 24.sp),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        style =
            MaterialTheme.typography.headlineSmallEmphasized.copy(
                fontWeight = FontWeight.Black,
                lineHeight = 1.2.em,
                lineBreak = LineBreak.Heading,
            ),
    )
}

// sheet 内子页面的头部：返回按钮加标题
@Composable
internal fun SheetHeader(
    title: String,
    navigationIcon: (@Composable () -> Unit)? = null,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        navigationIcon?.invoke()
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            modifier =
                Modifier
                    .weight(1f)
                    .padding(start = if (navigationIcon == null) 8.dp else 4.dp),
        )
        actions()
    }
}
