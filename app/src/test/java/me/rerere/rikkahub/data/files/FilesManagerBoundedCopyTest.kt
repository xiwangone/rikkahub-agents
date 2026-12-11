package me.rerere.rikkahub.data.files

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException

/** Bounded attachment landing and message-image reads must fail loudly on overflow. */
class FilesManagerBoundedCopyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `copy within the cap lands the full content`() {
        val target = tempFolder.newFile("ok.bin")
        copyBounded(ByteArrayInputStream(ByteArray(1_000) { 7 }), target, maxBytes = 2_000)
        assertTrue(target.isFile)
        assertTrue(target.length() == 1_000L)
    }

    @Test
    fun `copy past the cap throws and deletes the partial file`() {
        val target = tempFolder.newFile("big.bin")
        assertThrows(IOException::class.java) {
            copyBounded(ByteArrayInputStream(ByteArray(10_000)), target, maxBytes = 1_000)
        }
        assertFalse("partial oversized attachment must not stay on disk", target.exists())
    }

    @Test
    fun `bounded read returns content within the cap`() {
        val bytes = readBounded(ByteArrayInputStream(byteArrayOf(1, 2, 3)), maxBytes = 10)
        assertArrayEquals(byteArrayOf(1, 2, 3), bytes)
    }

    @Test
    fun `bounded read past the cap throws instead of truncating silently`() {
        assertThrows(IllegalStateException::class.java) {
            readBounded(ByteArrayInputStream(ByteArray(10_000)), maxBytes = 1_000)
        }
    }
}
