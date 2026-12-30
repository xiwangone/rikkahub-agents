package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkspaceFileSystemImportBytesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fileSystem(maxImportBytes: Long) =
        WorkspaceFileSystem(WorkspaceConfig(maxImportBytes = maxImportBytes))

    @Test
    fun `importBytes rejects a stream larger than the import cap`() {
        val root = tempFolder.newFolder("workspace")
        val fs = fileSystem(maxImportBytes = 10)
        val oversized = ByteArrayInputStream(ByteArray(11) { 'a'.code.toByte() })

        assertThrows(IllegalArgumentException::class.java) {
            fs.importBytes(root, "upload.bin", oversized)
        }
    }

    @Test
    fun `importBytes deletes the partial file after rejecting an oversized stream`() {
        val root = tempFolder.newFolder("workspace")
        val fs = fileSystem(maxImportBytes = 10)
        val oversized = ByteArrayInputStream(ByteArray(11) { 'a'.code.toByte() })

        assertThrows(IllegalArgumentException::class.java) {
            fs.importBytes(root, "upload.bin", oversized)
        }

        assertFalse(File(root, "upload.bin").exists())
    }

    @Test
    fun `importBytes accepts a stream within the import cap`() {
        val root = tempFolder.newFolder("workspace")
        val fs = fileSystem(maxImportBytes = 10)
        val withinCap = ByteArrayInputStream(ByteArray(10) { 'a'.code.toByte() })

        val entry = fs.importBytes(root, "upload.bin", withinCap)

        assertEquals(10L, entry.sizeBytes)
    }

    @Test
    fun `importBytes cap is independent of the write cap`() {
        val root = tempFolder.newFolder("workspace")
        val fs = WorkspaceFileSystem(WorkspaceConfig(maxWriteBytes = 10, maxImportBytes = 100))
        val largerThanWriteCap = ByteArrayInputStream(ByteArray(11) { 'a'.code.toByte() })

        val entry = fs.importBytes(root, "upload.bin", largerThanWriteCap)

        assertEquals(11L, entry.sizeBytes)
    }
    @Test
    fun `writeText writes atomically and preserves file integrity`() {
        val root = tempFolder.newFolder("workspace-atomic")
        val fs = WorkspaceFileSystem(WorkspaceConfig(maxWriteBytes = 100))
        val initial = fs.writeText(root, "test.txt", "initial-content")
        assertEquals(15L, initial.sizeBytes)
        assertEquals("initial-content", File(root, "test.txt").readText())

        val updated = fs.writeText(root, "test.txt", "updated-atomic-content", overwrite = true)
        assertEquals(22L, updated.sizeBytes)
        assertEquals("updated-atomic-content", File(root, "test.txt").readText())
    }

    @Test
    fun `concurrent imports choose distinct conflict names across filesystem instances`() {
        val root = tempFolder.newFolder("workspace-concurrent-import")
        val count = 8
        val ready = CountDownLatch(count)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(count)
        try {
            val jobs = (0 until count).map { index ->
                executor.submit<String> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    val fs = fileSystem(maxImportBytes = 100)
                    fs.importBytes(root, "same.txt", ByteArrayInputStream("payload-$index".toByteArray()))
                        .path
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val paths = jobs.map { it.get(10, TimeUnit.SECONDS) }

            assertEquals(count, paths.toSet().size)
            assertEquals(count, File(root, ".").listFiles()?.count { it.isFile } ?: 0)
            assertTrue(paths.all { File(root, it).readText().startsWith("payload-") })
            assertTrue(File(root, ".").listFiles().orEmpty().none { it.name.contains("import-tmp-") })
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `unreadable directory listing reports an access failure instead of empty`() {
        val root = tempFolder.newFolder("workspace-unreadable")
        val blocked = File(root, "blocked").apply {
            mkdirs()
            File(this, "secret.txt").writeText("content")
            setReadable(false, false)
            setExecutable(false, false)
        }
        assumeFalse("Filesystem permissions are ineffective for this test user", blocked.canRead())
        try {
            val error = assertThrows(IllegalStateException::class.java) {
                fileSystem(maxImportBytes = 100).list(root, "blocked")
            }
            assertTrue(error.message.orEmpty().contains("Cannot list directory"))
        } finally {
            blocked.setReadable(true, false)
            blocked.setExecutable(true, false)
        }
    }
}
