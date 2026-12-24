package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class NewChatLeaveConfirmationTest {
    @Test
    fun `new chat navigation waits for temporary leave confirmation`() {
        var pendingLeaveAction: (() -> Unit)? = null
        var navigationCount = 0

        requestNewChat(
            requestLeaveTemporaryIfNeeded = { action -> pendingLeaveAction = action },
            navigateToNewChat = { navigationCount++ },
        )

        assertEquals(0, navigationCount)
        assertNotNull(pendingLeaveAction)
        pendingLeaveAction!!.invoke()
        assertEquals(1, navigationCount)
    }

    @Test
    fun `cancelled temporary leave does not navigate`() {
        var pendingLeaveAction: (() -> Unit)? = null
        var navigationCount = 0

        requestNewChat(
            requestLeaveTemporaryIfNeeded = { action -> pendingLeaveAction = action },
            navigateToNewChat = { navigationCount++ },
        )

        // Dismissing the confirmation drops its pending action.
        pendingLeaveAction = null
        assertEquals(0, navigationCount)
    }

    @Test
    fun `ordinary conversation leave handler can proceed immediately`() {
        var navigationCount = 0

        requestNewChat(
            requestLeaveTemporaryIfNeeded = { action -> action() },
            navigateToNewChat = { navigationCount++ },
        )

        assertEquals(1, navigationCount)
    }
}
