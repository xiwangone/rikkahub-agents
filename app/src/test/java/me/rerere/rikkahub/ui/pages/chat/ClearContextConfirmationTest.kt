package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClearContextConfirmationTest {

    @Test
    fun `cancel leaves clear callback untouched`() {
        var clearCalls = 0
        val confirmation = ClearContextConfirmation {
            clearCalls++
            Job().apply { complete() }
        }

        confirmation.request()
        assertTrue(confirmation.visible.value)
        confirmation.cancel()
        confirmation.confirm()

        assertFalse(confirmation.visible.value)
        assertEquals(0, clearCalls)
    }

    @Test
    fun `confirm runs clear callback once only after request`() {
        var clearCalls = 0
        val confirmation = ClearContextConfirmation {
            clearCalls++
            Job().apply { complete() }
        }

        confirmation.confirm()
        assertEquals(0, clearCalls)
        confirmation.request()
        confirmation.confirm()
        confirmation.confirm()

        assertEquals(1, clearCalls)
        assertFalse(confirmation.visible.value)
    }
}
