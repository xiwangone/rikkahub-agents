package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test

class FileManagerTrashSecurityTest {
    @Test
    fun `symlink trash directory is rejected without purging its target or moving source`() {
        val root = kotlin.io.path.createTempDirectory("rikka-trash-symlink-").toFile()
        try {
            val parent = File(root, "parent").apply { mkdirs() }
            val external = File(root, "external-trash").apply { mkdirs() }
            val old = File(external, "old.1-1").apply { writeText("preserve") }
            val source = File(parent, "important.txt").apply { writeText("keep") }
            val trash = File(parent, TRASH_DIR_NAME)
            try {
                Files.createSymbolicLink(trash.toPath(), external.toPath())
            } catch (e: UnsupportedOperationException) {
                assumeNoException(e)
            } catch (e: IOException) {
                assumeNoException(e)
            }

            try {
                moveToTrash(source, nowMs = Long.MAX_VALUE)
                throw AssertionError("expected symlink trash path to be rejected")
            } catch (_: IOException) {
                // Expected: no external trash target is followed.
            }
            assertTrue(source.exists())
            assertTrue(old.exists())
            assertTrue(Files.isSymbolicLink(trash.toPath()))
        } finally {
            root.deleteRecursively()
        }
    }
}
