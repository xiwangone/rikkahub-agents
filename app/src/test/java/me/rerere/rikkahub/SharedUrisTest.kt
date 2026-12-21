package me.rerere.rikkahub

import me.rerere.rikkahub.utils.normalizeSharedUris
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedUrisTest {
    @Test
    fun `dedupes blanks and caps shared images`() {
        val input = listOf("", "content://a", "content://a") + (1..12).map { "content://$it" }
        val result = normalizeSharedUris(input)
        assertEquals(9, result.size)
        assertEquals("content://a", result.first())
    }
}
