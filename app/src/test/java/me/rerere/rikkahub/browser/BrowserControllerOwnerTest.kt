package me.rerere.rikkahub.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserControllerOwnerTest {
    @Test
    fun `active conversation can use its own browser only`() {
        assertTrue(browserOwnerMatches("conversation-a", "conversation-a", allowAdoptUnownedForeground = false))
        assertFalse(browserOwnerMatches("conversation-a", "conversation-b", allowAdoptUnownedForeground = true))
        assertFalse(browserOwnerMatches("conversation-a", null, allowAdoptUnownedForeground = true))
    }

    @Test
    fun `only browser open can adopt an unowned foreground session`() {
        assertTrue(browserOwnerMatches(null, "conversation-a", allowAdoptUnownedForeground = true))
        assertFalse(browserOwnerMatches(null, "conversation-a", allowAdoptUnownedForeground = false))
        assertFalse(browserOwnerMatches(null, null, allowAdoptUnownedForeground = true))
    }
}
