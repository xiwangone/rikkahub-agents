package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RestoreDirectorySyncCoalescingTest {

    @Test
    fun `syncDirectories deduplicates repeated parent directories`() {
        val root = Files.createTempDirectory("dirsync-").toFile()
        try {
            val a = File(root, "a").apply { mkdirs() }
            val b = File(root, "b").apply { mkdirs() }
            val synced = mutableListOf<String>()
            syncDirectories(listOf(a, a, File(root, "a/."), b, b)) { dir ->
                synced.add(dir.canonicalPath)
            }
            assertEquals(listOf(a.canonicalPath, b.canonicalPath), synced)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `RestoreFileTransaction coalesces fsync per parent directory across many files`() {
        val root = Files.createTempDirectory("tx-coalesce-").toFile()
        try {
            val tx = File(root, "tx")
            val stageDir = File(root, "stage").apply { mkdirs() }
            val targetDir = File(root, "attachments").apply { mkdirs() }
            val targets = (1..20).map { i ->
                File(targetDir, "f$i.bin").apply { writeText("old-$i") }
            }
            val staged = (1..20).map { i ->
                File(stageDir, "f$i.bin").apply { writeText("new-$i") }
            }
            val syncCounts = mutableMapOf<String, Int>()
            RestoreFileTransaction.install(
                transaction = tx,
                targets = targets,
                stagedToTargets = staged.zip(targets),
                identifyTarget = { it.name },
                resolveTarget = { File(targetDir, it) },
                validateInstalledState = {},
                syncDir = { dir ->
                    val key = dir.canonicalPath
                    syncCounts[key] = (syncCounts[key] ?: 0) + 1
                },
            )
            // Target directory synced once after originals move + once after staged install (2 total, not 40)
            assertEquals(2, syncCounts[targetDir.canonicalPath])
            // Originals directory synced once (not 20 times)
            assertEquals(1, syncCounts[File(tx, "originals").canonicalPath])
            assertTrue(targets.all { it.readText().startsWith("new-") })
        } finally {
            root.deleteRecursively()
        }
    }
}
