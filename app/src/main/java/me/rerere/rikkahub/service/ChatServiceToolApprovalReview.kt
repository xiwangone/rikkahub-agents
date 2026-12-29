package me.rerere.rikkahub.service

import java.util.Locale
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import me.rerere.ai.agent.ApprovalReview
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ConversationOrigin
import me.rerere.rikkahub.data.ai.GenerationRun
import me.rerere.rikkahub.data.ai.GenerationRunTracker
import me.rerere.rikkahub.data.ai.buildApprovalInput
import me.rerere.rikkahub.data.ai.buildApprovalTranscript
import me.rerere.rikkahub.data.ai.parseApprovalReview
import me.rerere.rikkahub.data.ai.prompts.TOOL_APPROVAL_REVIEW_PROMPT
import me.rerere.rikkahub.data.ai.runToolApprovalReviews
import me.rerere.rikkahub.data.ai.shouldReviewToolApprovals
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.log.AppLog
import me.rerere.rikkahub.utils.applyPlaceholders

private const val TAG = "ToolApprovalReview"

// 用户在等着执行，预审太久不如直接让用户点
private const val REVIEW_TIMEOUT_MS = 60_000L

/** 预审开关的当前值：每次新鲜读取，生成途中关掉立即生效。 */
internal fun ChatService.isToolAutoApprovalEnabledFor(
    conversationId: Uuid,
    origin: ConversationOrigin,
): Boolean {
    val settings = settingsStore.settingsFlow.value
    return shouldReviewToolApprovals(
        enabled = settings.enableToolAutoApproval,
        webUiEnabled = settings.enableToolAutoApprovalForWebUi,
        origin = origin,
        isHeadless = HeadlessConversations.isHeadless(conversationId),
    )
}

/**
 * 快速模型预审一批等待确认的工具调用。
 *
 * 只有明确放行才返回放行结果；开关关闭、无界面/外部通道会话、没有可用的快速模型、
 * 请求失败、超时、参数过长、结论含糊，一律返回未放行由人工确认，不向用户报错。
 * 预审输入只含工具名/参数与对话摘要（来源标明、去掉工具输出，见
 * [buildApprovalTranscript]），用量按现有生成记录口径落账。
 */
internal suspend fun ChatService.reviewToolApprovals(
    conversationId: Uuid,
    origin: ConversationOrigin,
    history: List<UIMessage>,
    calls: List<UIMessagePart.Tool>,
    tools: List<Tool>,
    workspaceCwd: String?,
): Map<String, ApprovalReview> {
    if (!isToolAutoApprovalEnabledFor(conversationId, origin)) return emptyMap()
    val settings = settingsStore.settingsFlow.first()
    // 预审只看给它的内容，不需要联网搜索等内置工具
    val model = settings.findModelById(settings.fastModelId)?.copy(tools = emptySet())
        ?: return emptyMap()
    val provider = model.findProvider(settings.providers) ?: return emptyMap()
    if (!provider.enabled) return emptyMap()
    val providerHandler = providerManager.getProviderByType(provider)
    val transcript = buildApprovalTranscript(history)
    val systemPrompt = TOOL_APPROVAL_REVIEW_PROMPT.applyPlaceholders(
        "locale" to Locale.getDefault().displayName,
    )
    val reviews = runToolApprovalReviews(calls, REVIEW_TIMEOUT_MS) { call ->
        val startedAtMs = System.currentTimeMillis()
        val result = providerHandler.generateText(
            providerSetting = provider,
            messages = listOf(
                UIMessage.system(systemPrompt),
                UIMessage.user(
                    buildApprovalInput(
                        transcript = transcript,
                        workspaceCwd = workspaceCwd,
                        tool = tools.find { it.name == call.toolName },
                        call = call,
                    ),
                ),
            ),
            params = backgroundTextGenerationParams(model, conversationId),
        )
        val review = parseApprovalReview(result.message.toText())
        AppLog.i(TAG, "review ${call.toolName}: approved=${review.approved}")
        // 用量复用现有生成记录：outcome 标明来源，不含任何内容
        runCatching {
            GenerationRunTracker.record(
                context = context,
                run = GenerationRun(
                    ts = System.currentTimeMillis(),
                    conversationId = conversationId.toString(),
                    modelId = model.id.toString(),
                    providerId = provider.id.toString(),
                    outcome = "TOOL_APPROVAL_REVIEW",
                    durationMs = System.currentTimeMillis() - startedAtMs,
                    modelMs = System.currentTimeMillis() - startedAtMs,
                    promptTokens = result.usage?.promptTokens?.toLong() ?: 0L,
                    completionTokens = result.usage?.completionTokens?.toLong() ?: 0L,
                    cachedTokens = result.usage?.cachedTokens?.toLong() ?: 0L,
                    cost = result.usage?.cost,
                    providerKey = provider.providerKey,
                    providerName = provider.name.takeIf { it.isNotBlank() },
                    modelDisplayName = model.displayName.takeIf { it.isNotBlank() },
                ),
            )
        }.onFailure { AppLog.w(TAG, "failed to record review usage", it) }
        review
    }
    // 预审期间开关可能刚被关掉：这批结果作废，全部转人工确认
    return if (isToolAutoApprovalEnabledFor(conversationId, origin)) reviews else emptyMap()
}
