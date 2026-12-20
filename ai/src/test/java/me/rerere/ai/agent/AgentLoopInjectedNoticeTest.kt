package me.rerere.ai.agent

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 步前注入的消息（预算/进度提醒）必须换来一次模型请求。
 *
 * 回归背景：注入了提醒、但当前没有待执行工具时，循环会把「没有待执行工具」当成「模型已说完」，
 * 直接收尾 → 提醒只进历史、不产生请求，用户看到「提醒之后直接断」。
 */
class AgentLoopInjectedNoticeTest {
    private val model = Model(modelId = "injected-notice-test")
    private val setting = ProviderSetting.OpenAI()

    @Test
    fun `injected notice at step boundary triggers another model request`() = runBlocking {
        val requests = mutableListOf<List<UIMessage>>()
        var providerCalls = 0
        var noticeInjected = false

        val provider = TestProvider { _, messages, _ ->
            providerCalls++
            requests += messages
            TextGenerationResult(
                id = "response-$providerCalls",
                model = model.modelId,
                message = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("turn $providerCalls")),
                ),
                finishReason = "stop",
            )
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model))

            override suspend fun beforeStep(step: StepContext): StepDecision {
                if (step.stepIndex >= 1 && !noticeInjected) {
                    noticeInjected = true
                    return StepDecision.Append(
                        UIMessage.user("PROGRESS NOTICE: report progress first").copy(isSynthetic = true),
                    )
                }
                return StepDecision.Continue
            }
        }
        val events = mutableListOf<AgentEvent>()

        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = setting,
                messages = listOf(UIMessage.user("start")),
                stream = false,
                maxSteps = 4,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)

        // 注入过的提醒必须进入某一次请求，并因此多出一次生成
        assertEquals(2, providerCalls)
        assertTrue(requests[1].any { it.toText().contains("PROGRESS NOTICE") })
        // 同一条助手消息会累积多步文本（turn 1 + turn 2），只断言第二步确实发生
        assertTrue((events.last() as AgentEvent.Finished).message.toText().contains("turn 2"))
    }

    @Test
    fun `no injection still finishes after a single request`() = runBlocking {
        var providerCalls = 0
        val provider = TestProvider { _, _, _ ->
            providerCalls++
            TextGenerationResult(
                id = "response-$providerCalls",
                model = model.modelId,
                message = UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("done")),
                ),
                finishReason = "stop",
            )
        }
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model))
        }
        val events = mutableListOf<AgentEvent>()

        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = setting,
                messages = listOf(UIMessage.user("start")),
                stream = false,
                maxSteps = 4,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)

        assertEquals(1, providerCalls)
        assertEquals("done", (events.last() as AgentEvent.Finished).message.toText().trim())
    }

    /**
     * 预算提醒后空输出续写：提醒与 CONTINUE 都是 user 角色合成消息。
     * finishStep 误返回历史末尾提醒时，工作消息不能被换成提醒，
     * 续写步的流式合并必须产出 BUDGET-OK 而不是崩溃。
     */
    @Test
    fun `advisory empty output continue streams result after synthetic notices`() = runBlocking {
        var providerCalls = 0
        val provider = TestProvider(
            generate = { _, _, _ -> error("streaming only") },
            stream = { _, messages, _ ->
                providerCalls++
                val allText = messages.joinToString("\n") { it.toText() }
                flow {
                    when {
                        "CONTINUE:" in allText -> emitText("BUDGET-OK")
                        "TIME BUDGET NOTICE" in allText -> emitReasoningOnly()
                        else -> emitText("turn 1")
                    }
                }
            },
        )
        var stage = 0
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model))

            override suspend fun beforeStep(step: StepContext): StepDecision = when {
                step.stepIndex >= 1 && stage == 0 -> {
                    stage = 1
                    StepDecision.Append(
                        UIMessage.user("TIME BUDGET NOTICE: plan").copy(isSynthetic = true),
                    )
                }
                step.stepIndex >= 2 && stage == 1 -> {
                    stage = 2
                    StepDecision.RetryCurrentStep(
                        inject = UIMessage.user("CONTINUE: reply").copy(isSynthetic = true),
                    )
                }
                else -> StepDecision.Continue
            }

            // 模拟钩子误把历史末尾合成提醒当本步结果返回。
            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage =
                if (stage == 1) {
                    UIMessage.user("TIME BUDGET NOTICE: plan").copy(isSynthetic = true)
                } else {
                    message
                }
        }
        val events = mutableListOf<AgentEvent>()
        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = setting,
                messages = listOf(UIMessage.user("start")),
                stream = true,
                maxSteps = 6,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)

        assertEquals(3, providerCalls)
        val finished = (events.last() as AgentEvent.Finished).message
        assertEquals(MessageRole.ASSISTANT, finished.role)
        assertTrue(finished.toText().contains("BUDGET-OK"))
    }

    /** 续写后仍空输出：走 FALLBACK 停轮，最终消息仍是助手消息。 */
    @Test
    fun `advisory empty after retry stops with assistant fallback message`() = runBlocking {
        var providerCalls = 0
        val provider = TestProvider(
            generate = { _, _, _ -> error("streaming only") },
            stream = { _, messages, _ ->
                providerCalls++
                val allText = messages.joinToString("\n") { it.toText() }
                flow {
                    if ("TIME BUDGET NOTICE" in allText || "CONTINUE:" in allText) {
                        emitReasoningOnly()
                    } else {
                        emitText("turn 1")
                    }
                }
            },
        )
        var stage = 0
        val hooks = object : AgentHooks {
            override suspend fun prepareStep(messages: List<UIMessage>) =
                StepRequest(messages, TextGenerationParams(model))

            override suspend fun beforeStep(step: StepContext): StepDecision = when {
                step.stepIndex >= 1 && stage == 0 -> {
                    stage = 1
                    StepDecision.Append(
                        UIMessage.user("TIME BUDGET NOTICE: plan").copy(isSynthetic = true),
                    )
                }
                step.stepIndex >= 2 && stage == 1 -> {
                    stage = 2
                    StepDecision.RetryCurrentStep(
                        inject = UIMessage.user("CONTINUE: reply").copy(isSynthetic = true),
                    )
                }
                step.stepIndex >= 3 && stage == 2 -> {
                    stage = 3
                    // FALLBACK：补兜底说明后停轮，不再发起生成。
                    StepDecision.Stop(AgentFinishReason.Completed)
                }
                else -> StepDecision.Continue
            }

            override suspend fun finishStep(message: UIMessage, newPartsFrom: Int): UIMessage =
                if (stage in 1..2) {
                    UIMessage.user("synthetic notice").copy(isSynthetic = true)
                } else {
                    message
                }
        }
        val events = mutableListOf<AgentEvent>()
        runAgent(
            AgentRequest(
                provider = provider,
                providerSetting = setting,
                messages = listOf(UIMessage.user("start")),
                stream = true,
                maxSteps = 6,
                retry = RetryPolicy.NONE,
            ),
            hooks,
        ).collect(events::add)

        assertEquals(3, providerCalls)
        val finished = (events.last() as AgentEvent.Finished).message
        assertEquals(MessageRole.ASSISTANT, finished.role)
        assertTrue(finished.toText().contains("turn 1"))
    }

    /**
     * 收尾总结类合成提醒（WRAP_UP / token 预算同走 terminalSummary
     * Append）：总结步产出文本后停轮，最终消息是助手总结而非提醒。
     */
    @Test
    fun `terminal summary notice wrap up and token paths finish with assistant summary`() =
        runBlocking {
            for (noticeText in listOf("WRAP UP NOTICE", "TOKEN BUDGET NOTICE")) {
                var providerCalls = 0
                val provider = TestProvider(
                    generate = { _, _, _ -> error("streaming only") },
                    stream = { _, messages, _ ->
                        providerCalls++
                        val allText = messages.joinToString("\n") { it.toText() }
                        flow {
                            if (noticeText in allText) emitText("SUMMARY-OK")
                            else emitText("turn 1")
                        }
                    },
                )
                var injected = false
                val hooks = object : AgentHooks {
                    override suspend fun prepareStep(messages: List<UIMessage>) =
                        StepRequest(messages, TextGenerationParams(model))

                    override suspend fun beforeStep(step: StepContext): StepDecision =
                        if (step.stepIndex >= 1 && !injected) {
                            injected = true
                            StepDecision.Append(
                                UIMessage.user(noticeText).copy(isSynthetic = true),
                                terminalSummary = true,
                            )
                        } else {
                            StepDecision.Continue
                        }

                    override suspend fun finishStep(
                        message: UIMessage,
                        newPartsFrom: Int,
                    ): UIMessage =
                        if (injected) {
                            UIMessage.user(noticeText).copy(isSynthetic = true)
                        } else {
                            message
                        }
                }
                val events = mutableListOf<AgentEvent>()
                runAgent(
                    AgentRequest(
                        provider = provider,
                        providerSetting = setting,
                        messages = listOf(UIMessage.user("start")),
                        stream = true,
                        maxSteps = 6,
                        retry = RetryPolicy.NONE,
                    ),
                    hooks,
                ).collect(events::add)

                assertEquals(noticeText, 2, providerCalls)
                val finished = (events.last() as AgentEvent.Finished).message
                assertEquals(noticeText, MessageRole.ASSISTANT, finished.role)
                assertTrue(noticeText, finished.toText().contains("SUMMARY-OK"))
            }
        }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<StreamChunk>.emitText(text: String) {
        emit(StreamChunk.TextStart("t1"))
        emit(StreamChunk.TextDelta("t1", text))
        emit(StreamChunk.TextEnd("t1"))
        emit(StreamChunk.Finish(finishReason = "stop"))
    }

    private suspend fun kotlinx.coroutines.flow.FlowCollector<StreamChunk>.emitReasoningOnly() {
        emit(StreamChunk.ReasoningStart("r1"))
        emit(StreamChunk.ReasoningDelta("r1", "thinking"))
        emit(StreamChunk.ReasoningEnd("r1"))
        emit(StreamChunk.Finish(finishReason = "stop"))
    }

    private class TestProvider(
        private val stream: (
            suspend (ProviderSetting, List<UIMessage>, TextGenerationParams) -> Flow<StreamChunk>
        )? = null,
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
        ): Flow<StreamChunk> =
            stream?.invoke(providerSetting, messages, params)
                ?: flow { error("streaming is not used in this synthetic test") }

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = flow { error("image generation is not used in this synthetic test") }
    }
}
