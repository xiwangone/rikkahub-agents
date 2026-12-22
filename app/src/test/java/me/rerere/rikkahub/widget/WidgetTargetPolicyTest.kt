package me.rerere.rikkahub.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WidgetTargetPolicyTest {
    @Test
    fun absentOrMalformedRecentIdFallsBackToNewConversation() {
        assertNull(recentConversationTarget(null, exists = false))
        assertNull(recentConversationTarget("", exists = false))
        assertNull(recentConversationTarget("not-a-uuid", exists = true))
    }

    @Test
    fun deletedRecentConversationFallsBackToNewConversation() {
        val id = "018f2b44-7f22-7c1f-8f6d-b297950d6c44"
        assertNull(recentConversationTarget(id, exists = false))
    }

    @Test
    fun existingRecentConversationIsRouted() {
        val id = "018f2b44-7f22-7c1f-8f6d-b297950d6c44"
        assertEquals(id, recentConversationTarget(id, exists = true))
    }
}
