package me.rerere.ai.ui

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.util.json
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
sealed class ToolApprovalState {
    @Serializable
    @SerialName("auto")
    data object Auto : ToolApprovalState()

    @Serializable
    @SerialName("pending")
    data object Pending : ToolApprovalState()

    /**
     * 用户已批准本次调用，[scope] 记录当时批的范围（[APPROVAL_SCOPE_ONCE] /
     * [APPROVAL_SCOPE_CHAT] / [APPROVAL_SCOPE_ALWAYS]）。旧数据没有 scope 字段时
     * 默认 [APPROVAL_SCOPE_ONCE]，即只对本次调用有效。
     */
    @Serializable
    @SerialName("approved")
    data class Approved(val scope: String = APPROVAL_SCOPE_ONCE) : ToolApprovalState()

    /**
     * 快速模型预审放行，未经用户批准。[reason] 是预审给出的理由，随状态保存供界面展示；
     * 与 [Approved] 分开记录，事后能区分放行来源。等待确认期间关闭预审开关时，
     * 尚未执行的本状态会被改回 [Pending] 重新走人工确认。
     */
    @Serializable
    @SerialName("auto_approved")
    data class AutoApproved(val reason: String = "") : ToolApprovalState()

    @Serializable
    @SerialName("denied")
    data class Denied(val reason: String = "") : ToolApprovalState()

    /**
     * 轮次中断后定案的未执行工具：既不是用户拒绝（[Denied]），也不是等待审批
     * （[Pending]）。[reason] 只断言「本次调用没执行」，不对副作用下断言——
     * 关联后台任务的调用被打断时，后台任务本身可能已生效，须由模型核实状态。
     * 是否「执行中被打断」由 [UIMessagePart.Tool.executionStartedAt] 区分，
     * UI 据此显示「已中断」（从未开始）或「已打断」（已开始未完成）。
     */
    @Serializable
    @SerialName("interrupted")
    data class Interrupted(val reason: String = "") : ToolApprovalState()

    @Serializable
    @SerialName("answered")
    data class Answered(val answer: String) : ToolApprovalState()
}

/** [ToolApprovalState.Approved.scope] 的取值：只对本次调用有效。 */
const val APPROVAL_SCOPE_ONCE = "once"

/** [ToolApprovalState.Approved.scope] 的取值：在本会话内有效。 */
const val APPROVAL_SCOPE_CHAT = "chat"

/** [ToolApprovalState.Approved.scope] 的取值：永久有效。 */
const val APPROVAL_SCOPE_ALWAYS = "always"

fun ToolApprovalState.canResumeToolExecution(): Boolean {
    return when (this) {
        is ToolApprovalState.Approved -> true
        is ToolApprovalState.AutoApproved -> true
        is ToolApprovalState.Denied -> true
        is ToolApprovalState.Answered -> true
        is ToolApprovalState.Interrupted -> false
        ToolApprovalState.Auto,
        ToolApprovalState.Pending,
            -> false
    }
}

/**
 * 服务端工具调用的通用生命周期状态。
 *
 * Provider 返回的更细粒度状态应保存在 [UIMessagePart.ServerTool.metadata] 中，避免在通用层绑定具体协议。
 */
@Serializable
enum class ServerToolStatus {
    @SerialName("in_progress")
    IN_PROGRESS,

    @SerialName("completed")
    COMPLETED,

    @SerialName("failed")
    FAILED,
}

/** The kind of text carried by a reasoning part. */
@Serializable
enum class ReasoningType {
    @SerialName("reasoning_text")
    REASONING_TEXT,

    @SerialName("summary_text")
    SUMMARY_TEXT,
}

@Serializable
sealed class UIMessagePart {
    abstract val metadata: JsonObject?

