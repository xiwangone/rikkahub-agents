package me.rerere.rikkahub.data.ai

import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.agent.ApprovalReview
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.isToolApprovalReviewEligible
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "ToolApprovalReview"

// 参数必须完整交给预审模型看，截断会漏掉后面的内容；太长的直接转人工确认
internal const val TOOL_REVIEW_MAX_ARGUMENTS_LENGTH = 24_000
private const val MAX_DESCRIPTION_LENGTH = 2_000
private const val MAX_DIALOGUE_ENTRIES = 16
private const val MAX_TOOL_CALL_ENTRIES = 16
private const val MAX_USER_TEXT_LENGTH = 2_000
private const val MAX_CONTEXT_TEXT_LENGTH = 500
private const val MAX_REASON_LENGTH = 300

// 有的模型把思考过程写在正文里
private val ThinkBlock = Regex("^\\s*<think>.*?</think>", RegexOption.DOT_MATCHES_ALL)

/**
 * 预审是否启用：总开关默认关、用户主动开启才预审，且只放行应用内本人
 * 会话（[ConversationOrigin.APP]）；Web 界面登录会话还需单独开关
 * [webUiEnabled]（默认关）同时开启。Web API、Telegram、外部通道与
 * 无人值守永不预审；会话被标记无界面（[isHeadless]）时同样不预审，
 * 与来源标注互为兜底。
 */
internal fun shouldReviewToolApprovals(
    enabled: Boolean,
    webUiEnabled: Boolean,
    origin: ConversationOrigin,
    isHeadless: Boolean,
): Boolean {
    if (!enabled || isHeadless) return false
    return when (origin) {
        ConversationOrigin.APP -> true
        ConversationOrigin.WEB_UI -> webUiEnabled
        ConversationOrigin.WEB_API,
        ConversationOrigin.TELEGRAM,
        ConversationOrigin.EXTERNAL,
        ConversationOrigin.HEADLESS -> false
    }
}

/**
 * 已预审放行但尚未执行的调用，在开关关闭（或类别不再 eligible）时改回人工确认；
 * 其余状态原样返回。续跑时每个未执行工具都会重新走审批判定，这里是撤销的落点。
 */
internal fun revokeAutoApprovalIfNeeded(
    tool: UIMessagePart.Tool,
    reviewEnabled: Boolean,
): ToolApprovalState {
    val state = tool.approvalState
    if (state !is ToolApprovalState.AutoApproved) return state
    val stillEligible = reviewEnabled &&
        isToolApprovalReviewEligible(tool.toolName, tool.input)
    return if (stillEligible) state else ToolApprovalState.Pending
}

/**
 * 批量预审编排：并行送审，任一调用失败/超时/参数过长都只让该调用转人工确认，
 * 不抛错、不影响同批其他调用。整批超过 [timeoutMs] 时全部转人工确认。
 * 取消（用户停止生成）照常向上传播。
 */
internal suspend fun runToolApprovalReviews(
    calls: List<UIMessagePart.Tool>,
    timeoutMs: Long,
    reviewOne: suspend (UIMessagePart.Tool) -> ApprovalReview,
): Map<String, ApprovalReview> {
    if (calls.isEmpty()) return emptyMap()
    return withTimeoutOrNull(timeoutMs) {
        coroutineScope {
            calls.map { call ->
                async {
                    val review = if (call.input.length > TOOL_REVIEW_MAX_ARGUMENTS_LENGTH) {
                        ApprovalReview(approved = false)
                    } else {
                        runCatching { reviewOne(call) }.getOrElse { e ->
                            if (e is CancellationException) throw e
                            AppLog.w(TAG, "tool approval review failed for ${call.toolName}; asking user", e)
                            ApprovalReview(approved = false)
                        }
                    }
                    call.toolCallId to review
                }
            }.awaitAll().toMap()
        }
    } ?: emptyMap()
}

/**
 * 解析预审模型的回复：最后一行是结论，前面是理由。
 * 只认单独一行的 ALLOW，格式不对、没说完或有任何含糊都当作需要用户确认，
 * 这时整段回复都作为理由。
 */
internal fun parseApprovalReview(reply: String): ApprovalReview {
    val lines = reply.replace(ThinkBlock, "").lines().map { it.trim() }.filter { it.isNotEmpty() }
    val verdict = lines.lastOrNull()?.trim { !it.isLetter() }?.uppercase(Locale.ROOT)
    val reasonLines = if (verdict == "ALLOW" || verdict == "ASK") lines.dropLast(1) else lines
    return ApprovalReview(
        approved = verdict == "ALLOW",
        reason = reasonLines.joinToString(" ").ellipsize(MAX_REASON_LENGTH),
    )
}

