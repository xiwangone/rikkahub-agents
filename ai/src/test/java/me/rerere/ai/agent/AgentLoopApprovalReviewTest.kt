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
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 预审钩子在循环里的落点：放行直接执行，未放行/抛错保持等待确认。 */
class AgentLoopApprovalReviewTest {
    private val model = Model(modelId = "approval-review-test")
    private val setting = ProviderSetting.OpenAI()

    @Test
    fun `review-approved call runs without waiting for the user`() = runBlocking {
        val executed = mutableListOf<String>()
        val finished = runWithReview(
            executed = executed,
            review = { _, calls -> calls.associate { it.toolCallId to ApprovalReview(true, "lists files") } },
        )

        assertEquals(AgentFinishReason.Completed, finished.reason)
        assertEquals(listOf("shell"), executed)
        assertEquals(
            ToolApprovalState.AutoApproved("lists files"),
            finished.message.getTools().single().approvalState,
        )
    }

    @Test
    fun `call the review does not approve still waits for the user`() = runBlocking {
        val executed = mutableListOf<String>()
        val finished = runWithReview(
            executed = executed,
            review = { _, calls -> calls.associate { it.toolCallId to ApprovalReview(false, "deletes files") } },
        )

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-1")), finished.reason)
        assertTrue(executed.isEmpty())
        assertEquals(ToolApprovalState.Pending, finished.message.getTools().single().approvalState)
    }

    @Test
    fun `review failure keeps the call pending instead of ending the run`() = runBlocking {
        val executed = mutableListOf<String>()
        val finished = runWithReview(
            executed = executed,
            review = { _, _ -> error("fast model unavailable") },
        )

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-1")), finished.reason)
        assertTrue(executed.isEmpty())
        assertEquals(ToolApprovalState.Pending, finished.message.getTools().single().approvalState)
    }

    @Test
    fun `mixed batch waits only for the calls that were not approved`() = runBlocking {
        val executed = mutableListOf<String>()
        val finished = runWithReview(
            executed = executed,
            callIds = listOf("call-1", "call-2"),
            review = { _, _ -> mapOf("call-1" to ApprovalReview(true, "safe")) },
        )

        assertEquals(AgentFinishReason.AwaitingApproval(setOf("call-2")), finished.reason)
        assertTrue(executed.isEmpty())
        val states = finished.message.getTools().associate { it.toolCallId to it.approvalState }
        assertEquals(ToolApprovalState.AutoApproved("safe"), states["call-1"])
        assertEquals(ToolApprovalState.Pending, states["call-2"])
    }

    private suspend fun runWithReview(
        executed: MutableList<String>,
        callIds: List<String> = listOf("call-1"),
        review: suspend (UIMessage, List<UIMessagePart.Tool>) -> Map<String, ApprovalReview>,
    ): AgentEvent.Finished {
        val tool = Tool(
            name = "shell",
            description = "Synthetic only",
            needsApproval = { true },
            execute = {
                executed += "shell"
                listOf(UIMessagePart.Text("done"))
            },
        )
        var providerCalls = 0
        val provider = TestProvider { _, _, _ ->
            providerCalls++
            if (providerCalls == 1) {
                TextGenerationResult(
                    id = "response-1",
                    model = model.modelId,
                    message = UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = callIds.map { UIMessagePart.Tool(it, tool.name, "{}") },
                    ),
                    finishReason = "tool_calls",
                )
            } else {
                TextGenerationResult(
                    id = "response-$providerCalls",
                    model = model.modelId,
                    message = UIMessage.assistant("finished"),
                    finishReason = "stop",
                )
            }
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model))

            override suspend fun reviewApprovals(
                message: UIMessage,
                calls: List<UIMessagePart.Tool>,
            ): Map<String, ApprovalReview> = review(message, calls)
        }
        val events = mutableListOf<AgentEvent>()
        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = setting,
                messages = listOf(UIMessage.user("start")),
                tools = listOf(tool),
                stream = false,
                maxSteps = 3,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)
        return events.last() as AgentEvent.Finished
    }

    private class TestProvider(
        private val generate: suspend (ProviderSetting, List<UIMessage>, TextGenerationParams) -> TextGenerationResult,
    ) : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = generate(providerSetting, messages, params)

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<me.rerere.ai.ui.StreamChunk> = flow { error("streaming is not used in this synthetic test") }

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = flow { error("image generation is not used in this synthetic test") }
    }
}