    @Serializable
    @SerialName("text")
    data class Text(
        val text: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("image")
    data class Image(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("video")
    data class Video(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("audio")
    data class Audio(
        val url: String,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("document")
    data class Document(
        val url: String,
        val fileName: String,
        val mime: String = "text/*",
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    @Serializable
    @SerialName("reasoning")
    data class Reasoning(
        val reasoning: String,
        val createdAt: Instant = Clock.System.now(),
        val finishedAt: Instant? = Clock.System.now(),
        override var metadata: JsonObject? = null,
        val reasoningType: ReasoningType = ReasoningType.REASONING_TEXT,
    ) : UIMessagePart()

    @Deprecated("Deprecated")
    @Serializable
    @SerialName("search")
    data object Search : UIMessagePart() {
        override var metadata: JsonObject? = null
    }

    @Deprecated("Use UIMessagePart.Tool instead")
    @Serializable
    @SerialName("tool_call")
    data class ToolCall(
        val toolCallId: String,
        val toolName: String,
        val arguments: String,
        val approvalState: ToolApprovalState = ToolApprovalState.Auto,
        override var metadata: JsonObject? = null
    ) : UIMessagePart() {
        fun merge(other: ToolCall): ToolCall {
            return ToolCall(
                toolCallId = toolCallId,
                toolName = toolName + other.toolName,
                arguments = arguments + other.arguments,
                approvalState = approvalState,
                metadata = if (other.metadata != null) other.metadata else metadata,
            )
        }
    }

    @Deprecated("Use UIMessagePart.Tool instead")
    @Serializable
    @SerialName("tool_result")
    data class ToolResult(
        val toolCallId: String,
        val toolName: String,
        val content: JsonElement,
        val arguments: JsonElement,
        override var metadata: JsonObject? = null
    ) : UIMessagePart()

    /**
     * 由 Provider 在服务端执行的工具调用，例如网页搜索、文件检索或代码执行。
     *
     * 与 [Tool] 不同，此类型只追踪调用及结果，不参与客户端审批或执行流程。[input] 和 [output]
     * 使用通用 JSON，以容纳不同 Provider、不同工具的协议结构；需要原样回传的 Provider 数据也应保留在其中。
     */
    @Serializable
    @SerialName("server_tool")
    data class ServerTool(
        val toolCallId: String,
        val toolName: String,
        val input: JsonElement? = null,
        val output: JsonElement? = null,
        val status: ServerToolStatus,
        override var metadata: JsonObject? = null,
    ) : UIMessagePart() {
        val isFinished: Boolean
            get() = status == ServerToolStatus.COMPLETED || status == ServerToolStatus.FAILED
    }

    @Serializable
    @SerialName("tool")
    data class Tool(
        val toolCallId: String,
        val toolName: String,
        val input: String,
        val output: List<UIMessagePart> = emptyList(),
        val approvalState: ToolApprovalState = ToolApprovalState.Auto,
        /**
         * Unix-millisecond timestamp set by [GenerationHandler] right before it actually
         * starts running the tool's `execute` body. Persisted before execution begins so
         * that on a process kill mid-execute, the post-restart replay can detect that a
         * previous attempt started but didn't complete (output is empty + this is set)
         * and refuse to silently re-run the tool — re-running could double-charge a
         * remote, double-send a message, or duplicate any other side effect. Null means
         * "never started" (Approved-but-not-yet-tried).
         */
        val executionStartedAt: Long? = null,
        override var metadata: JsonObject? = null
    ) : UIMessagePart() {
        /** Whether the tool has been executed (has output) */
        val isExecuted: Boolean get() = output.isNotEmpty()

        /** Whether the tool is pending user approval */
        val isPending: Boolean get() = !isExecuted && approvalState is ToolApprovalState.Pending

        /** Whether generation can resume and handle this tool immediately */
        val canResumeExecution: Boolean get() = !isExecuted && approvalState.canResumeToolExecution()

        /**
         * True iff a previous execution attempt was interrupted: approvalState is Approved or
         * Auto, output is empty, and executionStartedAt is set. Auto tools take the identical
         * mark-then-execute path as Approved ones in GenerationLoop, so they need the same
         * detection - otherwise an Auto tool killed mid-execute is silently re-run on replay.
         * The resume path uses this to synthesise a "we don't know whether the side effect
         * happened" Denied envelope instead of re-running.
         */
        val isInterruptedAttempt: Boolean
            get() = (approvalState is ToolApprovalState.Approved ||
                approvalState is ToolApprovalState.AutoApproved ||
                approvalState is ToolApprovalState.Auto) &&
                output.isEmpty() && executionStartedAt != null

        /** Parse input string as JsonElement */
        fun inputAsJson(): JsonElement = runCatching {
            json.parseToJsonElement(input.ifBlank { "{}" })
        }.getOrElse { JsonObject(emptyMap()) }

        fun merge(other: Tool): Tool {
            return Tool(
                toolCallId = toolCallId,
                toolName = if (other.toolName.isBlank()) toolName else other.toolName,
                input = input + other.input,
                output = output + other.output,
                approvalState = approvalState,
                executionStartedAt = executionStartedAt ?: other.executionStartedAt,
                metadata = if (other.metadata != null) other.metadata else metadata,
            )
        }
    }
}
