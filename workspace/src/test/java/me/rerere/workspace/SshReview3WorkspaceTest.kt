package me.rerere.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import me.rerere.workspace.ssh.CountingOutputStream
import me.rerere.workspace.ssh.TunnelInputStream
import me.rerere.workspace.ssh.buildRelocateCommand
import me.rerere.workspace.ssh.buildWindowsEnvJsonContent
import me.rerere.workspace.ssh.relocateGuardError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SshReview3WorkspaceTest {

    @Test
    fun `relocate guard rejects ancestor targets both ways`() {
        assertNotNull(relocateGuardError("/ws/a/b", "/ws/a", "/ws"))
        assertNotNull(relocateGuardError("/ws/a", "/ws/a/b", "/ws"))
        assertNotNull(relocateGuardError("/ws/a", "/ws/a", "/ws"))
        assertNotNull(relocateGuardError("/ws/a", "/ws", "/ws"))
        assertNull(relocateGuardError("/ws/a", "/ws/b", "/ws"))
        assertNull(relocateGuardError("/ws/ab", "/ws/a", "/ws"))
    }

    private fun runShell(command: String): Pair<Int, String> {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        return process.waitFor() to output
    }

    @Test
    fun `relocate script moves and overwrites via staging`() {
        val dir = Files.createTempDirectory("relocate").toFile()
        try {
            val src = File(dir, "src.txt").apply { writeText("new") }
            val dst = File(dir, "dst.txt").apply { writeText("old") }
            val (exit, output) = runShell(
                buildRelocateCommand(src.absolutePath, dst.absolutePath, overwrite = true, copy = false, sourceDisplay = "src", targetDisplay = "dst"),
            )
            assertEquals(output, 0, exit)
            assertEquals("new", dst.readText())
            assertFalse(src.exists())
            assertEquals(
                listOf("dst.txt"),
                dir.listFiles().orEmpty().map { it.name }.sorted(),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `relocate script refuses overwrite and keeps both files`() {
        val dir = Files.createTempDirectory("relocate").toFile()
        try {
            val src = File(dir, "src.txt").apply { writeText("new") }
            val dst = File(dir, "dst.txt").apply { writeText("old") }
            val (exit, output) = runShell(
                buildRelocateCommand(src.absolutePath, dst.absolutePath, overwrite = false, copy = true, sourceDisplay = "src", targetDisplay = "dst"),
            )
            assertTrue(output, exit != 0)
            assertEquals("new", src.readText())
            assertEquals("old", dst.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tunnel input stream applies backpressure and close wakes readers`() {
        val stream = TunnelInputStream(readTimeoutMillis = 5_000, maxQueuedBytes = 1024)
        stream.sink.write(ByteArray(1024) { 1 })
        val writer = Thread { stream.sink.write(ByteArray(1024) { 2 }) }
        writer.isDaemon = true
        writer.start()
        Thread.sleep(200)
        assertTrue("writer must block while the queue is full", writer.isAlive)
        val first = ByteArray(1024)
        assertEquals(1024, stream.read(first))
        writer.join(2_000)
        assertFalse(writer.isAlive)
        val second = ByteArray(1024)
        assertEquals(1024, stream.read(second))
        assertEquals(2, second[0].toInt())
        stream.close()
        assertEquals(-1, stream.read(ByteArray(8)))
    }

    @Test
    fun `windows env json escapes values`() {
        val json = buildWindowsEnvJsonContent(mapOf("TOKEN" to "a\"b\\c", "PLAIN" to "x"))
        assertTrue(json.contains("\"TOKEN\":\"a\\\"b\\\\c\""))
        assertTrue(json.contains("\"PLAIN\":\"x\""))
    }

    @Test
    fun `counting output stream enforces cap`() {
        val sink = ByteArrayOutputStream()
        val counting = CountingOutputStream(sink, 4)
        counting.write("1234".toByteArray())
        assertEquals(4L, counting.total)
        try {
            counting.write(53)
            fail("cap must throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val uncapped = CountingOutputStream(ByteArrayOutputStream(), 0)
        uncapped.write(ByteArray(10_000))
        assertEquals(10_000L, uncapped.total)
    }
}
