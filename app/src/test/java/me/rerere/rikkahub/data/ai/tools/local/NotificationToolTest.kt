package me.rerere.rikkahub.data.ai.tools.local

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationToolTest {

    // Success path requires NotificationManagerCompat — instrumented test required.

    @Test(expected = IllegalStateException::class)
    fun `post_notification throws when title is missing`() {
        // Tool calls error("title is required") -> IllegalStateException
        val tool = notificationTool(NULL_CONTEXT)
        execTool(tool, """{}""")
    }

    @Test
    fun `auto ids never repeat within the same second`() {
        val generator = AutoNotificationIdGenerator(seed = 1_700_000_000)
        val ids = (1..1_000).map { generator.next() }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { it > 0 })
    }

    @Test
    fun `auto ids wrap past overflow without returning zero or negatives`() {
        val generator = AutoNotificationIdGenerator(seed = Int.MAX_VALUE - 1)
        assertEquals(Int.MAX_VALUE, generator.next())
        val wrapped = generator.next()
        assertTrue(wrapped > 0)
        assertTrue(generator.next() > wrapped)
    }

    @Test
    fun `only a user-disabled channel counts as blocked`() {
        assertTrue(isNotificationChannelBlocked(NotificationManager.IMPORTANCE_NONE))
        assertFalse(isNotificationChannelBlocked(NotificationManager.IMPORTANCE_DEFAULT))
        assertFalse(isNotificationChannelBlocked(NotificationManager.IMPORTANCE_LOW))
        assertFalse(isNotificationChannelBlocked(null))
    }
}
