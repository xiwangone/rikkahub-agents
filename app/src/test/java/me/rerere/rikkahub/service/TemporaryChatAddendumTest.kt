package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TemporaryChatAddendumTest {
    @Test
    fun `non temporary keeps existing addendum untouched`() {
        assertNull(temporaryChatAddendum(isTemporary = false, existing = null))
        assertEquals("keep", temporaryChatAddendum(isTemporary = false, existing = "keep"))
    }

    @Test
    fun `temporary appends notice after existing addendum`() {
        val result = temporaryChatAddendum(isTemporary = true, existing = "surface note")
        assertTrue(result!!.startsWith("surface note"))
        assertTrue(result.contains("Temporary chat:"))
        assertTrue(result.contains("side effects"))
    }

    @Test
    fun `temporary without existing is just the notice`() {
        val result = temporaryChatAddendum(isTemporary = true, existing = null)
        assertTrue(result!!.startsWith("Temporary chat:"))
    }
}
