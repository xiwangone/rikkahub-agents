package me.rerere.rikkahub.ui.components.message

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastAll
import androidx.compose.ui.util.fastForEach
import androidx.compose.ui.util.fastForEachIndexed
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import com.dokar.sonner.ToastType
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.highlight.LocalCodeHighlighter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.data.datastore.ChainOfThoughtStyle
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.ui.components.charts.ChartCard
import me.rerere.rikkahub.ui.components.charts.ChartSpec
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.richtext.buildMarkdownPreviewHtml
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.Favicon
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.LocalWorkspaceId
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.extendColors
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.openUrl
import me.rerere.rikkahub.utils.urlDecode

private val EMPTY_BASE64_IMAGE_REGEX = Regex("^data:image/[^;]*;base64,\\s*$")

internal fun UIMessage.shouldShowStreamTruncatedBadge(): Boolean =
    role == MessageRole.ASSISTANT && streamTruncated

@Composable
fun ChatMessage(
    node: MessageNode,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    model: Model? = null,
    assistant: Assistant? = null,
    firstMessage: Boolean = false,
    lastMessage: Boolean = false,
    onFork: () -> Unit,
    onRegenerate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: (MessageNode) -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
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
    sessionTotals: TokenBudgetTracker.Totals? = null,
    onQuote: ((String) -> Unit)? = null,
) {
    val message = node.messages[node.selectIndex]
    if (message.isSynthetic) {
        ChatMessageSyntheticNotice(message = message, modifier = modifier)
        return
    }
    if (message.isContextCheckpoint) {
        ChatMessageContextCheckpoint(
            message = message,
            hasEarlierMessages = !firstMessage,
            onEdit = onEdit,
            onDelete = onDelete,
            modifier = modifier,
        )
        return
    }
    val settings = LocalSettings.current.displaySetting
    val chatFontFamily = LocalChatFontFamily.current ?: rememberChatFontFamily(settings)
    val textStyle =
        LocalTextStyle.current.copy(
            fontSize = LocalTextStyle.current.fontSize * settings.fontSizeRatio,
            lineHeight = LocalTextStyle.current.lineHeight * settings.fontSizeRatio,
            fontFamily = chatFontFamily,
        )
    var showActionsSheet by remember { mutableStateOf(false) }
    var showSelectCopySheet by remember { mutableStateOf(false) }
    val navController = LocalNavController.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val previewScope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val colorScheme = MaterialTheme.colorScheme
    // 预览页的语言集取自原生高亮器的注册表，避免"正文有色、预览没色"两边不一致
    val codeHighlighter = LocalCodeHighlighter.current
    val highlightLanguages = remember(codeHighlighter) { codeHighlighter.supportedLanguages() }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (!message.parts.isEmptyUIMessage()) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                ChatMessageAssistantAvatar(
                    message = message,
                    model = model,
                    assistant = assistant,
                    loading = loading,
                    modifier = Modifier.weight(1f),
                )
                ChatMessageUserAvatar(
                    message = message,
                    avatar = settings.userAvatar,
                    nickname = settings.userNickname,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (message.shouldShowStreamTruncatedBadge()) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    text = stringResource(R.string.chat_msg_interrupted_badge),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        // 消息里的 Markdown 可能引用主工作区里的图片与文件链接，这里把主工作区交给渲染层，
        // 链接点击也改走工作区处理：文件导出到缓存后用系统应用打开，打不开时提示原因
        val workspaceId = assistant?.workspaceId?.toString()
        CompositionLocalProvider(
            LocalTextStyle provides textStyle,
            LocalWorkspaceId provides workspaceId,
            LocalUriHandler provides rememberWorkspaceUriHandler(workspaceId),
        ) {
            val partsBlock = @Composable {
                MessagePartsBlock(
                    assistant = assistant,
                    role = message.role,
                    parts = message.parts,
                    annotations = message.annotations,
                    loading = loading,
                    model = model,
                    onToolApproval = onToolApproval,
                    onToolAnswer = onToolAnswer,
                    onUserMessageClick = if (message.role == MessageRole.USER) onEdit else null,
                )
            }
            if (onQuote != null) QuotableContent(onQuote = onQuote, content = partsBlock) else partsBlock()

            message.translation?.let { translation ->
                CollapsibleTranslationText(
                    content = translation,
                    onClickCitation = {},
                )
            }
        }

        val showActions =
            if (lastMessage) {
                !loading
            } else {
                message.parts.isEmptyUIMessage().not()
            }

        AnimatedVisibility(
            visible = showActions,
            enter = slideInVertically { it / 2 } + fadeIn(),
            exit = slideOutVertically { it / 2 } + fadeOut(),
        ) {
            Column(
                modifier = Modifier.animateContentSize(),
            ) {
                ChatMessageActionButtons(
                    message = message,
                    onRegenerate = onRegenerate,
                    node = node,
                    onUpdate = onUpdate,
                    onOpenActionSheet = {
                        showActionsSheet = true
                    },
                    onTranslate = onTranslate,
                    onClearTranslation = onClearTranslation,
                )
            }
        }

        EditedFilesList(
            parts = message.parts,
            assistant = assistant,
        )

        ProvideTextStyle(textStyle) {
            ChatMessageNerdLine(
                message = message,
                sessionTotals = sessionTotals,
            )
        }
    }
    if (showActionsSheet) {
        ChatMessageActionsSheet(
            message = message,
            onEdit = onEdit,
            onDelete = onDelete,
            onShare = onShare,
            onFork = onFork,
            model = model,
            onSelectAndCopy = {
                showSelectCopySheet = true
            },
            isFavorite = isFavorite,
            onToggleFavorite = onToggleFavorite,
            onWebViewPreview = {
                val textContent =
                    message.parts
                        .filterIsInstance<UIMessagePart.Text>()
                        .joinToString("\n\n") { it.text }
                        .trim()
                if (textContent.isNotBlank()) {
                    val htmlContent =
                        buildMarkdownPreviewHtml(
                            context = context,
                            markdown = textContent,
                            colorScheme = colorScheme,
                            supportedLanguages = highlightLanguages,
                        )
                    previewScope.launch {
                        val contentId = WebViewContentCache.storeAsync(context.cacheDir, htmlContent)
                        if (contentId == null) {
                            toaster.show(
                                resources.getString(R.string.webview_preview_failed),
                                type = ToastType.Error,
                            )
                        } else {
                            navController.navigate(Screen.WebView(contentId = contentId))
                        }
                    }
                }
            },
            onDismissRequest = {
                showActionsSheet = false
            },
        )
    }

    if (showSelectCopySheet) {
        ChatMessageCopySheet(
            message = message,
            onDismissRequest = {
                showSelectCopySheet = false
            },
        )
    }
}

