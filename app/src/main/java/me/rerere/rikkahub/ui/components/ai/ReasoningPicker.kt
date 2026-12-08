package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.RoundedPolygon
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import me.rerere.ai.core.ReasoningLevel
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Idea
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.ToggleSurface
import me.rerere.rikkahub.ui.components.ui.icons.ReasoningHigh
import me.rerere.rikkahub.ui.components.ui.icons.ReasoningLow
import me.rerere.rikkahub.ui.components.ui.icons.ReasoningMedium
import kotlin.math.roundToInt

private val levels = ReasoningLevel.entries
private val levelCount = levels.size
private val levelShapes = levels.map { it.shape() }

// 滑块同步的纯判定逻辑（不依赖 Compose 运行时，可用普通 JUnit 测）：

/**
 * 外部档位要不要同步回滑块。
 * 只在未拖动时同步：拖动中（手指按住）跳过，手指位置是权威值，外部档位不得插回。
 */
internal fun shouldSyncExternalLevel(
    isDragging: Boolean,
    sliderIndex: Int,
    externalIndex: Int,
): Boolean = !isDragging && sliderIndex != externalIndex

/**
 * 给定一个整数档位，算出要不要向外提交、提交哪一档。
 * 档位与当前外部档位相同时返回 null（回声更新，直接忽略，不重复提交）。
 * 只在松手时调用（onValueChangeFinished）：拖动中不提交，见 ReasoningPicker。
 */
internal fun levelToSubmit(
    snappedIndex: Int,
    current: ReasoningLevel,
): ReasoningLevel? {
    val level = levels[snappedIndex.coerceIn(0, levelCount - 1)]
    return if (level != current) level else null
}

/**
 * 交互事件对应的拖动状态（纯判定，不依赖 Compose 运行时，可用普通 JUnit 测）。
 * Press 与 Drag 两路都要跟踪：手指按下后拖过阈值时 Press 会先 Cancel，
 * 随后 DragInteraction.Start 才到；只认 Press 会让拖动中 isDragging 变回
 * false，300ms 同步把滑块拉回原档、停住松手本次选择不提交。
 * 无关交互返回 null，调用方保持原值。
 */
internal fun draggingAfter(interaction: Interaction): Boolean? = when (interaction) {
    is PressInteraction.Press -> true
    is PressInteraction.Release, is PressInteraction.Cancel -> false
    is DragInteraction.Start -> true
    is DragInteraction.Stop, is DragInteraction.Cancel -> false
    else -> null
}

/**
 * 外部回写要不要跳过（提交后父级还没追上时的窗口期）。
 * 提交后、父级回写前：滑块值 == 已提交档、外部仍是提交前的旧档 → 跳过，等父级追上，
 * 否则外部回写会把滑块拉回旧档（轻拖松手跳回原选项）。
 * 父级变成第三个值（既不是已提交档也不是旧档）时不同跳过：那是外部改动，外部优先。
 */
internal fun shouldSkipSyncAwaitingParent(
    sliderIndex: Int,
    externalIndex: Int,
    submittedIndex: Int?,
    submittedFromIndex: Int?,
): Boolean =
    submittedIndex != null &&
        sliderIndex == submittedIndex &&
        externalIndex == submittedFromIndex

@Composable
fun ReasoningButton(
    modifier: Modifier = Modifier,
    onlyIcon: Boolean = false,
    reasoningLevel: ReasoningLevel,
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
) {
    var showPicker by remember { mutableStateOf(false) }

    if (showPicker) {
        ReasoningPicker(
            reasoningLevel = reasoningLevel,
            onDismissRequest = { showPicker = false },
            onUpdateReasoningLevel = onUpdateReasoningLevel,
        )
    }

    ToggleSurface(
        checked = reasoningLevel.isEnabled,
        onClick = { showPicker = true },
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = reasoningLevel.icon(),
                    contentDescription = null,
                    // 20.dp：与输入框里的模型品牌标视觉高度对齐（品牌标多为横版，等比后约 20dp）
                    modifier = Modifier.size(24.dp),
                )
            }
            if (!onlyIcon) Text(stringResource(R.string.setting_provider_page_reasoning))
        }
    }
}

