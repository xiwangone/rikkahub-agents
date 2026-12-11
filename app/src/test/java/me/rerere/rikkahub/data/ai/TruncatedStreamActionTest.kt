package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TruncatedStreamActionTest {

    private fun assistant(
        parts: List<UIMessagePart>,
        finishReason: String? = null,
        streamTruncated: Boolean = false,
    ): UIMessage = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts,
        finishReason = finishReason,
        streamTruncated = streamTruncated,
    )

    @Test
    fun reasoningOnlyTruncationAutoContinues() {
        val message = assistant(
            parts = listOf(UIMessagePart.Reasoning(reasoning = "still thinking")),
            streamTruncated = true,
        )
        assertEquals(
            TruncatedStreamAction.AUTO_CONTINUE,
            truncatedStreamAction(message, newPartsFrom = 0, autoContinueCount = 0),
        )
    }

    @Test
    fun emptyTruncationAutoContinuesThenMarksIncompleteWhenExhausted() {
        val message = assistant(parts = emptyList(), streamTruncated = true)
        assertEquals(
            TruncatedStreamAction.AUTO_CONTINUE,
            truncatedStreamAction(message, newPartsFrom = 0, autoContinueCount = 0),
        )
        // A second truncation after the single auto-continue is marked
        // incomplete instead of being recorded as success.
        assertEquals(
            TruncatedStreamAction.MARK_INCOMPLETE,
            truncatedStreamAction(message, newPartsFrom = 0, autoContinueCount = MAX_AUTO_CONTINUE),
        )
    }

    @Test
    fun toolTruncationAutoContinuesAndSettlesOnlyTheTruncatedCall() {
        val earlier = UIMessagePart.Tool(
            toolCallId = "earlier",
            toolName = "work",
            input = "{}",
            output = listOf(UIMessagePart.Text("done")),
        )
        val truncatedCall = UIMessagePart.Tool(
            toolCallId = "cut",
            toolName = "work",
            input = "{\"path\":",
        )
        val message = assistant(
            parts = listOf(earlier, truncatedCall),
            streamTruncated = true,
        )
        assertEquals(
            TruncatedStreamAction.AUTO_CONTINUE,
            truncatedStreamAction(message, newPartsFrom = 1, autoContinueCount = 0),
        )

        val settled = settleTruncatedStreamTools(message, setOf("cut"))
        val settledEarlier = settled.getTools().first { it.toolCallId == "earlier" }
        val settledCut = settled.getTools().first { it.toolCallId == "cut" }
        assertEquals(earlier, settledEarlier)
        assertTrue(settledCut.approvalState is ToolApprovalState.Interrupted)
        assertTrue(settledCut.output.isNotEmpty())
    }

    @Test
    fun legacyNoFinishReasonWithReasoningOrToolContentIsTruncated() {
        val reasoning = assistant(
            parts = listOf(UIMessagePart.Reasoning(reasoning = "thinking")),
        )
        assertEquals(
            TruncatedStreamAction.AUTO_CONTINUE,
            truncatedStreamAction(reasoning, newPartsFrom = 0, autoContinueCount = 0),
        )
        val tool = assistant(
            parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "work", input = "{")),
        )
        assertEquals(
            TruncatedStreamAction.MARK_INCOMPLETE,
            truncatedStreamAction(tool, newPartsFrom = 0, autoContinueCount = MAX_AUTO_CONTINUE),
        )
    }

    @Test
    fun normalFinishIsNotTruncated() {
        val message = assistant(
            parts = listOf(UIMessagePart.Text("complete answer")),
            finishReason = "stop",
        )
        assertEquals(
            TruncatedStreamAction.NONE,
            truncatedStreamAction(message, newPartsFrom = 0, autoContinueCount = 0),
        )
    }
}
