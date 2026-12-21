package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

class BackupProgressCancellableTest {

    @Test
    fun `copyToCancellable reports monotonic progress and fraction`() = runBlocking {
        val payload = ByteArray(600 * 1024) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val updates = mutableListOf<BackupProgress>()

        val copied = ByteArrayInputStream(payload).copyToCancellable(
            out = out,
            stage = BackupProgressStage.UPLOADING,
            totalBytes = payload.size.toLong(),
            onProgress = { updates.add(it) },
        )

        assertEquals(payload.size.toLong(), copied)
        assertTrue(updates.size >= 3)
        assertEquals(0L, updates.first().bytesTransferred)
        assertEquals(payload.size.toLong(), updates.last().bytesTransferred)
        assertEquals(1f, updates.last().fraction ?: 0f, 0.0001f)
    }

    @Test
    fun `copyToCancellable stops promptly when coroutine is cancelled`() = runBlocking {
        var cancelled = false
        val job = launch {
            val endless = object : InputStream() {
                var reads = 0
                override fun read(): Int = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reads++
                    if (reads >= 2) this@launch.cancel()
                    return len
                }
            }
            try {
                endless.copyToCancellable(
                    out = ByteArrayOutputStream(),
                    stage = BackupProgressStage.PACKAGING,
                    bufferSize = 1024,
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        job.join()
        assertTrue(cancelled)
    }
}
