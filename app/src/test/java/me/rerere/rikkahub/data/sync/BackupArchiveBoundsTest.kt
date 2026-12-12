package me.rerere.rikkahub.data.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackupArchiveBoundsTest {
    @Test
    fun `directory entries count toward the archive member limit`() {
        val input = BoundedBackupZipInputStream(
            ByteArrayInputStream(zip("one/" to "", "two/" to "", "three/" to "")),
            maxEntries = 2,
        )
        input.use { archive ->
            assertTrue(archive.nextEntry!!.isDirectory)
            archive.closeEntry()
            assertTrue(archive.nextEntry!!.isDirectory)
            archive.closeEntry()
            expectBackupCorrupt { archive.nextEntry }
        }
    }

    @Test
    fun `actual bytes from skipped entries count toward the archive budget`() {
        val input = BoundedBackupZipInputStream(
            ByteArrayInputStream(zip("ignored.bin" to "1234", "selected.bin" to "5678")),
            maxExpandedBytes = 6,
        )
        input.use { archive ->
            assertEquals("ignored.bin", archive.nextEntry!!.name)
            archive.closeEntry()
            assertEquals("selected.bin", archive.nextEntry!!.name)
            expectBackupCorrupt { archive.closeEntry() }
        }
    }

    @Test
    fun `JSON budget accepts exact limits and rejects aggregate overflow`() {
        val budget = BackupJsonBudget(maxEntryBytes = 4, maxTotalBytes = 8)
        assertEquals("1234", budget.readText(ByteArrayInputStream("1234".toByteArray())))
        assertEquals("5678", budget.readText(ByteArrayInputStream("5678".toByteArray())))
        expectBackupCorrupt { budget.readText(ByteArrayInputStream("9".toByteArray())) }
    }

    @Test
    fun `JSON budget rejects a single entry over its limit`() {
        val budget = BackupJsonBudget(maxEntryBytes = 4, maxTotalBytes = 20)
        expectBackupCorrupt { budget.readText(ByteArrayInputStream("12345".toByteArray())) }
    }

    @Test
    fun `decrypted output accepts the exact limit and rejects the next byte`() {
        val output = ByteArrayOutputStream()
        val limited = LimitedBackupOutputStream(output, maxBytes = 4)
        limited.write("1234".toByteArray())
        assertEquals("1234", output.toString(Charsets.UTF_8.name()))
        expectBackupCorrupt { limited.write('5'.code) }
    }

    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { archive ->
            entries.forEach { (name, content) ->
                archive.putNextEntry(ZipEntry(name))
                archive.write(content.toByteArray())
                archive.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun expectBackupCorrupt(block: () -> Unit) {
        try {
            block()
            fail("expected BackupCorruptException")
        } catch (_: BackupCorruptException) {
            // expected
        }
    }
}
