package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun `stashed locked reply is consumed exactly once`() {
        var nextToken = 0
        val store = NotificationReplyHandoffStore { "token-${nextToken++}" }
        val reply = PendingNotificationReply(
            conversationId = "conv-1",
            text = "typed while locked",
            notificationId = 42,
        )
        val token = store.stash(reply)
        assertEquals(reply, store.consume(token))
        assertNull("second consume must not replay the reply", store.consume(token))
        assertNull(store.consume(null))
        assertNull(store.consume("unknown-token"))
    }

    @Test
    fun `duplicate stash of the same reply reuses one token`() {
        var nextToken = 0
        val store = NotificationReplyHandoffStore { "token-${nextToken++}" }
        val reply = PendingNotificationReply("conv-1", "same text", 42)
        val first = store.stash(reply)
        val second = store.stash(reply.copy())
        assertEquals(first, second)
        assertEquals(1, store.pendingCount())
        assertEquals(reply, store.consume(first))
        assertEquals(0, store.pendingCount())
    }

    @Test
    fun `distinct replies stash separately and the store stays bounded`() {
        var nextToken = 0
        val store = NotificationReplyHandoffStore { "token-${nextToken++}" }
        val tokens = (1..12).map { index ->
            store.stash(PendingNotificationReply("conv-$index", "text $index", index))
        }
        assertEquals("oldest entries are evicted past the cap", 8, store.pendingCount())
        assertNull("evicted reply no longer replays", store.consume(tokens.first()))
        assertEquals(
            PendingNotificationReply("conv-12", "text 12", 12),
            store.consume(tokens.last()),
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
