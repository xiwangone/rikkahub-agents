package me.rerere.rikkahub.ui.pages.extensions.workspace

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class WorkspaceImportBatchTest {

    private fun source(name: String): WorkspaceImportSource =
        WorkspaceImportSource(name) { ByteArrayInputStream(name.toByteArray()) }

    @Test
    fun `one failure does not stop the rest and reasons are kept`() = runTest {
        val written = mutableListOf<String>()
        val outcome = runWorkspaceImportBatch(
            sources = listOf(source("a.txt"), source("b.txt"), source("c.txt")),
            openFailedReason = "cannot open",
            onProgress = {},
        ) { name, stream ->
            stream.readBytes()
            if (name == "b.txt") throw IOException("disk full")
            written += name
        }
        assertEquals(listOf("a.txt", "c.txt"), written)
        assertEquals(2, outcome.imported)
        assertEquals(listOf(WorkspaceImportFailure("b.txt", "disk full")), outcome.failures)
        assertFalse(outcome.cancelled)
    }

    @Test
    fun `unopenable source is recorded and later files still import`() = runTest {
        val outcome = runWorkspaceImportBatch(
            sources = listOf(
                WorkspaceImportSource("gone.txt") { null },
                source("ok.txt"),
            ),
            openFailedReason = "cannot open",
            onProgress = {},
        ) { _, stream -> stream.readBytes() }
        assertEquals(1, outcome.imported)
        assertEquals(listOf(WorkspaceImportFailure("gone.txt", "cannot open")), outcome.failures)
    }

    @Test
    fun `cancellation keeps already imported files and reports cancelled`() = runTest {
        val outcome = runWorkspaceImportBatch(
            sources = listOf(source("a.txt"), source("b.txt"), source("c.txt")),
            openFailedReason = "cannot open",
            onProgress = {},
        ) { name, stream ->
            stream.readBytes()
            if (name == "b.txt") throw CancellationException("cancelled by user")
        }
        assertEquals(1, outcome.imported)
        assertTrue(outcome.cancelled)
        assertTrue(outcome.failures.isEmpty())
    }

    @Test
    fun `progress reports current file and processed count`() = runTest {
        val progress = mutableListOf<WorkspaceImportProgress>()
        runWorkspaceImportBatch(
            sources = listOf(source("a.txt"), source("b.txt")),
            openFailedReason = "cannot open",
            onProgress = { progress += it },
        ) { _, stream -> stream.readBytes() }
        assertEquals(
            listOf(
                WorkspaceImportProgress(0, 2, "a.txt"),
                WorkspaceImportProgress(1, 2, "a.txt"),
                WorkspaceImportProgress(1, 2, "b.txt"),
                WorkspaceImportProgress(2, 2, "b.txt"),
            ),
            progress,
        )
    }

    @Test
    fun `blank exception message falls back to exception type`() = runTest {
        val outcome = runWorkspaceImportBatch(
            sources = listOf(source("a.txt")),
            openFailedReason = "cannot open",
            onProgress = {},
        ) { _, _ -> throw IOException() }
        assertEquals(listOf(WorkspaceImportFailure("a.txt", "IOException")), outcome.failures)
    }
}
