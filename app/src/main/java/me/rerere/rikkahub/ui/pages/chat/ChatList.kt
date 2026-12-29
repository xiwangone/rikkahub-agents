package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.scrollBy
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CursorPointer01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.qa.QaChatQuickCard
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.message.ChatMessage
import me.rerere.rikkahub.ui.components.ui.ErrorCardsDisplay
import me.rerere.rikkahub.ui.components.ui.ListSelectableItem
import me.rerere.rikkahub.ui.components.ui.RabbitLoadingIndicator
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.hooks.ImeLazyListAutoScroller
import me.rerere.rikkahub.ui.theme.ChatFontProvider
import me.rerere.rikkahub.utils.plus
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val TAG = "ChatList"
private const val LoadingIndicatorKey = "LoadingIndicator"
private const val ScrollBottomKey = "ScrollBottomKey"
internal val chatListMaxContentWidth = 960.dp

@Composable
fun ChatList(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    processingStatus: String? = null,
    previewMode: Boolean,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError> = emptyList(),
    onDismissError: (Uuid) -> Unit = {},
    onClearAllErrors: () -> Unit = {},
    onRetryError: (ChatError) -> Unit = {},
    onRegenerate: (UIMessage) -> Unit = {},
    onEdit: (UIMessage) -> Unit = {},
    onForkMessage: (UIMessage) -> Unit = {},
    onQuote: (String) -> Unit = {},
    onDelete: (UIMessage) -> Unit = {},
    onUpdateMessage: (MessageNode) -> Unit = {},
    onClickSuggestion: (String) -> Unit = {},
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    onJumpToMessage: (Int) -> Unit = {},
    onToolApproval: (
        (
            toolCallId: String,
            approved: Boolean,
            reason: String,
            scope: me.rerere.rikkahub.service.ChatService.ApprovalScope,
            toolName: String,
        ) -> Unit
    )? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    sessionTotals: TokenBudgetTracker.Totals? = null,
) {
    AnimatedContent(
        targetState = previewMode,
        transitionSpec = {
            (fadeIn() + scaleIn(initialScale = 0.8f) togetherWith fadeOut() + scaleOut(targetScale = 0.8f))
        },
    ) { target ->
        if (target) {
            ChatListPreview(
                innerPadding = innerPadding,
                conversation = conversation,
                settings = settings,
                hazeState = hazeState,
                onJumpToMessage = onJumpToMessage,
                animatedVisibilityScope = this@AnimatedContent,
            )
        } else {
            ChatListNormal(
                innerPadding = innerPadding,
                conversation = conversation,
                state = state,
                scrollAnchor = scrollAnchor,
                loading = loading,
                processingStatus = processingStatus,
                settings = settings,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRetryError = onRetryError,
                onRegenerate = onRegenerate,
                onEdit = onEdit,
                onForkMessage = onForkMessage,
                onQuote = onQuote,
                onDelete = onDelete,
                onUpdateMessage = onUpdateMessage,
                onClickSuggestion = onClickSuggestion,
                onTranslate = onTranslate,
                onClearTranslation = onClearTranslation,
                animatedVisibilityScope = this@AnimatedContent,
                onToolApproval = onToolApproval,
                onToolAnswer = onToolAnswer,
                onToggleFavorite = onToggleFavorite,
                onConversationSystemPromptChange = onConversationSystemPromptChange,
                sessionTotals = sessionTotals,
            )
        }
    }
}

// Fade the list content instead of painting over the chat backdrop with a solid scrim.
internal fun Modifier.topFadingEdge(height: Dp): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val fadeHeight = height.toPx().coerceAtMost(size.height)
            val brush = Brush.verticalGradient(
                0f to Color.Transparent,
                0.6f to Color.Black.copy(alpha = 0.15f),
                1f to Color.Black,
                startY = 0f,
                endY = fadeHeight,
            )
            onDrawWithContent {
                drawContent()
                drawRect(
                    brush = brush,
                    size = Size(size.width, fadeHeight),
                    blendMode = BlendMode.DstIn,
                )
            }
        }

