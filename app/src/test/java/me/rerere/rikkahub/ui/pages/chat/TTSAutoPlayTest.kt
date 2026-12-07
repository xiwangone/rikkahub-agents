package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.rikkahub.service.PREV_JOB_JOIN_TIMEOUT_MS
import me.rerere.rikkahub.ui.components.message.APPROVAL_INFLIGHT_RESET_MS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-3: only the conversation that just finished may trigger TTS auto-play.
 * A background conversation completing must not make the foreground
 * conversation read its own last message aloud.
 */
class TTSAutoPlayTest {

    private val foreground = Uuid.random()
    private val background = Uuid.random()

    @Test fun finishedForegroundConversationTriggersAutoPlay() {
        assertTrue(isGenerationDoneForCurrentConversation(foreground, foreground))
    }

    @Test fun finishedBackgroundConversationDoesNotTriggerAutoPlay() {
        assertFalse(isGenerationDoneForCurrentConversation(background, foreground))
    }
}

/**
 * P1-2: the local approval debounce reset window must stay above the prior-job
 * join timeout in handleToolApproval (10 s). A shorter window would re-enable
 * the buttons while the first decision is still being applied, defeating the
 * double-tap debounce the flag exists for.
 */
class ApprovalInflightResetTest {
    @Test fun resetWindowExceedsPriorJobJoinTimeout() {
        assertTrue(APPROVAL_INFLIGHT_RESET_MS > PREV_JOB_JOIN_TIMEOUT_MS)
    }
}
