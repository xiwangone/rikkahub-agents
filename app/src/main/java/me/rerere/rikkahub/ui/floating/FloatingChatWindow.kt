package me.rerere.rikkahub.ui.floating

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dokar.sonner.rememberToasterState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.message.ChatMessageReasoningStep
import me.rerere.rikkahub.ui.components.message.ChatMessageServerToolStep
import me.rerere.rikkahub.ui.components.message.ChatMessageToolStep
import me.rerere.rikkahub.ui.components.message.MessagePartBlock
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.ThinkingStepsSummary
import me.rerere.rikkahub.ui.components.message.timelineStepComposeKey
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.context.LocalHasActivityWindow
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.NoopActivityResultRegistryOwner
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.readStringPreference
import me.rerere.rikkahub.ui.hooks.rememberAmoledDarkMode
import me.rerere.rikkahub.ui.hooks.rememberCurrentColorMode
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.LocalExtendColors
import me.rerere.rikkahub.ui.theme.Typography
import me.rerere.rikkahub.ui.theme.darkExtendColors
import me.rerere.rikkahub.ui.theme.findPresetTheme
import me.rerere.rikkahub.ui.theme.findThemeById
import me.rerere.rikkahub.ui.theme.lightExtendColors

internal data class FloatingToolAction(
    val callId: String,
    val name: String,
    val input: String,
    val askUser: Boolean,
)

internal data class FloatingWindowState(
    val title: String,
    val status: String,
    val reply: UIMessage?,
    val elapsedLabel: String?,
    val steps: List<MessagePartBlock>,
    val queuedLabel: String,
    val queuePaused: Boolean,
    val multiSession: Boolean,
    val failure: String?,
    val tools: List<FloatingToolAction>,
    val conversationKey: String = "",
    val generating: Boolean = false,
)

// 与会话页一致：停在底部附近才跟随生成内容，用户上滑查看后不抢滚动位置。
internal fun floatingIsNearBottom(value: Int, maxValue: Int, thresholdPx: Int = 96): Boolean =
    maxValue - value <= thresholdPx

internal fun floatingShouldFollow(pinnedToBottom: Boolean, generating: Boolean): Boolean =
    pinnedToBottom && generating

/** ScrollState 布局前 maxValue 为 Int.MAX_VALUE，不能当成可滚动。 */
internal fun floatingIsScrollable(maxValue: Int): Boolean =
    maxValue in 1 until Int.MAX_VALUE

/**
 * 滚动事件后的贴底状态。只有真正在滚动时才按位置重算；初始的
 * isScrollInProgress=false 发射（以及滚动结束事件）不能把默认贴底
 * 打掉，否则内容超出一屏时一打开就不跟随。maxValue 尚未布局
 * （Int.MAX_VALUE）时同样保持原状态。
 */
internal fun floatingPinnedAfterScrollEvent(
    scrolling: Boolean,
    value: Int,
    maxValue: Int,
    previous: Boolean,
): Boolean = when {
    !scrolling -> previous
    maxValue == Int.MAX_VALUE -> previous
    else -> floatingIsNearBottom(value, maxValue)
}

internal fun floatingShowJumper(
    recentScroll: Boolean,
    scrolling: Boolean,
    settingEnabled: Boolean,
    scrollable: Boolean,
): Boolean = recentScroll && !scrolling && settingEnabled && scrollable

// 与会话页思考链同一折叠口径：卡片样式留尾部两步，文本样式只留摘要与等待审批的步骤。
internal fun floatingCollapsedVisibleCount(
    style: ChainOfThoughtStyle,
    stepCount: Int,
    pendingStepCount: Int,
): Int = when (style) {
    ChainOfThoughtStyle.CARD -> 2
    ChainOfThoughtStyle.TEXT -> if (stepCount == 1) 1 else pendingStepCount
}

