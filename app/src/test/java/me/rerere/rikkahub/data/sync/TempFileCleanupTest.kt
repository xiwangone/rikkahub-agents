package me.rerere.rikkahub.data.sync

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Coverage for [deleteTempOrLog]: the shared temp-cleanup helper used by the S3/WebDAV
 * restore paths and the local backup export. A real delete failure cannot be staged
 * reliably on a local filesystem, so the failure branch goes through the injected
 * [delete] seam — same pattern as `removeMovedSource` and `clearDirectoryContents`.
 */
class TempFileCleanupTest {

    private lateinit var tempDir: File

    @Before fun setUp() {
        tempDir = Files.createTempDirectory("temp-cleanup-test").toFile()
    }

    @After fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test fun `deletes an existing temp file and reports success`() {
        val file = File(tempDir, "plain.zip").apply { writeText("x") }
        assertTrue(deleteTempOrLog("Test", file, "plaintext backup"))
        assertFalse(file.exists())
    }

    @Test fun `a missing temp file is already clean`() {
        val file = File(tempDir, "gone.zip")
        assertTrue(deleteTempOrLog("Test", file, "plaintext backup"))
    }

    @Test fun `a failed delete reports false and leaves the file in place`() {
        val file = File(tempDir, "stuck.zip").apply { writeText("x") }
        assertFalse(deleteTempOrLog("Test", file, "plaintext backup") { false })
        assertTrue(file.exists())
    }

    @Test fun `retries once and succeeds on the second attempt`() {
        val file = File(tempDir, "flaky.zip").apply { writeText("x") }
        var attempts = 0
        val ok = deleteTempOrLog("Test", file, "plaintext backup") {
            attempts++
            if (attempts < 2) false else it.delete()
        }
        assertTrue(ok)
        assertEquals(2, attempts)
        assertFalse(file.exists())
    }
}