private class TranscriptEntry(val isToolCall: Boolean, val json: JsonObject)

private fun transcriptEntry(
    type: String,
    fields: List<Pair<String, String>>,
    extra: Pair<String, String>? = null,
) = TranscriptEntry(
    isToolCall = type == "tool_call",
    json = buildJsonObject {
        put("type", type)
        fields.forEach { (key, value) -> put(key, value) }
        extra?.let { (key, value) -> put(key, value) }
    },
)

/**
 * 预审用的对话摘要。工具输出可能带有注入的指令，不放进去；合成提醒（预算/进度等
 * 注入的 user 角色消息）不是用户的话，同样不放。助手的话只保留用户回应的那一条，
 * 否则看不懂"好的，执行吧"指的是什么。
 *
 * 每条记录是一个 JSON 对象，来源只由 type 决定：内容里的换行和引号会被转义，
 * 助手的回复或工具参数没法伪造出一条用户消息。
 */
internal fun buildApprovalTranscript(messages: List<UIMessage>): JsonArray {
    val dialogue = messages.filterNot { it.isContextCheckpoint || it.isSynthetic }
    val entries = dialogue.flatMapIndexed { index, message ->
        when (message.role) {
            MessageRole.USER -> message.toText().trim().takeIf { it.isNotEmpty() }
                ?.let { listOf(transcriptEntry("user_message", listOf("content" to it.ellipsize(MAX_USER_TEXT_LENGTH)))) }
                .orEmpty()

            MessageRole.ASSISTANT -> buildList {
                message.getTools().forEach { tool ->
                    val call = listOf(
                        "tool" to tool.toolName,
                        "arguments" to tool.input.ellipsize(MAX_CONTEXT_TEXT_LENGTH),
                    )
                    add(transcriptEntry("tool_call", call))
                    when (val state = tool.approvalState) {
                        // 安全底线拦截的 Denied 不是用户拒绝，理由里还带内部标记，不进摘要
                        is ToolApprovalState.Denied ->
                            if (HardlineCommandGuard.uiReasonCodeFromEncoded(state.reason) == null) {
                                add(
                                    transcriptEntry(
                                        "user_denied",
                                        call,
                                        "user_reason" to state.reason.ellipsize(MAX_USER_TEXT_LENGTH),
                                    ),
                                )
                            }

                        is ToolApprovalState.Answered -> add(
                            transcriptEntry(
                                "user_answered",
                                call,
                                "user_answer" to state.answer.ellipsize(MAX_USER_TEXT_LENGTH),
                            ),
                        )

                        else -> {}
                    }
                }
                val text = message.parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()?.text?.trim().orEmpty()
                if (text.isNotEmpty() && index < dialogue.lastIndex) {
                    // 提问和确认一般在末尾
                    add(transcriptEntry("assistant_message", listOf("content" to text.takeLast(MAX_CONTEXT_TEXT_LENGTH))))
                }
            }

            else -> emptyList()
        }
    }
    // 分开限制数量：一轮里连续调用很多次工具时，不能把用户的要求挤出去
    val kept = (
        entries.filterNot { it.isToolCall }.takeLast(MAX_DIALOGUE_ENTRIES) +
            entries.filter { it.isToolCall }.takeLast(MAX_TOOL_CALL_ENTRIES)
        ).toSet()
    return JsonArray(entries.filter { it in kept }.map { it.json })
}

/** 整份输入是一个 JSON 对象；参数保留原始字符串，预审的和实际执行的是同一份内容 */
internal fun buildApprovalInput(
    transcript: JsonArray,
    workspaceCwd: String?,
    tool: Tool?,
    call: UIMessagePart.Tool,
): String = buildJsonObject {
    put("conversation", transcript)
    putJsonObject("call_under_review") {
        put("tool", call.toolName)
        put("tool_description", tool?.description.orEmpty().ellipsize(MAX_DESCRIPTION_LENGTH))
        if (!workspaceCwd.isNullOrBlank()) put("workspace_working_directory", workspaceCwd)
        put("arguments", call.input.ifBlank { "{}" })
    }
}.toString()

private fun String.ellipsize(maxLength: Int) = if (length > maxLength) take(maxLength) + "..." else this
