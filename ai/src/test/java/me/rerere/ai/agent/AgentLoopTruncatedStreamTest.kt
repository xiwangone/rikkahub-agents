package me.rerere.ai.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopTruncatedStreamTest {
    private val model = Model(modelId = "truncated-stream-test")

    @Test
    fun `truncated tool call is settled interrupted and never executed or approved`() = runBlocking {
        var toolExecutions = 0
        var approvalDecisions = 0
        val tool = Tool("work", "Synthetic test tool", needsApproval = { true }, execute = {
            toolExecutions++
            listOf(UIMessagePart.Text("work finished"))
        })
        val provider = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = error("generate not used")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                emit(StreamChunk.ToolCallStart("call-1", "work"))
                emit(StreamChunk.ToolCallDelta("call-1", inputDelta = "{\"path\":"))
                emit(StreamChunk.ToolCallEnd("call-1"))
                emit(StreamChunk.Finish(truncated = true))
            }

            override suspend fun generateImage(
                providerSetting: ProviderSetting,
                params: ImageGenerationParams,
            ): Flow<ImageGenerationItem> = flow { error("image not used") }
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>): StepRequest =
                StepRequest(messages, TextGenerationParams(model))

            override suspend fun decideApproval(
                tool: UIMessagePart.Tool,
                declaredApproval: Boolean,
            ): ToolApprovalState {
                approvalDecisions++
                return ToolApprovalState.Pending
            }
        }

        val events = mutableListOf<AgentEvent>()
        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = ProviderSetting.OpenAI(),
                messages = listOf(UIMessage.user("start")),
                tools = listOf(tool),
                stream = true,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)

        val finished = events.last() as AgentEvent.Finished
        assertEquals(AgentFinishReason.StreamTruncated, finished.reason)
        assertTrue(finished.message.streamTruncated)
        assertEquals(0, toolExecutions)
        assertEquals(0, approvalDecisions)
        val settled = finished.message.getTools().single()
        assertTrue(settled.approvalState is ToolApprovalState.Interrupted)
        assertTrue(settled.output.isNotEmpty())
        assertEquals(MessageRole.ASSISTANT, finished.message.role)
    }
}