/**
 * Resolves the active Material3 [ColorScheme] for floating overlay surfaces, matching
 * [me.rerere.rikkahub.ui.theme.RikkahubTheme] (dynamic color, custom/preset theme, dark mode, AMOLED dark).
 */
internal fun resolveFloatingColorScheme(
    context: Context,
    settings: Settings,
    darkOverride: Boolean? = null,
    amoledOverride: Boolean? = null,
): ColorScheme {
    val rawColorMode = context.readStringPreference("colorMode", ColorMode.SYSTEM.name)
    val colorMode = ColorMode.entries.firstOrNull { it.name == rawColorMode } ?: ColorMode.SYSTEM
    val systemDark =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    val dark =
        darkOverride
            ?: when (colorMode) {
                ColorMode.SYSTEM -> systemDark
                ColorMode.LIGHT -> false
                ColorMode.DARK -> true
            }
    val amoled = amoledOverride ?: context.readBooleanPreference("amoledDark", false)
    val baseScheme =
        when {
            settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            else ->
                (
                    findThemeById(settings.themeId, settings.customThemes)
                        ?: findPresetTheme(settings.themeId)
                ).getColorScheme(dark)
        }
    return if (dark && amoled) {
        baseScheme.copy(
            background = Color.Black,
            surface = Color.Black,
        )
    } else {
        baseScheme
    }
}

