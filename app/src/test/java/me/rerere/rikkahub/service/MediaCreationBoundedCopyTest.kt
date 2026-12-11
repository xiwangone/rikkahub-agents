package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Media result downloads are capped: overflow must abort with an explicit error. */
class MediaCreationBoundedCopyTest {

    @Test
    fun `copy within the cap writes the full content`() = runBlocking {
        val out = ByteArrayOutputStream()
        copyBoundedOrThrow(ByteArrayInputStream(ByteArray(1_000) { 3 }), out, maxBytes = 2_000) { "too large" }
        assertArrayEquals(ByteArray(1_000) { 3 }, out.toByteArray())
    }

    @Test
    fun `copy past the cap throws the too-large error`() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                copyBoundedOrThrow(
                    ByteArrayInputStream(ByteArray(10_000)),
                    ByteArrayOutputStream(),
                    maxBytes = 1_000,
                ) { "too large" }
            }
        }
    }
}