@OptIn(FlowPreview::class)
@Composable
internal fun MessagePartsBlock(
    assistant: Assistant?,
    role: MessageRole,
    model: Model?,
    parts: List<UIMessagePart>,
    annotations: List<UIMessageAnnotation>,
    loading: Boolean,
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
    onUserMessageClick: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)

    // 消息输出HapticFeedback
    val hapticFeedback = LocalHapticFeedback.current
    val settings = LocalSettings.current
    val partsState by rememberUpdatedState(parts)

    val handleClickCitation: (String) -> Unit =
        remember {
            handler@{ citationId ->
                partsState.forEach { part ->
                    if (part is UIMessagePart.Tool && part.toolName == "search_web" && part.isExecuted) {
                        val outputText =
                            part.output.filterIsInstance<UIMessagePart.Text>().joinToString(
                                "\n",
                            ) { it.text }
                        // 剔除审批来源标记行，否则整段解析失败（同 chart_display 的回归场景）
                        val items =
                            runCatching {
                                JsonInstant
                                    .parseToJsonElement(
                                        stripApprovalProvenance(outputText),
                                    ).jsonObject["items"]
                                    ?.jsonArray
                            }.getOrNull()
                                ?: return@forEach
                        items.forEach { item ->
                            val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
                            val url = item.jsonObject["url"]?.jsonPrimitive?.content ?: return@forEach
                            if (citationId == id) {
                                context.openUrl(url)
                                return@handler
                            }
                        }
                    }
                }
            }
        }
    LaunchedEffect(settings.displaySetting) {
        snapshotFlow { partsState }
            .debounce(50.milliseconds)
            .collect { parts ->
                if (parts.isNotEmpty() && loading && settings.displaySetting.enableMessageGenerationHapticEffect) {
                    hapticFeedback.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                }
            }
    }

    // Part state can change in-place semantically (for example an earlier tool becoming
    // executed while a later part remains unchanged), so the entire immutable parts list is
    // the cache key rather than only its size and tail hash.
    val groupedParts = remember(parts) { parts.groupMessageParts() }
    groupedParts.fastForEach { block ->
        when (block) {
            is MessagePartBlock.ThinkingBlock -> {
                if (block.steps.isNotEmpty()) {
                    val isReasoningOnlyBlock = block.steps.fastAll { it is ThinkingStep.ReasoningStep }
                    // Force-expand whenever any tool step is awaiting approval. Without
                    // this, on 3+ pending tool calls only the last 2 rows are visible
                    // and the first sits hidden behind the "show more" arrow — easy to
                    // miss when the agent is asking for the user's go-ahead.
                    val mustRemainVisible =
                        block.steps.any {
                            it is ThinkingStep.ToolStep &&
                                (
                                    it.tool.approvalState is ToolApprovalState.Pending ||
                                        (it.tool.toolName == "ask_user" && !it.tool.isExecuted)
                                )
                        }
                    // 文本样式默认整组收成一行摘要，只露出等待审批的步骤（与上面 forceExpanded 用同一判定）
                    val firstPendingIndex =
                        block.steps.indexOfFirst {
                            it is ThinkingStep.ToolStep &&
                                (
                                    it.tool.approvalState is ToolApprovalState.Pending ||
                                        (it.tool.toolName == "ask_user" && !it.tool.isExecuted)
                                )
                        }
                    val pendingStepCount = if (firstPendingIndex == -1) 0 else block.steps.size - firstPendingIndex
                    val chainOfThoughtStyle = settings.displaySetting.chainOfThoughtStyle
                    // 只有一个步骤时摘要和步骤本身说的是同一件事，直接显示步骤，省得点两次
                    val isSingleStep = block.steps.size == 1
                    val collapsedVisibleCount = when (chainOfThoughtStyle) {
                        ChainOfThoughtStyle.CARD -> 2
                        ChainOfThoughtStyle.TEXT -> if (isSingleStep) 1 else pendingStepCount
                    }
                    key(block.startIndex) {
                        ChainOfThought(
                            modifier = Modifier.animateContentSize(),
                            steps = block.steps,
                            collapsedVisibleCount = collapsedVisibleCount,
                            collapsedAdaptiveWidth = isReasoningOnlyBlock,
                            forceExpanded = mustRemainVisible,
                            isRunning = loading,
                            stepKey = ::timelineStepComposeKey,
                            style = chainOfThoughtStyle,
                            collapsedSummary = if (isSingleStep) {
                                null
                            } else {
                                { ThinkingStepsSummary(steps = block.steps, loading = loading) }
                            },
                            cardColors =
                                CardDefaults.cardColors(
                                    containerColor =
                                        MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                                            alpha = settings.displaySetting.bubbleOpacity,
                                        ),
                                ),
                        ) { step ->
                            when (step) {
                                is ThinkingStep.ReasoningStep -> {
                                    ChatMessageReasoningStep(
                                        reasoning = step.reasoning,
                                        model = model,
                                        assistant = assistant,
                                        collapsedAdaptiveWidth = isReasoningOnlyBlock,
                                    )
                                }

                                is ThinkingStep.ToolStep -> {
                                    ChatMessageToolStep(
                                        tool = step.tool,
                                        loading = loading && !step.tool.isExecuted,
                                        onToolApproval = onToolApproval,
                                        onToolAnswer = onToolAnswer,
                                    )
                                }

                                is ThinkingStep.ServerToolStep -> {
                                    ChatMessageServerToolStep(
                                        tool = step.tool,
                                        loading = loading && !step.tool.isFinished,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            is MessagePartBlock.ChartBlock -> key(block.index) {
                val spec = remember(block.tool.input) { ChartSpec.fromJson(block.tool.inputAsJson()) }
                spec?.let { ChartCard(spec = it) }
            }

            is MessagePartBlock.ContentBlock -> {
                key(block.index) {
                    when (val part = block.part) {
                        is UIMessagePart.Text -> {
                            // A Text part may carry a `rikkahub.webview` metadata block
                            // emitted by a JS skill. When present we render a tap-to-open
                            // card that routes into BrowserActivity instead of the standard
                            // markdown ("browser as the viewer"). The card returns true on
                            // render so we skip the markdown branch. Only consider for
                            // non-user messages: user messages don't carry this metadata.
                            val renderedAsWebviewCard =
                                role != MessageRole.USER && SkillWebviewCardOrNull(part)
                            val renderedText =
                                part.text.replaceRegexes(
                                    assistant = assistant,
                                    scope =
                                        if (role == MessageRole.USER) {
                                            AssistantAffectScope.USER
                                        } else {
                                            AssistantAffectScope.ASSISTANT
                                        },
                                    visual = true,
                                )
                            val textContent = @Composable {
                                if (role == MessageRole.USER) {
                                    Surface(
                                        shape = MaterialTheme.shapes.large,
                                        color =
                                            MaterialTheme.colorScheme.primaryContainer.copy(
                                                alpha = settings.displaySetting.bubbleOpacity,
                                            ),
                                        onClick = { onUserMessageClick?.invoke() },
                                    ) {
                                        Column(modifier = Modifier.padding(8.dp)) {
                                            MarkdownBlock(
                                                content = renderedText,
                                                onClickCitation = handleClickCitation,
                                            )
                                        }
                                    }
                                } else {
                                    if (settings.displaySetting.showAssistantBubble) {
                                        Surface(
                                            shape = MaterialTheme.shapes.large,
                                            color =
                                                MaterialTheme.colorScheme.surfaceContainerHigh.copy(
                                                    alpha = settings.displaySetting.bubbleOpacity,
                                                ),
                                        ) {
                                            Column(modifier = Modifier.padding(8.dp)) {
                                                MarkdownBlock(
                                                    content = renderedText,
                                                    onClickCitation = handleClickCitation,
                                                )
                                            }
                                        }
                                    } else {
                                        MarkdownBlock(
                                            content = renderedText,
                                            onClickCitation = handleClickCitation,
                                        )
                                    }
                                }
                            }

                            // 流式生成期间不启用 SelectionContainer：Markdown 在不断重渲染，
                            // 内部可选择的 Text 会频繁注册/注销，与 Compose 选择工具栏在绘制阶段
                            // 对 selectable 列表的排序产生并发修改，导致 ConcurrentModificationException。
                            // 生成结束后内容稳定，再启用文本选择。
                            if (!renderedAsWebviewCard) {
                                if (loading) {
                                    textContent()
                                } else {
                                    // 内容一变就重建 SelectionContainer：否则选择区间仍指向旧文本偏移，
                                    // 绘制阶段 getPathForRange 会抛 "Start(x) or End(y) is out of range"。
                                    // 纯拖动（内容不变）不重建，避免手柄移动时选择状态被反复清掉。
                                    key(renderedText) {
                                        // 整段引用取这一块文字的 Markdown 原文
                                        SelectionContainer(modifier = Modifier.quotableParagraph(renderedText)) {
                                            textContent()
                                        }
                                    }
                                }
                            }
                        }

                        is UIMessagePart.Video -> {
                            Surface(
                                tonalElevation = 2.dp,
                                onClick = {
                                    val intent = Intent(Intent.ACTION_VIEW)
                                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    intent.data =
                                        FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            part.url.toUri().toFile(),
                                        )
                                    val chooserIndent = Intent.createChooser(intent, null)
                                    context.startActivity(chooserIndent)
                                },
                                modifier = Modifier,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Box(modifier = Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                    Icon(HugeIcons.Video01, null)
                                }
                            }
                        }

                        is UIMessagePart.Audio -> {
                            Surface(
                                tonalElevation = 2.dp,
                                onClick = {
                                    val intent = Intent(Intent.ACTION_VIEW)
                                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    intent.data =
                                        FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            part.url.toUri().toFile(),
                                        )
                                    val chooserIndent = Intent.createChooser(intent, null)
                                    context.startActivity(chooserIndent)
                                },
                                modifier = Modifier,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.MusicNote03,
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }

                        is UIMessagePart.Image -> {
                            val isImageLoading =
                                part.url.isBlank() || EMPTY_BASE64_IMAGE_REGEX.matches(part.url)
                            if (isImageLoading) {
                                Box(
                                    modifier =
                                        Modifier
                                            .size(72.dp)
                                            .clip(MaterialTheme.shapes.medium)
                                            .background(MaterialTheme.colorScheme.surfaceVariant)
                                            .shimmer(isLoading = true),
                                )
                            } else {
                                ZoomableAsyncImage(
                                    model = part.url,
                                    contentDescription = null,
                                    modifier =
                                        Modifier
                                            .clip(MaterialTheme.shapes.medium)
                                            .height(72.dp),
                                )
                            }
                        }

                        is UIMessagePart.Document -> {
                            Surface(
                                tonalElevation = 2.dp,
                                onClick = {
                                    val intent = Intent(Intent.ACTION_VIEW)
                                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    intent.data =
                                        FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            part.url.toUri().toFile(),
                                        )
                                    val chooserIndent = Intent.createChooser(intent, null)
                                    context.startActivity(chooserIndent)
                                },
                                modifier = Modifier,
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                            ) {
                                ProvideTextStyle(MaterialTheme.typography.labelSmall) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        when (part.mime) {
                                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> {
                                                Icon(
                                                    painter = painterResource(R.drawable.docx),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }

                                            "application/pdf" -> {
                                                Icon(
                                                    painter = painterResource(R.drawable.pdf),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }

                                            else -> {
                                                Icon(
                                                    imageVector = HugeIcons.File02,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        }

                                        Text(
                                            text = part.fileName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.widthIn(max = 200.dp),
                                        )
                                    }
                                }
                            }
                        }

                        is UIMessagePart.ServerTool -> {
                            // ServerTool 已在 groupMessageParts() 里归入 ThinkingBlock 折叠展示，
                            // 此处 ContentBlock 分支不再渲染，避免重复。
                        }

                        else -> {
                            // Skip unknown part types (e.g., deprecated ToolCall, ToolResult, Search)
                        }
                    }
                }
            }
        }
    }

    // Annotations (always rendered at the end)
    if (annotations.isNotEmpty()) {
        Column(
            modifier = Modifier.animateContentSize(),
        ) {
            var expand by remember { mutableStateOf(false) }
            if (expand) {
                ProvideTextStyle(
                    MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.extendColors.gray8.copy(alpha = 0.65f),
                    ),
                ) {
                    Column(
                        modifier =
                            Modifier
                                .drawWithContent {
                                    drawContent()
                                    drawRoundRect(
                                        color = contentColor.copy(alpha = 0.2f),
                                        size = Size(width = 10f, height = size.height),
                                    )
                                }.padding(start = 16.dp)
                                .padding(4.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        annotations.fastForEachIndexed { index, annotation ->
                            when (annotation) {
                                is UIMessageAnnotation.UrlCitation -> {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Favicon(annotation.url, modifier = Modifier.size(20.dp))
                                        Text(
                                            text =
                                                buildAnnotatedString {
                                                    append("${index + 1}. ")
                                                    withLink(LinkAnnotation.Url(annotation.url)) {
                                                        append(annotation.title.urlDecode())
                                                    }
                                                },
                                        )
                                    }
                                }

                                is UIMessageAnnotation.PhaseIndicator ->
                                    Text(text = "⏳ ${annotation.label}")

                                is UIMessageAnnotation.Notice ->
                                    Text(text = annotation.level?.let { "[$it] ${annotation.text}" } ?: annotation.text)

                                is UIMessageAnnotation.CompactionNotice ->
                                    Text(text = stringResource(R.string.chat_msg_context_compacted) + (annotation.trigger?.let { stringResource(R.string.chat_msg_context_compacted_trigger, it) } ?: ""))

                                is UIMessageAnnotation.ApprovalRequest -> {
                                    BackendApprovalCard(
                                        requestId = annotation.id,
                                        tool = annotation.tool,
                                        subject = annotation.subject,
                                        onToolApproval = onToolApproval,
                                    )
                                }

                                is UIMessageAnnotation.AskRequest -> {
                                    BackendAskCard(
                                        requestId = annotation.id,
                                        questions = annotation.questions,
                                        onToolAnswer = onToolAnswer,
                                    )
                                }

                                else -> {
                                    // 其他未知注解类型：忽略
                                }
                            }
                        }
                    }
                }
            }
            TextButton(
                onClick = {
                    expand = !expand
                },
            ) {
                Text(stringResource(R.string.citations_count, annotations.size))
            }
        }
    }
}