@Composable
private fun ChatListNormal(
    innerPadding: PaddingValues,
    conversation: Conversation,
    state: LazyListState,
    scrollAnchor: ChatScrollAnchorState,
    loading: Boolean,
    processingStatus: String? = null,
    settings: Settings,
    hazeState: HazeState,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onRetryError: (ChatError) -> Unit,
    onRegenerate: (UIMessage) -> Unit,
    onEdit: (UIMessage) -> Unit,
    onForkMessage: (UIMessage) -> Unit,
    onQuote: (String) -> Unit,
    onDelete: (UIMessage) -> Unit,
    onUpdateMessage: (MessageNode) -> Unit,
    onClickSuggestion: (String) -> Unit,
    onTranslate: ((UIMessage, java.util.Locale) -> Unit)?,
    onClearTranslation: (UIMessage) -> Unit,
    animatedVisibilityScope: AnimatedVisibilityScope,
    onToolApproval: (
        (
            toolCallId: String,
            approved: Boolean,
            reason: String,
            scope: me.rerere.rikkahub.service.ChatService.ApprovalScope,
            toolName: String,
        ) -> Unit
    )? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onToggleFavorite: ((MessageNode) -> Unit)? = null,
    onConversationSystemPromptChange: ((String?) -> Unit)? = null,
    sessionTotals: TokenBudgetTracker.Totals? = null,
) {
    val scope = rememberCoroutineScope()
    val loadingState by rememberUpdatedState(loading)
    // 手动压缩在后台跑时没有生成 Job（loading 为假），只有 processingStatus：加载行也要显示，
    // 但不把 loading 本身置真——它还控制消息流式态、自动滚底和会话提示词按钮
    val showLoadingRow = loading || processingStatus != null
    var isRecentScroll by remember { mutableStateOf(false) }
    val conversationUpdated by rememberUpdatedState(conversation)
    val onRegenerateUpdated by rememberUpdatedState(onRegenerate)
    val onEditUpdated by rememberUpdatedState(onEdit)
    val onForkMessageUpdated by rememberUpdatedState(onForkMessage)
    val onQuoteUpdated by rememberUpdatedState(onQuote)
    val onDeleteUpdated by rememberUpdatedState(onDelete)
    val onUpdateMessageUpdated by rememberUpdatedState(onUpdateMessage)
    val onToggleFavoriteUpdated by rememberUpdatedState(onToggleFavorite)
    val density = LocalDensity.current
    val activity = LocalActivity.current as? me.rerere.rikkahub.RouteActivity
    // 监听器只注册一次，显示设置与内边距通过 rememberUpdatedState 实时读取，
    // 避免首次组合时读到的旧值在整个会话里一直生效
    val currentDisplaySetting by rememberUpdatedState(settings.displaySetting)
    val currentInnerPadding by rememberUpdatedState(innerPadding)

    DisposableEffect(Unit) {
        val listener: (Boolean) -> Boolean = { isVolumeUp ->
            val displaySetting = currentDisplaySetting
            if (displaySetting.enableVolumeKeyScroll) {
                val padding = currentInnerPadding
                val bottomPaddingPx =
                    with(density) {
                        (32.dp + padding.calculateBottomPadding()).toPx()
                    }
                val scrollAmount =
                    (state.layoutInfo.viewportSize.height - bottomPaddingPx) *
                        displaySetting.volumeKeyScrollRatio
                scope.launch { state.scrollBy(if (isVolumeUp) -scrollAmount else scrollAmount) }
                true
            } else {
                false
            }
        }
        activity?.volumeKeyListeners?.add(listener)
        onDispose {
            activity?.volumeKeyListeners?.remove(listener)
        }
    }

    fun List<LazyListItemInfo>.isAtBottom(): Boolean {
        val lastItem = lastOrNull() ?: return false
        val inputBarHeight = with(density) { innerPadding.calculateBottomPadding().toPx() }
        val lastPos = lastItem.offset + lastItem.size
        val inputPos = (state.layoutInfo.viewportEndOffset - inputBarHeight.roundToInt())
        // println("lastPos = $lastPos, inputPos = $inputPos  | ${lastPos <= inputPos - 8}")
        return lastPos <= inputPos - 8
    }

    // 聊天选择
    val selectedItems = remember { mutableStateListOf<Uuid>() }
    var selecting by remember { mutableStateOf(false) }
    var showExportSheet by remember { mutableStateOf(false) }

    // 自动跟随键盘滚动
    ImeLazyListAutoScroller(lazyListState = state, canScroll = scrollAnchor::allowsImeScroll)

    // 发送后用户消息置顶，最后一条消息把下面不够一屏的部分用空白补上
    val lastNodeMinHeight = scrollAnchor.rememberLastNodeMinHeight(
        listState = state,
        nodes = conversation.messageNodes,
        bottomKey = ScrollBottomKey,
    )

    // 对话大小警告对话框
    val sizeInfo = rememberConversationSizeInfo(conversation)
    var showSizeWarningDialog by rememberSaveable(conversation.id) { mutableStateOf(true) }
    if (sizeInfo.showWarning && showSizeWarningDialog) {
        ConversationSizeWarningDialog(
            sizeInfo = sizeInfo,
            onDismiss = { showSizeWarningDialog = false },
        )
    }

    val assistant =
        remember(settings.assistants, conversation.assistantId) {
            settings.getAssistantById(conversation.assistantId)
        }
    val modelById =
        remember(settings.providers) {
            settings.providers
                .flatMap { it.models }
                .associateBy { it.id }
        }
    val lastMessageIndex = conversation.messageNodes.lastIndex

    Box(
        modifier =
            Modifier
                .fillMaxSize(),
    ) {
        // 停在底部时跟随输出；有置顶的用户消息时回复在它下面展开，不跟随
        LaunchedEffect(state) {
            snapshotFlow { state.layoutInfo.visibleItemsInfo }.collect { visibleItemsInfo ->
                // println("is bottom = ${visibleItemsInfo.isAtBottom()}, scroll = ${state.isScrollInProgress}, can_scroll = ${state.canScrollForward}, loading = $loading")
                if (!state.isScrollInProgress && loadingState && scrollAnchor.nodeId == null) {
                    if (visibleItemsInfo.isAtBottom()) {
                        state.requestScrollToItem(conversationUpdated.messageNodes.lastIndex + 10)
                        // AppLog.i(TAG, "ChatList: scroll to ${conversationUpdated.messageNodes.lastIndex}")
                    }
                }
            }
        }

        // 判断最近是否滚动
        LaunchedEffect(state.isScrollInProgress) {
            if (state.isScrollInProgress) {
                isRecentScroll = true
                delay(1500)
                isRecentScroll = false
            } else {
                delay(1500)
                isRecentScroll = false
            }
        }

        val captureProgress = LocalScrollCaptureInProgress.current

        ChatFontProvider(displaySetting = settings.displaySetting) {
            LazyColumn(
                state = state,
                contentPadding =
                    PaddingValues(16.dp) + PaddingValues(bottom = 32.dp + innerPadding.calculateBottomPadding()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier =
                    Modifier
                        .fillMaxSize()
                        .topFadingEdge(innerPadding.calculateTopPadding() + 24.dp)
                        .hazeSource(state = hazeState)
                        .padding(top = innerPadding.calculateTopPadding()),
            ) {
                if (conversation.messageNodes.isEmpty()) {
                    item(key = "qa_chat_quick_card", contentType = "qa_chat_quick_card") {
                        QaChatQuickCard(
                            aiAutomationModeEnabled = settings.aiAutomationModeEnabled,
                            onSendPrompt = onClickSuggestion,
                            modifier = Modifier.widthIn(max = chatListMaxContentWidth),
                        )
                    }
                }
                itemsIndexed(
                    items = conversation.messageNodes,
                    key = { index, item -> item.id },
                    contentType = { _, item -> item.role },
                ) { index, node ->
                    Column(
                        modifier = Modifier
                            .widthIn(max = chatListMaxContentWidth)
                            .then(if (index == lastMessageIndex) Modifier.chatAnchorMinHeight(lastNodeMinHeight) else Modifier),
                    ) {
                        ListSelectableItem(
                            key = node.id,
                            modifier = if (node.id == scrollAnchor.nodeId) Modifier.chatAnchorMessage(scrollAnchor) else Modifier,
                            onSelectChange = {
                                if (!selectedItems.contains(node.id)) {
                                    selectedItems.add(node.id)
                                } else {
                                    selectedItems.remove(node.id)
                                }
                            },
                            selectedKeys = selectedItems,
                            enabled = selecting,
                        ) {
                            ChatMessage(
                                node = node,
                                model = node.currentMessage.modelId?.let(modelById::get),
                                assistant = assistant,
                                loading = loading && index == lastMessageIndex,
                                onRegenerate = {
                                    onRegenerateUpdated(node.currentMessage)
                                },
                                onEdit = {
                                    onEditUpdated(node.currentMessage)
                                },
                                onFork = {
                                    onForkMessageUpdated(node.currentMessage)
                                },
                                onDelete = {
                                    onDeleteUpdated(node.currentMessage)
                                },
                                onShare = {
                                    selecting = true // 使用 CoroutineScope 延迟状态更新
                                    selectedItems.clear()
                                    val currentNodes = conversationUpdated.messageNodes
                                    val idx = currentNodes.indexOfFirst { it.id == node.id }
                                    if (idx >= 0) {
                                        selectedItems.addAll(
                                            currentNodes.subList(0, idx + 1).map { it.id },
                                        )
                                    }
                                },
                                onUpdate = {
                                    onUpdateMessageUpdated(it)
                                },
                                isFavorite = node.isFavorite,
                                onToggleFavorite = {
                                    onToggleFavoriteUpdated?.invoke(node)
                                },
                                onTranslate = onTranslate,
                                onClearTranslation = onClearTranslation,
                                onToolApproval = onToolApproval,
                                onToolAnswer = onToolAnswer,
                                firstMessage = index == 0,
                                onQuote = { onQuoteUpdated(it) },
                                lastMessage = index == lastMessageIndex,
                                sessionTotals = if (index == lastMessageIndex) sessionTotals else null,
                            )
                        }

                        // 生成失败的诊断消息（system 角色）携带 API 返回原文，原文无法本地化、
                        // 保持原样；这里给一个显式入口，方便把它整段复制后转贴给服务商排查。
                        val rawReply = node.currentMessage
                        if (rawReply.role == MessageRole.SYSTEM) {
                            val diagnosticPrefix =
                                stringResource(R.string.error_context_injected, "\u0000", "\u0000")
                                    .substringBefore("\u0000")
                            val rawText =
                                rawReply.parts
                                    .filterIsInstance<UIMessagePart.Text>()
                                    .joinToString("\n") { it.text }
                            if (rawText.startsWith(diagnosticPrefix)) {
                                val copyContext = LocalContext.current
                                val copyLabel = stringResource(R.string.copy)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = {
                                            val clipboard =
                                                copyContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            clipboard.setPrimaryClip(
                                                ClipData.newPlainText(
                                                    copyLabel,
                                                    rawText,
                                                )
                                            )
                                        },
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.Copy01,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(stringResource(R.string.copy))
                                    }
                                }
                            }
                        }
                    // 加载行放在最后一条消息的 item 里，置顶补的空白才会在它下面，而不是把它挤到输入框上面
                    if (showLoadingRow && index == lastMessageIndex) {
                        ChatLoadingIndicator(processingStatus = processingStatus)
                    }
                    }
                }

                if (!loading && assistant?.allowConversationSystemPrompt == true &&
                    onConversationSystemPromptChange != null
                ) {
                    item(key = "ConversationSystemPrompt") {
                        ConversationSystemPromptButton(
                            customSystemPrompt = conversation.customSystemPrompt,
                            onSystemPromptChange = onConversationSystemPromptChange,
                        )
                    }
                }

                // 还没有消息时没有地方放加载行，单独占一项
                if (showLoadingRow && conversation.messageNodes.isEmpty()) {
                    item(LoadingIndicatorKey) {
                        ChatLoadingIndicator(processingStatus = processingStatus)
                    }
                }

                if (conversation.chatSuggestions.isNotEmpty() && !captureProgress) {
                    item(key = "chat_suggestions") {
                        ChatSuggestionsRow(
                            conversation = conversation,
                            onClickSuggestion = onClickSuggestion,
                            modifier = Modifier.widthIn(max = chatListMaxContentWidth),
                        )
                    }
                }

                // 为了能正确滚动到这
                item(ScrollBottomKey) {
                    Spacer(
                        Modifier
                            .fillMaxWidth()
                            .height(5.dp),
                    )
                }
            }
        }

        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
        ) {
            // 错误消息卡片
            ErrorCardsDisplay(
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRetryError = onRetryError,
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .zIndex(5f),
            )

            // 完成选择
            AnimatedVisibility(
                visible = selecting,
                modifier =
                    Modifier
                        .align(Alignment.BottomCenter)
                        .offset(y = -(48).dp),
                enter =
                    slideInVertically(
                        initialOffsetY = { it * 2 },
                    ),
                exit =
                    slideOutVertically(
                        targetOffsetY = { it * 2 },
                    ),
            ) {
                val selectionToolbarTitle = stringResource(R.string.chat_list_selection_toolbar)
                HorizontalFloatingToolbar(
                    expanded = true,
                    modifier = Modifier.semantics { paneTitle = selectionToolbarTitle },
                ) {
                    Tooltip(
                        tooltip = {
                            Text(stringResource(R.string.chat_list_clear_selection))
                        },
                    ) {
                        IconButton(
                            onClick = {
                                selecting = false
                                selectedItems.clear()
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Cancel01,
                                contentDescription = stringResource(R.string.chat_list_clear_selection),
                            )
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text(stringResource(R.string.chat_list_select_all))
                        },
                    ) {
                        IconButton(
                            onClick = {
                                if (selectedItems.isNotEmpty()) {
                                    selectedItems.clear()
                                } else {
                                    selectedItems.addAll(conversation.messageNodes.map { it.id })
                                }
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.CursorPointer01,
                                contentDescription = stringResource(R.string.chat_list_select_all),
                            )
                        }
                    }
                    Tooltip(
                        tooltip = {
                            Text(stringResource(R.string.chat_list_confirm))
                        },
                    ) {
                        FilledIconButton(
                            onClick = {
                                selecting = false
                                val messages = conversation.messageNodes.filter { it.id in selectedItems }
                                if (messages.isNotEmpty()) {
                                    showExportSheet = true
                                }
                            },
                        ) {
                            Icon(
                                imageVector = HugeIcons.Tick01,
                                contentDescription = stringResource(R.string.chat_list_confirm),
                            )
                        }
                    }
                }
            }

            // 导出对话框
            ChatExportSheet(
                visible = showExportSheet,
                onDismissRequest = {
                    showExportSheet = false
                    selectedItems.clear()
                },
                conversation = conversation,
                selectedMessages =
                    conversation.messageNodes
                        .filter { it.id in selectedItems }
                        .map { it.currentMessage },
            )

            // 消息快速跳转
            MessageJumper(
                show =
                    isRecentScroll && !state.isScrollInProgress && settings.displaySetting.showMessageJumper &&
                        !captureProgress,
                onLeft = settings.displaySetting.messageJumperOnLeft,
                scope = scope,
                state = state,
            )
        }
    }
}

// 生成中 / 压缩时都用这一行，processingStatus 显示的是当前状态
@Composable
private fun ChatLoadingIndicator(processingStatus: String?, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        // 图标与状态文字作为一组居中：只有图标时居中，带状态文字与复制按钮时整组居中。
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        RabbitLoadingIndicator(
            modifier = Modifier.size(28.dp),
        )
        AnimatedVisibility(
            visible = processingStatus != null,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = processingStatus ?: "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // 重试期间的状态行带着服务端原文（无法本地化）：给一个入口，
                // 不必先停止生成、再从头找那段原文
                val statusContext = LocalContext.current
                val statusCopyLabel = stringResource(R.string.copy)
                IconButton(
                    onClick = {
                        val clipboard =
                            statusContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(
                            ClipData.newPlainText(
                                statusCopyLabel,
                                processingStatus.orEmpty(),
                            )
                        )
                    },
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = stringResource(R.string.copy),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

