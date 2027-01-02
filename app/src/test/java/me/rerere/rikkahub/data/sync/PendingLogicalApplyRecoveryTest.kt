package me.rerere.rikkahub.data.sync

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingLogicalApplyRecoveryTest {
    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("pending-logical-recovery").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun atomicMoveUnsupported(from: File, to: File) {
        throw AtomicMoveNotSupportedException(from.path, to.path, "forced by regression test")
    }

    @Test
    fun `non atomic staged replacement preserves old payload until new payload is installed`() {
        withTempDir { dir ->
            val source = File(dir, "payload-next.enc").apply { writeText("new") }
            val target = File(dir, "payload.enc").apply { writeText("old") }
            PendingLogicalApply.replaceStagedLogicalPayload(source, target, ::atomicMoveUnsupported)
            assertEquals("new", target.readText())
            assertFalse(source.exists())
            assertFalse(dir.listFiles().orEmpty().any { it.name.startsWith("payload-backup-") })
        }
    }

    @Test
    fun `failed non atomic install rolls the previous payload back`() {
        withTempDir { dir ->
            val source = File(dir, "payload-next.enc").apply { writeText("new") }
            val target = File(dir, "payload.enc").apply { writeText("old") }
            var renameCalls = 0
            var failed = false
            try {
                PendingLogicalApply.replaceStagedLogicalPayload(
                    source = source,
                    target = target,
                    atomicMove = ::atomicMoveUnsupported,
                    rename = { from, to ->
                        renameCalls += 1
                        when (renameCalls) {
                            2 -> false
                            else -> from.renameTo(to)
                        }
                    },
                )
            } catch (_: java.io.IOException) {
                failed = true
            }
            assertTrue(failed)
            assertEquals("old", target.readText())
            assertEquals("new", source.readText())
        }
    }

    @Test
    fun `tombstone failure quarantines applied payload instead of replaying it`() {
        withTempDir { dir ->
            val payload = File(dir, "payload.enc").apply { writeText("already applied") }
            val outcome = PendingLogicalApply.finishAppliedPayload(
                dir = dir,
                file = payload,
                identity = "id-1",
                tombstoneWriter = { _, _ -> false },
                deleteFile = { false },
                renameFile = { from, to -> from.renameTo(to) },
            )
            assertEquals(PendingLogicalApply.Outcome.APPLIED_CLEANUP_PENDING, outcome)
            assertFalse(payload.exists())
            assertTrue(dir.listFiles().orEmpty().any { it.name.startsWith("applied-payload-") })
        }
    }

    @Test
    fun `unmarkable and unremovable applied payload reports replay risk as failed`() {
        withTempDir { dir ->
            val payload = File(dir, "payload.enc").apply { writeText("already applied") }
            val outcome = PendingLogicalApply.finishAppliedPayload(
                dir = dir,
                file = payload,
                identity = "id-2",
                tombstoneWriter = { _, _ -> false },
                deleteFile = { false },
                renameFile = { _, _ -> false },
            )
            assertEquals(PendingLogicalApply.Outcome.FAILED, outcome)
            assertTrue(payload.exists())
        }
    }
}