@Composable
fun ReasoningPicker(
    reasoningLevel: ReasoningLevel,
    onDismissRequest: () -> Unit = {},
    onUpdateReasoningLevel: (ReasoningLevel) -> Unit,
) {
    val currentIndex = levels.indexOf(reasoningLevel).coerceAtLeast(0)
    // 滑块状态由本组件自持（Slider(state=...)），不用值驱动重载。值驱动的
    // Slider 里点按（onPress）只改内部值、不调 onValueChange：点按后外部的
    // 本地值还是旧档，onValueChangeFinished 读到旧档就判成回声、提交读空，
    // 点按选档直接没反应（1.5.0-alpha26 的 SliderState 字节码：onValueChange
    // 只在 dispatchRawDeltaInternal 里调，onPress 只写内部 valueState）。
    // 自持 state 后，点按与拖动改的是同一个 state，onValueChangeFinished
    // 读 state.value 就是落稳后的最终档。拖动中只更新本地值、不向外提交；
    // 松手后 onValueChangeFinished 提交一次落稳后的最终档，一次手势最多触发
    // 一次父级更新（助手配置 + DataStore 落库 + 聊天页重组），不再每跨一档
    // 就提交一次：既省了拖动中的反复重组（卡顿），也去掉了旧实现里拖动中
    // 按整数刻度提交那路的旧值闭包——那路 effect 以旧 SliderState 为 key、
    // 从不重启，闭包里的 reasoningLevel 是组合时的旧值，回程拖动会被误判
    // 成回声吞掉提交，松手后再被外部回写拉回原档。
    val sliderState = remember {
        // 位置参数（顺序：初值、steps、onValueChangeFinished、valueRange）：
        // 构造器首参数名不是 initialValue，用位置参数最稳。
        // onValueChangeFinished 不在这里传，下面每次组合重设，保证闭包最新。
        SliderState(
            currentIndex.toFloat(),
            levelCount - 2,
            null,
            0f..(levelCount - 1).toFloat(),
        )
    }
    val interactionSource = remember { MutableInteractionSource() }
    val hapticFeedback = LocalHapticFeedback.current
    val previewLevel = levels[sliderState.value.roundToInt().coerceIn(0, levelCount - 1)]

    // 拖动中不回写外部档位；松手后由档位变化自然同步。
    // 此处刻意**不在** Release 回调里强行写滑块值：那个回调闭包捕获的是组合时的
    // currentIndex，拖动期间已过期，强写会把滑块拉回旧档位。
    var isDragging by remember { mutableStateOf(false) }
    // 最近一次提交的档位与提交时的外部档（见 shouldSkipSyncAwaitingParent）。
    var submittedIndex by remember { mutableStateOf<Int?>(null) }
    var submittedFromIndex by remember { mutableStateOf<Int?>(null) }

    // 外部档位回写要等档位稳定再同步：快拖时外部档位会连变多次（burst），
    // 若每次变化都立即回写，滑块会被拉回已越过的中间档位，表现为松手后还在跳。
    // LaunchedEffect 在 currentIndex 变化时重启并取消等待中的 delay，
    // 只有档位稳定 300ms 后才真正同步一次最终档；300ms 内 fling 已基本落稳，
    // 同步写的是最终档（fling 的落点），不会把滑块往回拉。
    // delay 后的外部档、拖动状态、滑块值一律取最新值（latestReasoningLevel /
    // sliderState.value / isDragging），不用组合时捕获的旧值。
    val latestReasoningLevel by rememberUpdatedState(reasoningLevel)
    LaunchedEffect(currentIndex, isDragging) {
        delay(300)
        val freshExternalIndex = levels.indexOf(latestReasoningLevel).coerceAtLeast(0)
        val sliderIndex = sliderState.value.roundToInt()
        val awaitingParent =
            shouldSkipSyncAwaitingParent(
                sliderIndex = sliderIndex,
                externalIndex = freshExternalIndex,
                submittedIndex = submittedIndex,
                submittedFromIndex = submittedFromIndex,
            )
        if (!awaitingParent &&
            shouldSyncExternalLevel(isDragging, sliderIndex, freshExternalIndex)
        ) {
            sliderState.value = freshExternalIndex.toFloat()
        }
        if (freshExternalIndex == submittedIndex) {
            submittedIndex = null
            submittedFromIndex = null
        }
    }

    // 用交互源跟踪拖动状态：拖动期间手上的位置是权威值，外部档位不得插回。
    // 拖动状态同时控制档位文字是否播过渡动画（拖动中静态文字，松手后才播）。
    // Press 与 Drag 两路都要认（见 draggingAfter）：拖过阈值时 Press 先 Cancel，
    // 随后 Drag Start 才到；只认 Press 会让拖动中 isDragging 变回 false。
    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction ->
            draggingAfter(interaction)?.let { isDragging = it }
        }
    }

    LaunchedEffect(sliderState) {
        snapshotFlow { sliderState.value.roundToInt() }
            .drop(1)
            .collect { hapticFeedback.performHapticFeedback(HapticFeedbackType.SegmentTick) }
    }

    // 松手提交：每次组合都重设 onValueChangeFinished，保证闭包里的外部档位
    // 是最新的（remember 里的初始回调会捕获旧档位）。它在手势结束、落位动画
    // 完成后才回调，读 state.value 就是落稳后的最终档，不是松手瞬间的中间值。
    // 点按同样走这里（点按改 state.value，与拖动同一路），一次手势只提交一次。
    sliderState.onValueChangeFinished = {
        levelToSubmit(sliderState.value.roundToInt(), latestReasoningLevel)
            ?.let { level ->
                submittedFromIndex = levels.indexOf(latestReasoningLevel)
                submittedIndex = levels.indexOf(level)
                onUpdateReasoningLevel(level)
            }
    }

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState =
            rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PickerValueHeader(
                title = stringResource(R.string.reasoning_picker_title),
                value = previewLevel,
                hint = stringResource(R.string.reasoning_picker_hint),
                label = { it.label() },
                // 拖动中档位文字不播过渡动画：AnimatedContent 的 slide + fade 会让新旧
                // 两档文字同帧共存，快拖时每跨一档就重启一次过渡，旧文字滑出时溢出压到
                // 说明行，看起来就是重影。静态文字随滑块值即时切换，无残影。
                animateLabel = shouldAnimateLabel(isDragging),
            ) {
                PickerHero(
                    shapes = levelShapes,
                    index = levels.indexOf(previewLevel),
                    icon = previewLevel.icon(),
                    containerColor =
                        when {
                            !previewLevel.isEnabled -> MaterialTheme.colorScheme.surfaceContainerHighest
                            previewLevel >= ReasoningLevel.HIGH -> MaterialTheme.colorScheme.primary
                            else -> MaterialTheme.colorScheme.primaryContainer
                        },
                    contentColor =
                        when {
                            !previewLevel.isEnabled -> MaterialTheme.colorScheme.onSurfaceVariant
                            previewLevel >= ReasoningLevel.HIGH -> MaterialTheme.colorScheme.onPrimary
                            else -> MaterialTheme.colorScheme.onPrimaryContainer
                        },
                )
            }

            Slider(
                state = sliderState,
                modifier = Modifier.fillMaxWidth(),
                interactionSource = interactionSource,
                thumb = {
                    SliderDefaults.Thumb(
                        interactionSource = interactionSource,
                        thumbSize = DpSize(4.dp, 48.dp),
                    )
                },
                track = { state ->
                    SliderDefaults.Track(
                        sliderState = state,
                        trackCornerSize = 12.dp,
                        modifier = Modifier.height(36.dp),
                    )
                },
            )
        }
    }
}

