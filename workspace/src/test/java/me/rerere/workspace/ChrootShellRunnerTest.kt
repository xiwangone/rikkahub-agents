package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChrootShellRunnerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun newRunner(scriptDir: File = tmp.root): ChrootShellRunner =
        ChrootShellRunner(
            scriptFile = File(scriptDir, "chroot-run.sh"),
            probeFile = File(scriptDir, "chroot-probe.sh"),
        )

    private fun newContext(linuxDir: File): WorkspaceShellContext =
        WorkspaceShellContext(
            root = "test",
            command = "echo hi",
            cwd = linuxDir.absolutePath,
            filesDir = linuxDir,
            linuxDir = linuxDir,
            tempDir = linuxDir,
            workingDir = linuxDir,
            timeoutMillis = 1_000,
        )

    @Test
    fun `suCommand embeds script rootfs and inner command`() {
        val base = "/data/user/0/excp.rikkahub.agents/files"
        val script = File("$base/chroot-run.sh")
        val linux = File("$base/workspaces/abc123/linux")
        val runner = ChrootShellRunner(script, File("$base/chroot-probe.sh"))
        // 期望值用 absolutePath 现算，别硬编码正斜杠：Win/Unix 下一致（用例如按路径字面比会在 Windows 上假失败）
        assertEquals(
            "sh ${script.absolutePath} ${linux.absolutePath} exec /bin/sh /.chroot-exec-abc",
            runner.suCommand(linux, "exec /bin/sh /.chroot-exec-abc"),
        )
    }

    @Test
    fun `constructor rejects unsafe script paths`() {
        assertThrows(IllegalArgumentException::class.java) {
            ChrootShellRunner(File("/data/data/app dir/chroot-run.sh"), File("/data/data/app/chroot-probe.sh"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ChrootShellRunner(File("/data/data/app/chroot-run.sh"), File("/data/data/app/x;y/chroot-probe.sh"))
        }
    }

    @Test
    fun `suCommand rejects unsafe linuxDir`() {
        val runner = newRunner()
        assertThrows(IllegalArgumentException::class.java) {
            runner.suCommand(File("/data/data/app/workspaces/a b/linux"), "exec echo")
        }
    }

    @Test
    fun `writeCommandFile writes unique files under linuxDir`() {
        val runner = newRunner()
        val linux = tmp.newFolder("linux")
        val ctx = newContext(linux)

        val f1 = runner.writeCommandFile(ctx)
        val f2 = runner.writeCommandFile(ctx.copy(command = "echo two"))

        assertTrue(f1.parentFile == linux && f1.name.startsWith(".chroot-exec-"))
        // 文件内容 = （可选）cd + env 导出 + 命令；末尾必须是命令本体
        assertTrue(f1.readText().endsWith("echo hi"))
        assertTrue(f2.readText().endsWith("echo two"))
        assertTrue(f1 != f2)
        f1.delete()
        f2.delete()
    }

    /**
     * 回归：exec 侧必须用**实际写入的文件名**（带 UUID），不能用固定常量。
     * 写/读不一致时 chroot 内找不到命令文件，每条命令都以 cannot open 失败后回退 proot。
     */
    @Test
    fun `execCommandFor uses the file actually written`() {
        val runner = newRunner()
        val linux = tmp.newFolder("linux-exec")
        val written = runner.writeCommandFile(newContext(linux))

        val inner = runner.execCommandFor(written)

        // exec = chroot-run.sh 的子命令名（漏掉会被当成未知子命令 exit 2）；setsid 让命令自成进程组
        assertEquals("exec setsid /bin/sh /${written.name}", inner)
        assertTrue(inner.endsWith("/${written.name}"))
        assertTrue(!inner.endsWith("/${ChrootShellRunner.COMMAND_FILE}"))
        written.delete()
    }

    @Test
    fun `probe result supported when no failures`() {
        val result = ChrootProbeResult(pass = 6, fail = 0, warn = 1, raw = "summary: pass=6 fail=0 warn=1")
        assertTrue(result.supported)
        assertTrue(!ChrootProbeResult(pass = 5, fail = 1, warn = 0, raw = "").supported)
    }

    /**
     * env 值原样进命令文件（POSIX 单引号转义），不做脱敏替换：
     * 命令文件是 chroot 内执行的脚本，值被改写会让命令拿到错误的值。
     */
    @Test
    fun `writeCommandFile prepends exported env when env is non-empty`() {
        val runner = newRunner()
        val linux = tmp.newFolder("linux-env")
        val ctx = newContext(linux).copy(
            command = "echo \$API_KEY",
            cwd = "",
            env = mapOf("API_KEY" to "sec'ret"),
        )
        val file = runner.writeCommandFile(ctx)
        assertEquals("export API_KEY='sec'\\''ret'\necho \$API_KEY", file.readText())
        file.delete()
    }

    @Test
    fun `chrootWorkdirFor maps cwd to workspace dir`() {
        val runner = newRunner()
        assertEquals("/workspace/sub/dir", runner.chrootWorkdirFor("/sub/dir/"))
        assertEquals("/workspace", runner.chrootWorkdirFor(""))
        assertEquals("/workspace", runner.chrootWorkdirFor("/"))
        assertEquals("/workspace/subdir", runner.chrootWorkdirFor("subdir"))
    }

    /**
     * C3 regression: `start()` did not pass `context.workspaceMounts`, so
     * background tasks lost the shared-storage mounts the foreground path had
     * (CHROOT_MOUNTS was removed from the child environment). The builder
     * `start()` itself uses is asserted here — `su` does not exist on the
     * test host, so the process is built but never started.
     */
    @Test
    fun `start wires workspace mounts into the chroot process environment`() {
        val runner = newRunner()
        val linux = tmp.newFolder("linux-start-mounts")
        val ctx =
            newContext(linux).copy(
                workspaceMounts =
                    listOf(
                        WorkspaceBindMount(source = File("/sdcard/shared"), target = "/shared"),
                        WorkspaceBindMount(source = File("/sdcard/docs"), target = "/docs/"),
                    ),
            )
        val (builder, cmdFile) = runner.startProcessBuilder(ctx)
        try {
            assertEquals(
                "/sdcard/shared|/shared\n/sdcard/docs|/docs",
                builder.environment()["CHROOT_MOUNTS"],
            )
        } finally {
            cmdFile.delete()
        }
    }

    @Test
    fun `start without mounts leaves CHROOT_MOUNTS unset`() {
        val runner = newRunner()
        val linux = tmp.newFolder("linux-start-no-mounts")
        val (builder, cmdFile) = runner.startProcessBuilder(newContext(linux))
        try {
            assertNull(builder.environment()["CHROOT_MOUNTS"])
        } finally {
            cmdFile.delete()
        }
    }
}
