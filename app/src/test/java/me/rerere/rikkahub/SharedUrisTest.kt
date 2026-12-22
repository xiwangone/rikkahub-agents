package me.rerere.rikkahub

import me.rerere.rikkahub.utils.normalizeSharedStreams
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
    @Test
    fun `dropped count reports cap overflow only`() {
        val over = normalizeSharedStreams((1..12).map { "content://$it" })
        assertEquals(9, over.uris.size)
        assertEquals(3, over.droppedCount)
        val under = normalizeSharedStreams(listOf("content://a", "content://a", ""))
        assertEquals(1, under.uris.size)
        assertEquals(0, under.droppedCount)
    }
}
