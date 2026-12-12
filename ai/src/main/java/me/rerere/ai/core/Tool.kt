package me.rerere.ai.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

// 注意：此类故意不加 @Serializable —— parameters/systemPrompt/needsApproval/execute
// 都是 lambda，kotlinx.serialization 无法序列化函数类型。加注解只是哑弹，
// 编译期不报错但运行期 encode 会炸，且全仓库无人序列化它。如未来需要持久化
// 工具定义，请先把可序列化的数据部分抽成独立 data class。
/**
 * Result of resolving tool arguments before the approval decision. Prepared input is persisted on
 * the tool message, so the approval UI and execute callback observe the same values.
 */
sealed interface ToolApprovalPreparation {
    data class Prepared(val input: JsonElement) : ToolApprovalPreparation

    data class Failed(val output: List<UIMessagePart>) : ToolApprovalPreparation {
        init {
            require(output.isNotEmpty()) { "A failed approval preparation must have visible output" }
        }
    }
}

data class Tool(
    val name: String,
    val description: String,
    val parameters: () -> InputSchema? = { null },
    val systemPrompt: (model: Model, messages: List<UIMessage>) -> String = { _, _ -> "" },
    val needsApproval: (JsonElement) -> Boolean = { false },
    val execute: suspend (JsonElement) -> List<UIMessagePart>,
    /** Resolve user-visible/effective arguments before approval; defaults to identity. */
    val prepareForApproval: suspend (JsonElement) -> ToolApprovalPreparation = {
        ToolApprovalPreparation.Prepared(it)
    },
)

@Serializable
sealed class InputSchema {
    @Serializable
    @SerialName("object")
    data class Obj(
        val properties: JsonObject,
        val required: List<String>? = null,
    ) : InputSchema()
}
