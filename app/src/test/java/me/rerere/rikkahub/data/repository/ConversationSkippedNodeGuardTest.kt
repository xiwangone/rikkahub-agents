package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ConversationSkippedNodeGuardTest {
    @Test
    fun completeSnapshotMayRewriteNodes() {
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = emptyList())
        assertFalse(shouldRefuseNodeRewrite(conversation))
    }

    @Test
    fun skippedLoadRefusesNodeRewrite() {
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = emptyList(),
            skippedNodeCount = 64,
        )
        assertTrue(shouldRefuseNodeRewrite(conversation))
    }
}
