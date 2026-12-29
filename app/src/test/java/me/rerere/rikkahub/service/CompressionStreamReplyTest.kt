package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CompressionStreamReplyTest {
    @Test
    fun `streamed reply is merged into the summary`() = runTest {
        var received = 0
        val reply = flowOf(
            StreamChunk.ReasoningDelta("r", "planning"),
            StreamChunk.TextDelta("t", "[Summary of "),
            StreamChunk.TextDelta("t", "previous conversation]"),
            StreamChunk.Finish(finishReason = "stop"),
        ).collectCompressionReply(Model(modelId = "test")) { received++ }

        // toText 按 part 以换行拼接，reasoning 占空槽；生产侧取摘要时 trim
        assertEquals("[Summary of previous conversation]", reply.toText().trim())
        assertEquals(1, received)
    }

    @Test
    fun `stream closed without a finish reason is rejected as retryable`() = runTest {
        val result = runCatching {
            flowOf(
                StreamChunk.TextDelta("t", "[Summary of "),
                StreamChunk.Finish(finishReason = null),
            ).collectCompressionReply(Model(modelId = "test"))
        }

        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun `truncated finish is rejected even with a finish reason`() = runTest {
        val result = runCatching {
            flowOf(
                StreamChunk.TextDelta("t", "[Summary of "),
                StreamChunk.Finish(finishReason = "in_progress", truncated = true),
            ).collectCompressionReply(Model(modelId = "test"))
        }

        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun `length truncation finish reasons are rejected as retryable`() = runTest {
        // 干净结束但被输出上限截断：truncated=false，摘要只有半截，不能存检查点。
        // 三种协议写法 + Responses 的 incomplete 变体都要拦。
        for (reason in listOf("length", "max_tokens", "MAX_TOKENS", "incomplete:max_output_tokens")) {
            val result = runCatching {
                flowOf(
                    StreamChunk.TextDelta("t", "[Summary of "),
                    StreamChunk.Finish(finishReason = reason, truncated = false),
                ).collectCompressionReply(Model(modelId = "test"))
            }

            assertTrue("reason=$reason", result.exceptionOrNull() is IOException)
        }
    }

    @Test
    fun `stream without any finish chunk is rejected`() = runTest {
        val result = runCatching {
            flowOf(StreamChunk.TextDelta("t", "partial"))
                .collectCompressionReply(Model(modelId = "test"))
        }

        assertTrue(result.exceptionOrNull() is IOException)
    }
}
