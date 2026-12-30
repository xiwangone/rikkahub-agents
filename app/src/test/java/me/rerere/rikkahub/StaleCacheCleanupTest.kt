package me.rerere.rikkahub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * 超龄缓存清理的软链语义：已知临时子目录本身是软链时跳过，
 * 不列链接目标、不删目标内的超龄条目；真实子目录照常清。
 */
class StaleCacheCleanupTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `stale cleanup skips cache subdir that is a symlink`() {
        val cacheDir = tempFolder.newFolder("cache")
        val outside = tempFolder.newFolder("outside")
        val kept = File(outside, "old.bin").apply {
            writeText("keep")
            setLastModified(1_000L)
        }
        val link = File(cacheDir, "workspace_share")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        val realSubdir = File(cacheDir, "bug_reports").apply { mkdirs() }
        val stale = File(realSubdir, "old.bin").apply {
            writeText("stale")
            setLastModified(1_000L)
        }

        cleanupStaleCacheArtifacts(cacheDir, maxAgeMs = 1_000L, nowMs = 1_000_000L)

        assertTrue(kept.exists())
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertFalse(stale.exists())
    }
}
