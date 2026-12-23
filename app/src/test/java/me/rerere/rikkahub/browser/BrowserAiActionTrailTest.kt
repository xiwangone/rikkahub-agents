package me.rerere.rikkahub.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Coverage for the recent-actions trail behind the AI action stripe:
 * [BrowserController.appendAction] is the only writer and
 * [BrowserController.recentActionsFlow] the only reader. The trail is a
 * process-wide singleton with no reset hook, so every case uses unique
 * labels and asserts relative order instead of absolute contents.
 */
class BrowserAiActionTrailTest {

    @Test
    fun `appended actions are newest first and trimmed`() {
        BrowserController.appendAction("  trail-first  ")
        BrowserController.appendAction("trail-second")

        val actions = BrowserController.recentActionsFlow().value
        assertEquals("trail-second", actions[0])
        assertEquals("trail-first", actions[1])
    }

    @Test
    fun `blank labels are ignored`() {
        BrowserController.appendAction("trail-marker")
        val before = BrowserController.recentActionsFlow().value

        BrowserController.appendAction("   ")
        BrowserController.appendAction("")

        assertEquals(before, BrowserController.recentActionsFlow().value)
    }

    @Test
    fun `trail caps at twenty entries keeping the newest`() {
        (1..21).forEach { BrowserController.appendAction("trail-cap-$it") }

        val actions = BrowserController.recentActionsFlow().value
        assertEquals(20, actions.size)
        assertEquals("trail-cap-21", actions.first())
        assertFalse(actions.contains("trail-cap-1"))
    }
}