@Composable
internal fun FloatingChatWindow(
    state: FloatingWindowState,
    settings: Settings,
    draft: String,
    onDraftChange: (String) -> Unit,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    onOpen: () -> Unit,
    onSwitch: () -> Unit,
    onResumeQueue: () -> Unit,
    onSend: (String) -> Unit,
    onCancel: () -> Unit,
    onApprove: (FloatingToolAction) -> Unit,
    onDeny: (FloatingToolAction) -> Unit,
) {
    val colorMode = rememberCurrentColorMode()
    val dark =
        when (colorMode) {
            ColorMode.SYSTEM -> isSystemInDarkTheme()
            ColorMode.LIGHT -> false
            ColorMode.DARK -> true
        }
    val amoledDarkMode by rememberAmoledDarkMode()
    val context = LocalContext.current
    LaunchedEffect(state.tools.size, state.generating, state.status) {
        if (state.generating || state.tools.isNotEmpty()) {
            AppLog.i(
                "FloatingChatWindow",
                "render tools=${state.tools.size} generating=${state.generating} status=${state.status} " +
                    "names=${state.tools.joinToString(",") { it.name }}",
            )
        }
    }
    // 生成中保持亮屏：收起时 panel 是 GONE，标志不起作用；手动按电源键锁屏不受影响。
    val view = LocalView.current
    DisposableEffect(view, state.generating) {
        view.keepScreenOn = state.generating
        onDispose { view.keepScreenOn = false }
    }
    val uriHandler =
        remember(context) {
            object : UriHandler {
                override fun openUri(uri: String) {
                    runCatching {
                        val target = Uri.parse(uri)
                        val scheme = target.scheme?.lowercase()
                        if ((scheme == "http" || scheme == "https") && !target.host.isNullOrBlank()) {
                            context.applicationContext.startActivity(
                                Intent(Intent.ACTION_VIEW, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                }
            }
        }
    val appTheme =
        remember(settings.themeId, settings.customThemes, settings.dynamicColor, dark, amoledDarkMode) {
            resolveFloatingColorScheme(
                context = context,
                settings = settings,
                darkOverride = dark,
                amoledOverride = amoledDarkMode,
            )
        }
    val monospaceBodySmall =
        MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    // 悬浮窗是独立 Compose 树：提示条要自带一份，否则渲染带图表/表格的消息时
    // 读到 LocalToaster 的默认值会直接退出。
    val toaster = rememberToasterState()
    CompositionLocalProvider(
        // 悬浮窗没有宿主 Activity：给结果启动器一个空注册表，避免渲染带表格/代码块的消息时退出
        LocalActivityResultRegistryOwner provides NoopActivityResultRegistryOwner,
        // Service 上下文没有 Activity token：共享组件的弹窗降级为页内展开（#40）
        LocalHasActivityWindow provides false,
        LocalToaster provides toaster,
        LocalSettings provides settings,
        LocalDarkMode provides dark,
        LocalExtendColors provides if (dark) darkExtendColors() else lightExtendColors(),
        LocalUriHandler provides uriHandler,
    ) {
        MaterialExpressiveTheme(
            colorScheme = appTheme,
            typography = Typography,
            motionScheme = MotionScheme.expressive(),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 6.dp,
                shadowElevation = 12.dp,
            ) {
                Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            state.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        FilledTonalButton(
                            onClick = onOpen,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text(
                                stringResource(R.string.floating_chat_open_session),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        IconButton(
                            onClick = onMinimize,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowDown01,
                                contentDescription = stringResource(R.string.floating_chat_minimize),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = stringResource(R.string.floating_chat_close),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Text(
                        state.status,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    state.failure?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )
                    }
                    val scrollState = rememberScrollState()
                    // 停在底部时跟随生成内容（同会话页）；用户上滑后停跟随，滑回底部恢复。
                    var pinnedToBottom by remember(state.conversationKey) { mutableStateOf(true) }
                    var recentScroll by remember(state.conversationKey) { mutableStateOf(false) }
                    // 贴底判定只认滚动中的位置：初始 false 发射不打掉默认贴底。
                    // recentScroll 的隐藏计时单独一个 effect——若在 collect 里
                    // delay，后续滚动事件会被 snapshotFlow 合并吞掉，箭头永不出现。
                    LaunchedEffect(scrollState) {
                        snapshotFlow { scrollState.isScrollInProgress to scrollState.value }
                            .collect { (scrolling, value) ->
                                pinnedToBottom = floatingPinnedAfterScrollEvent(
                                    scrolling = scrolling,
                                    value = value,
                                    maxValue = scrollState.maxValue,
                                    previous = pinnedToBottom,
                                )
                                if (scrolling) recentScroll = true
                            }
                    }
                    LaunchedEffect(recentScroll, scrollState.isScrollInProgress) {
                        if (recentScroll && !scrollState.isScrollInProgress) {
                            delay(1500)
                            recentScroll = false
                        }
                    }
                    LaunchedEffect(scrollState, state.generating, pinnedToBottom) {
                        if (floatingShouldFollow(pinnedToBottom, state.generating)) {
                            snapshotFlow { scrollState.maxValue }.collect { max ->
                                if (!scrollState.isScrollInProgress && floatingIsScrollable(max)) {
                                    scrollState.scrollTo(max)
                                }
                            }
                        }
                    }
                    // 状态行与滚动区之间留间隔并裁剪滚动区：滚动正文的半行
                    // 不能压到状态行字形上。
                    Spacer(Modifier.height(6.dp))
                    Box(modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                    ChatFontProvider(displaySetting = settings.displaySetting) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(scrollState)
                                .padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.elapsedLabel?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (state.reply == null) {
                            Text(
                                stringResource(R.string.floating_chat_no_reply),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        state.steps.forEach { block ->
                            when (block) {
                                is MessagePartBlock.ContentBlock -> {
                                    when (val part = block.part) {
                                        is UIMessagePart.Text ->
                                            // 与会话页一致：跟随助手气泡开关与不透明度设置
                                            if (settings.displaySetting.showAssistantBubble) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                                                        .copy(alpha = settings.displaySetting.bubbleOpacity),
                                                    shape = MaterialTheme.shapes.large,
                                                ) {
                                                    MarkdownBlock(
                                                        content = part.text,
                                                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                                                    )
                                                }
                                            } else {
                                                MarkdownBlock(
                                                    content = part.text,
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                        // Media cards are intentionally not embedded in this background-only surface.
                                        else -> Unit
                                    }
                                }
                                is MessagePartBlock.ThinkingBlock -> {
                                    if (block.steps.isNotEmpty()) {
                                        // 与会话页同一套思考链渲染：同折叠口径、同摘要、同步骤组件，
                                        // 不再自绘全展开。审批仍走下方悬浮窗卡片（只给批准一次/拒绝）。
                                        val isReasoningOnlyBlock =
                                            block.steps.all { it is ThinkingStep.ReasoningStep }
                                        val firstPendingIndex =
                                            block.steps.indexOfFirst {
                                                it is ThinkingStep.ToolStep &&
                                                    (
                                                        it.tool.approvalState is ToolApprovalState.Pending ||
                                                            (it.tool.toolName == "ask_user" && !it.tool.isExecuted)
                                                    )
                                            }
                                        val pendingStepCount =
                                            if (firstPendingIndex == -1) 0 else block.steps.size - firstPendingIndex
                                        val chainStyle = settings.displaySetting.chainOfThoughtStyle
                                        key(block.startIndex) {
                                            ChainOfThought(
                                                modifier = Modifier.animateContentSize(),
                                                steps = block.steps,
                                                collapsedVisibleCount = floatingCollapsedVisibleCount(
                                                    style = chainStyle,
                                                    stepCount = block.steps.size,
                                                    pendingStepCount = pendingStepCount,
                                                ),
                                                collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                                forceExpanded = firstPendingIndex != -1,
                                                isRunning = state.generating,
                                                stepKey = ::timelineStepComposeKey,
                                                style = chainStyle,
                                                collapsedSummary = if (block.steps.size == 1) {
                                                    null
                                                } else {
                                                    {
                                                        ThinkingStepsSummary(
                                                            steps = block.steps,
                                                            loading = state.generating,
                                                        )
                                                    }
                                                },
                                                cardColors = CardDefaults.cardColors(
                                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                                                        .copy(alpha = settings.displaySetting.bubbleOpacity),
                                                ),
                                            ) { step ->
                                                when (step) {
                                                    is ThinkingStep.ReasoningStep -> ChatMessageReasoningStep(
                                                        reasoning = step.reasoning,
                                                        model = null,
                                                        assistant = null,
                                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                                    )
                                                    is ThinkingStep.ToolStep -> ChatMessageToolStep(
                                                        tool = step.tool,
                                                        loading = state.generating && !step.tool.isExecuted,
                                                        surface = "floating",
                                                    )
                                                    is ThinkingStep.ServerToolStep -> ChatMessageServerToolStep(
                                                        tool = step.tool,
                                                        loading = state.generating && !step.tool.isFinished,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                is MessagePartBlock.ChartBlock -> {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                            Text(
                                                block.tool.toolName,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (block.tool.input.isNotBlank()) {
                                                Text(
                                                    block.tool.input.take(500),
                                                    style = monospaceBodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(top = 4.dp),
                                                )
                                            }
                                            FilledTonalButton(
                                                onClick = onOpen,
                                                modifier = Modifier.padding(top = 6.dp),
                                            ) {
                                                Text(
                                                    stringResource(R.string.floating_chat_open_session),
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        state.reply?.usage?.let { usage ->
                            Text(
                                stringResource(
                                    R.string.floating_chat_usage,
                                    usage.promptTokens,
                                    usage.completionTokens,
                                    usage.totalTokens,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        state.tools.forEach { tool ->
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                    Text(
                                        if (tool.askUser) {
                                            stringResource(R.string.floating_chat_question, tool.input)
                                        } else {
                                            stringResource(R.string.floating_chat_tool_request, tool.name, tool.input)
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    )
                                    if (tool.askUser) {
                                        FilledTonalButton(
                                            onClick = onOpen,
                                            modifier = Modifier.padding(top = 6.dp),
                                        ) {
                                            Text(
                                                stringResource(R.string.floating_chat_answer_in_conversation),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                    } else {
                                        Row(modifier = Modifier.padding(top = 6.dp)) {
                                            FilledTonalButton(
                                                onClick = { onApprove(tool) },
                                            ) {
                                                Text(
                                                    stringResource(R.string.floating_chat_approve_once),
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            }
                                            Spacer(Modifier.width(6.dp))
                                            FilledTonalButton(
                                                onClick = { onDeny(tool) },
                                            ) {
                                                Text(
                                                    stringResource(R.string.floating_chat_deny),
                                                    style = MaterialTheme.typography.labelMedium,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (state.multiSession) {
                            FilledTonalButton(
                                onClick = onSwitch,
                            ) {
                                Text(
                                    stringResource(R.string.floating_chat_switch_session),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                        FilledTonalButton(onClick = onOpen) {
                            Text(
                                stringResource(R.string.floating_chat_open_session),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        if (state.queuePaused) {
                            FilledTonalButton(
                                onClick = onResumeQueue,
                            ) {
                                Text(
                                    stringResource(R.string.floating_chat_resume_queue),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                    }
                    FloatingMessageJumper(
                        show = floatingShowJumper(
                            recentScroll = recentScroll,
                            scrolling = scrollState.isScrollInProgress,
                            settingEnabled = settings.displaySetting.showMessageJumper,
                            scrollable = floatingIsScrollable(scrollState.maxValue),
                        ),
                        onLeft = settings.displaySetting.messageJumperOnLeft,
                        scrollState = scrollState,
                    )
                    }
                    Text(
                        state.queuedLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = onDraftChange,
                            textStyle = MaterialTheme.typography.bodySmall,
                            placeholder = {
                                Text(
                                    stringResource(R.string.floating_chat_reply_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp, max = 100.dp),
                            maxLines = 3,
                        )
                        FilledTonalButton(
                            onClick = {
                                if (draft.isNotBlank()) {
                                    onSend(draft)
                                    onDraftChange("")
                                }
                            },
                            enabled =
                                draft.isNotBlank() && state.conversationKey.isNotBlank(),
                        ) {
                            Text(
                                stringResource(R.string.floating_chat_send),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                    FilledTonalButton(
                        onClick = onCancel,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    ) {
                        Text(
                            stringResource(R.string.floating_chat_cancel_generation),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

// 与会话页 MessageJumper 同形态：滚动后短暂出现在侧边，顶/上翻/下翻/底四个快速箭头。
@Composable
private fun androidx.compose.foundation.layout.BoxScope.FloatingMessageJumper(
    show: Boolean,
    onLeft: Boolean,
    scrollState: androidx.compose.foundation.ScrollState,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    AnimatedVisibility(
        visible = show,
        modifier = Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd),
        enter = slideInHorizontally(initialOffsetX = { if (onLeft) -it * 2 else it * 2 }),
        exit = slideOutHorizontally(targetOffsetX = { if (onLeft) -it * 2 else it * 2 }),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val page = (scrollState.viewportSize.takeIf { it > 0 } ?: 600)
            val targets =
                listOf(
                    Triple(HugeIcons.ArrowUpDouble, R.string.chat_page_scroll_to_top, 0),
                    Triple(
                        HugeIcons.ArrowUp01,
                        R.string.chat_page_scroll_to_previous,
                        (scrollState.value - page).coerceAtLeast(0),
                    ),
                    Triple(
                        HugeIcons.ArrowDown01,
                        R.string.chat_page_scroll_to_next,
                        (scrollState.value + page).coerceAtMost(scrollState.maxValue),
                    ),
                    Triple(
                        HugeIcons.ArrowDownDouble,
                        R.string.chat_page_scroll_to_bottom,
                        scrollState.maxValue,
                    ),
                )
            targets.forEach { (icon, labelRes, target) ->
                Surface(
                    onClick = { scope.launch { scrollState.animateScrollTo(target) } },
                    shape = CircleShape,
                    tonalElevation = 4.dp,
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = stringResource(labelRes),
                        modifier = Modifier.padding(4.dp),
                    )
                }
            }
        }
    }
}
