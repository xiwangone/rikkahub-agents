package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatNotificationApprovalDataTest {

    private val approve = ChatNotificationActionReceiver.ACTION_APPROVE_ONCE
    private val deny = ChatNotificationActionReceiver.ACTION_DENY

    @Test
    fun `approval data is unique per conversation call and action`() {
        val first = notificationApprovalData("conv-1", "call-1", approve)
        assertEquals(first, notificationApprovalData("conv-1", "call-1", approve))
        // A later call in the same conversation gets a different identity,
        // so its PendingIntent cannot retarget the earlier action.
        assertNotEquals(first, notificationApprovalData("conv-1", "call-2", approve))
        assertNotEquals(first, notificationApprovalData("conv-2", "call-1", approve))
        assertNotEquals(first, notificationApprovalData("conv-1", "call-1", deny))
    }

    @Test
    fun `data match check rejects retargeted extras`() {
        val data = notificationApprovalData("conv-1", "call-1", approve)
        assertTrue(notificationApprovalDataMatches(data, "conv-1", "call-1", approve))
        assertFalse(notificationApprovalDataMatches(data, "conv-1", "call-2", approve))
        assertFalse(notificationApprovalDataMatches(data, "conv-1", "call-1", deny))
        assertFalse(notificationApprovalDataMatches(null, "conv-1", "call-1", approve))
        assertFalse(notificationApprovalDataMatches(data, "conv-1", "call-1", null))
    }

    @Test
    fun `segments with separators cannot forge another call`() {
        val forged = notificationApprovalData("conv-1", "call-1/x", approve)
        assertFalse(notificationApprovalDataMatches(forged, "conv-1", "call-1", approve))
        assertTrue(notificationApprovalDataMatches(forged, "conv-1", "call-1/x", approve))
    }
}
