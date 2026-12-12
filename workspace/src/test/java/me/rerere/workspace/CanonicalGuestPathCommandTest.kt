package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 回归：写路径解析不能依赖 `realpath -m`/`readlink -m`（busybox 不支持）。
 * 用本机 /bin/sh 实跑 [canonicalGuestPathCommand]，覆盖父目录存在/不存在/祖先是软链。
 */
class CanonicalGuestPathCommandTest {

    private fun run(path: String): String {
        val process = ProcessBuilder("/bin/sh", "-c", canonicalGuestPathCommand(path))
            .redirectErrorStream(false)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor())
        return parseCanonicalGuestPath(out)
    }

    @Test
    fun `resolves existing parent, missing parents and symlinked ancestor`() {
        assumeTrue(File("/bin/sh").canExecute())
        val tmp = Files.createTempDirectory("rkh-canon").toFile().canonicalFile
        try {
            val real = File(tmp, "real/ws").apply { mkdirs() }
            val link = File(tmp, "wslink")
            Files.createSymbolicLink(link.toPath(), real.toPath())

            // 不用 -m 相关命令
            assertFalse(canonicalGuestPathCommand("/x").contains(" -m "))
            // 父目录存在
            assertEquals("${real.path}/new.txt", run("${real.path}/new.txt"))
            // 父目录不存在（多级）
            assertEquals("${real.path}/a/b/c.txt", run("${real.path}/a/b/c.txt"))
            // 祖先是软链
            assertEquals("${real.path}/a/b.txt", run("${link.path}/a/b.txt"))
            assertEquals(real.path, run(link.path))
            // 特殊字符不被 shell 解释
            assertEquals("${real.path}/-m dir/x'q \$(id)", run("${link.path}/-m dir/x'q \$(id)"))
            assertEquals("/", run("/"))
        } finally {
            tmp.deleteRecursively()
        }
    }
}
