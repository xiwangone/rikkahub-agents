package me.rerere.workspace

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 本地后端写文件命令的 shell 级验证：临时文件先以 0600 独占创建再写入，
 * 写失败由 EXIT trap 清理，不留部分内容。仅在 POSIX 主机上真跑 sh。
 */
class LocalWorkspaceWriteCommandTest {

    private fun runCommand(command: String, stdin: ByteArray): Pair<Int, String> {
        val process = ProcessBuilder("/bin/sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        process.outputStream.use { it.write(stdin) }
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        return process.waitFor() to output
    }

    private fun permissions(file: File): Set<PosixFilePermission> =
        Files.getPosixFilePermissions(file.toPath())

    @Test
    fun `mode write lands with requested permissions and no temp left`() {
        assumeTrue(System.getProperty("os.name").lowercase().contains("linux"))
        val dir = Files.createTempDirectory("local-write-test").toFile()
        try {
            val target = File(dir, "cred.pem")
            val tmp = File(dir, "cred.pem.tmp-test")
            val (exit, output) = runCommand(
                localWriteFileCommand(target.absolutePath, target.absolutePath, tmp.absolutePath, true, "600"),
                "fixture-secret".toByteArray(),
            )
            assertEquals(output, 0, exit)
            assertEquals("fixture-secret", target.readText())
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                permissions(target),
            )
            assertFalse(tmp.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `write failure cleans the temp file instead of leaving partial content`() {
        assumeTrue(System.getProperty("os.name").lowercase().contains("linux"))
        val dir = Files.createTempDirectory("local-write-test").toFile()
        try {
            val target = File(dir, "cred.pem")
            val tmp = File(dir, "cred.pem.tmp-test")
            // 用不存在的 mode 触发 chmod 失败：内容已写入临时文件，
            // trap 必须把它清掉，目标文件也不应出现。
            val (exit, _) = runCommand(
                localWriteFileCommand(target.absolutePath, target.absolutePath, tmp.absolutePath, true, "999"),
                "fixture-secret".toByteArray(),
            )
            assertTrue(exit != 0)
            assertFalse(tmp.exists())
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `pre-existing temp symlink is not followed`() {
        assumeTrue(System.getProperty("os.name").lowercase().contains("linux"))
        val dir = Files.createTempDirectory("local-write-test").toFile()
        try {
            val victim = File(dir, "victim.txt").apply { writeText("original") }
            val target = File(dir, "cred.pem")
            val tmp = File(dir, "cred.pem.tmp-test")
            Files.createSymbolicLink(tmp.toPath(), victim.toPath())
            val (exit, _) = runCommand(
                localWriteFileCommand(target.absolutePath, target.absolutePath, tmp.absolutePath, true, "600"),
                "fixture-secret".toByteArray(),
            )
            assertTrue(exit != 0)
            assertEquals("original", victim.readText())
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
