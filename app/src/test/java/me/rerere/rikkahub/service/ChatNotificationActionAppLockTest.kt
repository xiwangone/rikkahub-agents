package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatNotificationActionAppLockTest {

    @Test
    fun `locked notification action requires existing app unlock flow`() {
        assertEquals(
            NotificationActionLockDecision.RequireUnlock,
            notificationActionLockDecision(isLockedNow = true),
        )
    }

    @Test
    fun `already authenticated notification action continues normally`() {
        // AppLock can be enabled while the current foreground session remains authenticated.
        assertEquals(
            NotificationActionLockDecision.Execute,
            notificationActionLockDecision(isLockedNow = false),
        )
    }
}