private fun ReasoningLevel.icon(): ImageVector =
    when (this) {
        ReasoningLevel.OFF -> HugeIcons.Idea
        ReasoningLevel.AUTO -> HugeIcons.Idea01
        ReasoningLevel.LOW -> ReasoningLow
        ReasoningLevel.MEDIUM -> ReasoningMedium
        ReasoningLevel.HIGH -> ReasoningHigh
        ReasoningLevel.XHIGH -> ReasoningHigh
        ReasoningLevel.MAX -> ReasoningHigh
    }

private fun ReasoningLevel.shape(): RoundedPolygon =
    when (this) {
        ReasoningLevel.OFF -> MaterialShapes.Circle
        ReasoningLevel.AUTO -> MaterialShapes.Cookie4Sided
        ReasoningLevel.LOW -> MaterialShapes.Cookie6Sided
        ReasoningLevel.MEDIUM -> MaterialShapes.Cookie7Sided
        ReasoningLevel.HIGH -> MaterialShapes.Cookie9Sided
        ReasoningLevel.XHIGH -> MaterialShapes.Cookie12Sided
        ReasoningLevel.MAX -> MaterialShapes.SoftBurst
    }

@Composable
private fun ReasoningLevel.label(): String =
    when (this) {
        ReasoningLevel.OFF -> stringResource(R.string.reasoning_off)
        ReasoningLevel.AUTO -> stringResource(R.string.reasoning_auto)
        ReasoningLevel.LOW -> stringResource(R.string.reasoning_light)
        ReasoningLevel.MEDIUM -> stringResource(R.string.reasoning_medium)
        ReasoningLevel.HIGH -> stringResource(R.string.reasoning_heavy)
        ReasoningLevel.XHIGH -> stringResource(R.string.reasoning_xhigh)
        ReasoningLevel.MAX -> stringResource(R.string.reasoning_max)
    }

@Composable
@Preview(showBackground = true)
private fun ReasoningPickerPreview() {
    MaterialTheme {
        var level by remember { mutableStateOf(ReasoningLevel.AUTO) }
        ReasoningPicker(
            reasoningLevel = level,
            onUpdateReasoningLevel = { level = it },
        )
    }
}
