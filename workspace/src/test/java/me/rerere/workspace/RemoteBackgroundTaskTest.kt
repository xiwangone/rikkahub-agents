package me.rerere.workspace

import me.rerere.workspace.ssh.REMOTE_BG_LOG_TAIL_BYTES
import me.rerere.workspace.ssh.RemoteBackgroundTask
import me.rerere.workspace.ssh.buildEvictCleanupCommand
import me.rerere.workspace.ssh.buildKillCommand
import me.rerere.workspace.ssh.buildLaunchCommand
import me.rerere.workspace.ssh.buildStatusCommand
import me.rerere.workspace.ssh.evictOldestExited
import me.rerere.workspace.ssh.parseKillOutput
import me.rerere.workspace.ssh.parseLaunchedPid
import me.rerere.workspace.ssh.parseStatusOutput
import me.rerere.workspace.ssh.remoteBgTaskDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission

/**
 * 远程后台任务纯逻辑回归（不连接远端）：
 * - 启动命令形态：建目录、setsid/nohup 回退、pidfile 等待、单引号转义；
 * - 启动 pid 解析（正常 / 空输出 / 噪声行）；
 * - 状态查询拼装与解析（运行中 / 已退出带退出码 / 段外欢迎信息忽略 / 多任务分段 / 缺段）；
 * - 杀进程命令形态与输出解析；
 * - 记录淘汰（只淘汰已退出的最旧记录，运行中的永不淘汰）。
 * SSH 实连、断线重连、App 重启后认领不在本测试覆盖范围。
 */
class RemoteBackgroundTaskTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun task(id: String, pid: Int, startedAt: Long) = RemoteBackgroundTask(
        id = id,
        workspaceId = "ws1",
        command = "sleep 60",
        cwd = "",
        pid = pid,
        logPath = "/remote/ws/.rikkahub-bg/$id/log",
        pidPath = "/remote/ws/.rikkahub-bg/$id/pid",
        exitPath = "/remote/ws/.rikkahub-bg/$id/exit",
        startedAtMillis = startedAt,
    )

    @Test
    fun `task dir is a hidden subdir of the workspace dir`() {
        assertEquals(
            "/remote/ws/.rikkahub-bg/rbg_ab12cd34",
            remoteBgTaskDir("/remote/ws", "rbg_ab12cd34"),
        )
    }

    @Test
    fun `launch command creates dir detaches and waits for pidfile`() {
        val cmd = buildLaunchCommand(
            taskDir = "/remote/ws/.rikkahub-bg/rbg_1",
            pidPath = "/remote/ws/.rikkahub-bg/rbg_1/pid",
            exitPath = "/remote/ws/.rikkahub-bg/rbg_1/exit",
            logPath = "/remote/ws/.rikkahub-bg/rbg_1/log",
            command = "python3 server.py",
        )
        assertTrue(cmd.contains("mkdir -p -- '/remote/ws/.rikkahub-bg/rbg_1'"))
        assertTrue(cmd.contains("command -v setsid"))
        assertTrue(cmd.contains("setsid nohup"))
        // 内层脚本整体又包了一层单引号，里面的路径引号被转义成 '"'"'，
        // 故只断言语义片段，不按字面单引号匹配。
        assertTrue(cmd.contains("echo \$\$ > "))
        assertTrue(cmd.contains("/remote/ws/.rikkahub-bg/rbg_1/pid"))
        assertTrue(cmd.contains("python3 server.py"))
        assertTrue(cmd.contains("echo \$? > "))
        assertTrue(cmd.contains("/remote/ws/.rikkahub-bg/rbg_1/exit"))
        // 日志经 awk 过滤管道追加写（不是内层 sh 的直接重定向），脱离的作业本身
        // 也追加进同一份日志（>> log），不占 SSH 通道的 stdout/stderr，否则启动
        // exec 会等后台任务结束才返回。内层脚本整体又包了一层单引号，里面的路径
        // 引号被转义成 '"'"'，故只断言语义片段，不按字面单引号匹配。
        assertTrue(cmd.contains("} 2>&1 | awk "))
        assertTrue(cmd.contains("function repl"))
        assertTrue(cmd.contains("function trim"))
        assertTrue(cmd.contains("fflush()"))
        // 用户命令包一层子 shell（exit N 只退出子 shell）、前后换行衔接（& 结尾不拼 &;）。
        assertTrue(cmd.contains("{ (\n"))
        // 过滤器阈值与 App 侧同口径（主值 4、字段 8），mawk 时加 -W interactive。
        assertTrue(cmd.contains("-v MIN=4 -v FMIN=8"))
        assertTrue(cmd.contains("*mawk*) set -- -W interactive"))
        assertTrue(cmd.contains(">> '/remote/ws/.rikkahub-bg/rbg_1/log'"))
        assertTrue(cmd.contains(">> '/remote/ws/.rikkahub-bg/rbg_1/log' 2>&1 </dev/null &"))
        assertTrue(cmd.contains("[ -s '/remote/ws/.rikkahub-bg/rbg_1/pid' ]"))
        assertTrue(cmd.endsWith("cat '/remote/ws/.rikkahub-bg/rbg_1/pid'"))
    }

    @Test
    fun `launch command pre-checks awk and pre-creates the log 0600`() {
        val cmd = buildLaunchCommand(
            taskDir = "/remote/ws/.rikkahub-bg/rbg_1",
            pidPath = "/remote/ws/.rikkahub-bg/rbg_1/pid",
            exitPath = "/remote/ws/.rikkahub-bg/rbg_1/exit",
            logPath = "/remote/ws/.rikkahub-bg/rbg_1/log",
            command = "python3 server.py",
        )
        // awk 不存在 / 过滤器跑不起来时 fail fast，启动 stdout 留机器可读标记。
        assertTrue(cmd.contains("command -v awk >/dev/null 2>&1"))
        assertTrue(cmd.contains("BG_LAUNCH=AWK_MISSING"))
        assertTrue(cmd.contains("BG_LAUNCH=AWK_FILTER_FAILED"))
        // 冒烟测试跑的就是同一条过滤器调用（mawk 选项由内层 set -- 控制，外层 "$@" 为空）。
        assertTrue(cmd.contains("printf '' | awk \"\$@\""))
        assertTrue(cmd.contains("-v MIN=4 -v FMIN=8"))
        // 预检在 mkdir 之前：awk 缺失时连任务目录都不建。
        assertTrue(cmd.indexOf("command -v awk") < cmd.indexOf("mkdir -p --"))
        // 日志预建 0600 只出现在建文件那一步；启动命令里绝不裸写 umask 077
        //（会改掉用户命令自己创建文件的权限）。
        assertTrue(cmd.contains("(umask 077; : > '/remote/ws/.rikkahub-bg/rbg_1/log')"))
        assertEquals(1, cmd.split("umask 077").size - 1)
        // 过滤器读 RIKKA_SECRET_KEYS 名单（名=引用）、按 env 取值字面替换，占位符用引用名。
        assertTrue(cmd.contains("RIKKA_SECRET_KEYS"))
        assertTrue(cmd.contains("ENVIRON"))
        assertTrue(cmd.contains("[masked:"))
        assertTrue(cmd.contains("index(s, v)"))
        assertTrue(cmd.contains("fflush()"))
    }

    @Test
    fun `evict cleanup command removes the task dirs`() {
        assertEquals(
            "rm -rf -- '/a/.rikkahub-bg/rbg_1' '/a/.rikkahub-bg/rbg_2'",
            buildEvictCleanupCommand(listOf("/a/.rikkahub-bg/rbg_1", "/a/.rikkahub-bg/rbg_2")),
        )
        assertEquals("true", buildEvictCleanupCommand(emptyList()))
    }

    @Test
    fun `evict cleanup only touches paths under the background dir`() {
        val cmd = buildEvictCleanupCommand(
            listOf(
                "/remote/ws/.rikkahub-bg/rbg_1",
                "/remote/ws/.rikkahub-bg/rbg_1",
                "/remote/ws/.rikkahub-bg/rbg_2",
                "/remote/ws",
                "/remote/ws/.rikkahub-bg/",
                "/remote/ws/.rikkahub-bg/..",
                "/remote/ws/.rikkahub-bg/a/b",
                "/remote/ws/.rikkahub-bg/../etc",
            ),
        )
        assertEquals(
            "rm -rf -- '/remote/ws/.rikkahub-bg/rbg_1' '/remote/ws/.rikkahub-bg/rbg_2'",
            cmd,
        )
        assertEquals("true", buildEvictCleanupCommand(listOf("/remote/ws", "/")))
        assertEquals("true", buildEvictCleanupCommand(emptyList()))
    }

    @Test
    fun `launch command passes custom min lengths to the filter`() {
        val cmd = buildLaunchCommand(
            "/d/.rikkahub-bg/t",
            "/d/.rikkahub-bg/t/pid",
            "/d/.rikkahub-bg/t/exit",
            "/d/.rikkahub-bg/t/log",
            "true",
            secretMinLen = 6,
            fieldMinLen = 10,
        )
        assertTrue(cmd.contains("-v MIN=6 -v FMIN=10"))
    }

    @Test
    fun `local sh run masks secrets keeps exit code and pid is the group leader`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-run")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            // sleep 3 让进程在断言 pgid 时还活着；密钥从 env 取，echo 进日志。
            command = "echo \"a=\$MY_TOKEN b=\$OTHER_KEY\"; echo plain; sleep 3",
        )
        val env = mapOf(
            "RIKKA_SECRET_KEYS" to "MY_TOKEN=GITHUB_TOKEN,OTHER_KEY=DEPLOY_KEY",
            "MY_TOKEN" to "sk-test-secret-12345",
            "OTHER_KEY" to "another-secret-value",
        )
        val run = runLaunchCommand(cmd, env, dir)
        assertEquals("launch failed: stdout=${run.stdout} stderr=${run.stderr}", 0, run.exitCode)
        val pid = run.stdout.trim().toIntOrNull()
            ?: error("launch stdout was not a pid: ${run.stdout} stderr=${run.stderr}")
        try {
            // pid 文件必须是进程组组长（setsid 会话首领），组杀才能一起收掉命令与过滤器。
            assertEquals(pid.toString(), processGroupId(pid))
            assertTrue(waitForFile(File("$taskDir/exit")))
            // exit 文件由命令侧直接写，等内层 sh 彻底退出（管道收尾、awk 已刷盘）
            // 再读日志，否则最后几行可能还在路上。
            assertTrue(waitUntil(timeoutMs = 10_000L) { !isAlive(pid) })
            assertEquals("0", File("$taskDir/exit").readText().trim())
            val log = File("$taskDir/log").readText()
            // 占位符用引用名（与 App 侧 injectedSecretPlaceholder 同形）。
            assertTrue(log.contains("[masked:\$\$GITHUB_TOKEN]"))
            assertTrue(log.contains("[masked:\$\$DEPLOY_KEY]"))
            assertTrue(log.contains("plain"))
            assertFalse(log.contains("sk-test-secret-12345"))
            assertFalse(log.contains("another-secret-value"))
            // 日志文件 0600：同组与其他用户都不可读。
            val perms = Files.readAttributes(
                File("$taskDir/log").toPath(),
                PosixFileAttributes::class.java,
            ).permissions()
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms,
            )
        } finally {
            killProcessGroup(pid)
        }
        assertFalse(isAlive(pid))
    }

    @Test
    fun `local sh run keeps the failing exit code`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-fail")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "false",
        )
        val run = runLaunchCommand(cmd, emptyMap(), dir)
        assertEquals(0, run.exitCode)
        assertTrue(waitForFile(File("$taskDir/exit")))
        assertEquals("1", File("$taskDir/exit").readText().trim())
    }

    @Test
    fun `local sh run without awk fails fast with a marker`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-noawk")
        val binDir = File(dir, "bin").apply { mkdirs() }
        // 只放启动命令用到的外部命令，刻意不放 awk。
        for (name in listOf("sh", "mkdir", "sleep", "cat", "setsid", "nohup")) {
            val target = File("/usr/bin/$name").takeIf { it.exists() } ?: File("/bin/$name")
            Files.createSymbolicLink(File(binDir, name).toPath(), target.toPath())
        }
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "echo hi",
        )
        val run = runLaunchCommand(cmd, emptyMap(), dir, pathOverride = binDir.absolutePath)
        assertEquals(1, run.exitCode)
        assertTrue(run.stdout.contains("BG_LAUNCH=AWK_MISSING"))
        assertTrue(run.stderr.contains("BG_LAUNCH=AWK_MISSING"))
        // 预检在 mkdir 之前：什么都没启动，任务目录都不存在。
        assertFalse(File(taskDir).exists())
    }

    @Test
    fun `local sh run with a broken awk fails fast with a marker`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-badawk")
        val binDir = File(dir, "bin").apply { mkdirs() }
        for (name in listOf("sh", "mkdir", "sleep", "cat", "setsid", "nohup")) {
            val target = File("/usr/bin/$name").takeIf { it.exists() } ?: File("/bin/$name")
            Files.createSymbolicLink(File(binDir, name).toPath(), target.toPath())
        }
        // awk 存在但跑不起来：预检的过滤器冒烟测试必须拦住，不静默写明文。
        File(binDir, "awk").apply {
            writeText("#!/bin/sh\nexit 1\n")
            setExecutable(true)
        }
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "echo hi",
        )
        val run = runLaunchCommand(cmd, emptyMap(), dir, pathOverride = binDir.absolutePath)
        assertEquals(1, run.exitCode)
        assertTrue(run.stdout.contains("BG_LAUNCH=AWK_FILTER_FAILED"))
        assertFalse(File(taskDir).exists())
    }

    @Test
    fun `local sh run masks multiline private key line by line`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-multi")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val key = "-----BEGIN KEY-----\nMIIEvQIBADANBgkqhkiG9w0\n-----END KEY-----"
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "printf '%s\\n' \"\$PK\"",
        )
        val env = mapOf(
            "RIKKA_SECRET_KEYS" to "PK=DEPLOY_KEY",
            "PK" to key,
        )
        val run = runLaunchCommand(cmd, env, dir)
        assertEquals(0, run.exitCode)
        assertTrue(waitForFile(File("$taskDir/exit")))
        val log = File("$taskDir/log").readText()
        assertFalse(log.contains("MIIEvQIBADANBgkqhkiG9w0"))
        assertFalse(log.contains("-----BEGIN KEY-----"))
        assertFalse(log.contains("-----END KEY-----"))
        assertEquals(3, log.lines().count { it == "[masked:\$\$DEPLOY_KEY]" })
    }

    @Test
    fun `local sh run masks trimmed values`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-trim")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            // 第一行带原值两侧空白（引号内原样），第二行经词拆分去空白。
            command = "echo \"\$V\"; echo \$V",
        )
        val env = mapOf(
            "RIKKA_SECRET_KEYS" to "V=MY_SECRET",
            "V" to "  padded-secret-123  ",
        )
        val run = runLaunchCommand(cmd, env, dir)
        assertEquals(0, run.exitCode)
        assertTrue(waitForFile(File("$taskDir/exit")))
        val log = File("$taskDir/log").readText()
        assertFalse(log.contains("padded-secret-123"))
        assertEquals(2, log.lines().count { it == "[masked:\$\$MY_SECRET]" })
    }

    @Test
    fun `local sh run applies the field threshold of 8`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-field")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "echo \"\$SHORT \$FIELD_SHORT \$FIELD_LONG\"",
        )
        val env = mapOf(
            "RIKKA_SECRET_KEYS" to "SHORT=S,FIELD_SHORT=S3.region,FIELD_LONG=S3.access_key_id",
            "SHORT" to "abc",
            "FIELD_SHORT" to "region1",
            "FIELD_LONG" to "AKIAEXAMPLE01",
        )
        val run = runLaunchCommand(cmd, env, dir)
        assertEquals(0, run.exitCode)
        assertTrue(waitForFile(File("$taskDir/exit")))
        assertEquals("abc region1 [masked:\$\$S3.access_key_id]\n", File("$taskDir/log").readText())
    }

    @Test
    fun `local sh run shows log lines while the command is still running`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-live")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "echo first; sleep 30",
        )
        val run = runLaunchCommand(cmd, emptyMap(), dir)
        assertEquals(0, run.exitCode)
        val pid = run.stdout.trim().toIntOrNull()
            ?: error("launch stdout was not a pid: ${run.stdout}")
        try {
            // fflush + mawk -W interactive：运行中就能 tail 到日志，不用等任务结束。
            val deadline = System.currentTimeMillis() + 10_000
            var text = ""
            while (System.currentTimeMillis() < deadline) {
                text = File("$taskDir/log").readText()
                if (text.contains("first")) break
                Thread.sleep(100)
            }
            assertEquals("first\n", text)
        } finally {
            killProcessGroup(pid)
        }
        assertTrue(waitUntil(timeoutMs = 10_000L) { !isAlive(pid) })
    }

    @Test
    fun `local sh run writes the exit code of an exiting command`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-exit3")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "exit 3",
        )
        val run = runLaunchCommand(cmd, emptyMap(), dir)
        assertEquals(0, run.exitCode)
        assertTrue(waitForFile(File("$taskDir/exit")))
        assertEquals("3", File("$taskDir/exit").readText().trim())
    }

    @Test
    fun `local sh run launches a command ending with an ampersand`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-amp")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "sleep 0.2 &",
        )
        val run = runLaunchCommand(cmd, emptyMap(), dir)
        assertEquals(0, run.exitCode)
        val pid = run.stdout.trim().toIntOrNull()
            ?: error("launch stdout was not a pid: ${run.stdout}")
        assertTrue(waitForFile(File("$taskDir/exit")))
        assertEquals("0", File("$taskDir/exit").readText().trim())
        assertTrue(waitUntil(timeoutMs = 10_000L) { !isAlive(pid) })
    }

    private fun assumePosix() {
        assumeTrue("requires POSIX sh", File("/bin/sh").exists())
        assumeTrue(
            "requires setsid",
            File("/usr/bin/setsid").exists() || File("/bin/setsid").exists(),
        )
    }

    private data class LaunchedRun(
        val stdout: String,
        val stderr: String,
        val exitCode: Int,
    )

    /** 本地跑一次生成的启动命令：外层就是 /bin/sh，env 原样传给启动 shell。 */
    private fun runLaunchCommand(
        cmd: String,
        env: Map<String, String>,
        workDir: File,
        pathOverride: String? = null,
    ): LaunchedRun {
        val pb = ProcessBuilder("/bin/sh", "-c", cmd)
        pb.environment().putAll(env)
        if (pathOverride != null) pb.environment()["PATH"] = pathOverride
        pb.directory(workDir)
        val stderrFile = File(workDir, "launch.stderr").apply { createNewFile() }
        pb.redirectError(stderrFile)
        val proc = pb.start()
        val stdout = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        return LaunchedRun(stdout, stderrFile.readText(), code)
    }

    private fun waitForFile(file: File, timeoutMs: Long = 10_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (file.exists() && file.length() > 0) return true
            Thread.sleep(100)
        }
        return file.exists() && file.length() > 0
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(100)
        }
        return condition()
    }

    private fun processGroupId(pid: Int): String? {
        val proc = ProcessBuilder("/bin/sh", "-c", "ps -o pgid= -p $pid 2>/dev/null").start()
        val out = proc.inputStream.bufferedReader().readText().trim()
        proc.waitFor()
        return out.ifBlank { null }
    }

    private fun isAlive(pid: Int): Boolean =
        ProcessBuilder("/bin/sh", "-c", "kill -0 $pid 2>/dev/null").start().waitFor() == 0

    private fun killProcessGroup(pid: Int) {
        runCatching {
            ProcessBuilder(
                "/bin/sh",
                "-c",
                "kill -TERM -$pid 2>/dev/null; sleep 1; kill -KILL -$pid 2>/dev/null",
            ).start().waitFor()
        }
    }

    @Test
    fun `launch command escapes single quotes in the user command`() {
        val cmd = buildLaunchCommand(
            taskDir = "/d",
            pidPath = "/d/pid",
            exitPath = "/d/exit",
            logPath = "/d/log",
            command = "echo 'don't'",
        )
        // 用户命令里的单引号必须转义成 '"'"'，否则内层 sh -c 的引号提前闭合。
        assertFalse(cmd.contains("echo 'don't'"))
        assertTrue(cmd.contains("'\"'\"'"))
    }

    @Test
    fun `parse launched pid takes the last non blank line`() {
        assertEquals(12345, parseLaunchedPid("12345\n"))
        assertEquals(12345, parseLaunchedPid("noise\n12345\n"))
        assertEquals(12345, parseLaunchedPid("12345\n\n"))
        assertNull(parseLaunchedPid(""))
        assertNull(parseLaunchedPid("   \n"))
        assertNull(parseLaunchedPid("not-a-pid\n"))
    }

    @Test
    fun `status command probes each task and tails its log`() {
        val cmd = buildStatusCommand(listOf(task("rbg_1", 111, 1000), task("rbg_2", 222, 2000)))
        assertTrue(cmd.contains("__RIKKAHUB_BG_TASK_BEGIN__ rbg_1"))
        assertTrue(cmd.contains("__RIKKAHUB_BG_TASK_BEGIN__ rbg_2"))
        assertTrue(cmd.contains("kill -0 111 2>/dev/null"))
        assertTrue(cmd.contains("kill -0 222 2>/dev/null"))
        assertTrue(cmd.contains("tail -c $REMOTE_BG_LOG_TAIL_BYTES '/remote/ws/.rikkahub-bg/rbg_1/log'"))
        assertTrue(cmd.contains("BG_EXITCODE=\$(cat '/remote/ws/.rikkahub-bg/rbg_2/exit' 2>/dev/null)"))
        assertTrue(cmd.contains("BG_LOGSIZE=\$(wc -c < '/remote/ws/.rikkahub-bg/rbg_1/log' 2>/dev/null | tr -d ' ')"))
    }

    @Test
    fun `status command reports invalid pid as exited without probing`() {
        val cmd = buildStatusCommand(listOf(task("rbg_bad", -1, 1000)))
        assertTrue(cmd.contains("BG_STATUS=EXITED"))
        assertFalse(cmd.contains("kill -0"))
    }

    @Test
    fun `parse status output handles running and exited tasks`() {
        val stdout = """
            Welcome to Ubuntu 22.04.3 LTS
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_1
            BG_STATUS=RUNNING
            BG_EXITCODE=
            BG_LOGSIZE=18
            __RIKKAHUB_BG_LOG_BEGIN__
            serving on :8000
            __RIKKAHUB_BG_LOG_END__
            __RIKKAHUB_BG_TASK_END__
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_2
            BG_STATUS=EXITED
            BG_EXITCODE=3
            BG_LOGSIZE=34
            __RIKKAHUB_BG_LOG_BEGIN__
            Traceback (most recent call last)
            __RIKKAHUB_BG_LOG_END__
            __RIKKAHUB_BG_TASK_END__
        """.trimIndent()
        val parsed = parseStatusOutput(stdout)
        assertEquals(2, parsed.size)
        val running = parsed.getValue("rbg_1")
        assertTrue(running.running)
        assertNull(running.exitCode)
        assertEquals(18, running.logSizeBytes)
        assertTrue(running.logTail.contains("serving on :8000"))
        val exited = parsed.getValue("rbg_2")
        assertFalse(exited.running)
        assertEquals(3, exited.exitCode)
        assertEquals(34, exited.logSizeBytes)
        assertTrue(exited.logTail.contains("Traceback"))
        // 段外欢迎信息不进日志。
        assertFalse(running.logTail.contains("Welcome"))
    }

    @Test
    fun `parse status output ignores tasks without a block`() {
        val stdout = """
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_1
            BG_STATUS=EXITED
            BG_EXITCODE=0
            __RIKKAHUB_BG_LOG_BEGIN__
            done
            __RIKKAHUB_BG_LOG_END__
            __RIKKAHUB_BG_TASK_END__
        """.trimIndent()
        val parsed = parseStatusOutput(stdout)
        assertEquals(1, parsed.size)
        assertNull(parsed["rbg_missing"])
    }

    @Test
    fun `parse status output keeps the log even when the exit file is missing`() {
        val stdout = """
            __RIKKAHUB_BG_TASK_BEGIN__ rbg_1
            BG_STATUS=EXITED
            BG_EXITCODE=
            __RIKKAHUB_BG_LOG_BEGIN__
            killed
            __RIKKAHUB_BG_LOG_END__
            __RIKKAHUB_BG_TASK_END__
        """.trimIndent()
        val parsed = parseStatusOutput(stdout)
        val probe = parsed.getValue("rbg_1")
        assertFalse(probe.running)
        assertNull(probe.exitCode)
        assertTrue(probe.logTail.contains("killed"))
    }

    @Test
    fun `kill command kills the process group then falls back to single pid`() {
        val cmd = buildKillCommand(1234, "/remote/ws/.rikkahub-bg/rbg_1")
        assertTrue(cmd.contains("kill -TERM -1234 2>/dev/null || kill -TERM 1234 2>/dev/null"))
        assertTrue(cmd.contains("kill -KILL -1234 2>/dev/null || kill -KILL 1234 2>/dev/null"))
        assertTrue(cmd.contains("echo 'BG_KILL=OK'"))
        assertTrue(cmd.contains("rm -rf -- '/remote/ws/.rikkahub-bg/rbg_1'"))
    }

    @Test
    fun `kill command without a task dir does not remove anything`() {
        val cmd = buildKillCommand(1234, null)
        assertFalse(cmd.contains("rm -rf"))
        assertTrue(cmd.contains("echo 'BG_KILL=OK'"))
    }

    @Test
    fun `kill command with invalid pid never signals a process group`() {
        val cmd = buildKillCommand(-1, "/remote/ws/.rikkahub-bg/rbg_1")
        assertFalse(cmd.contains("kill -TERM"))
        assertFalse(cmd.contains("kill -KILL"))
        assertFalse(cmd.contains("kill -0"))
        assertTrue(cmd.contains("echo 'BG_KILL=OK'"))
        assertTrue(cmd.contains("rm -rf -- '/remote/ws/.rikkahub-bg/rbg_1'"))
    }

    @Test
    fun `parse kill output only accepts the OK marker`() {
        assertTrue(parseKillOutput("BG_KILL=OK\n"))
        assertTrue(parseKillOutput("some noise\nBG_KILL=OK\n"))
        assertFalse(parseKillOutput("BG_KILL=FAILED\n"))
        assertFalse(parseKillOutput(""))
        assertFalse(parseKillOutput("BG_KILL=OKAY\n"))
    }

    @Test
    fun `eviction only drops the oldest exited records past the cap`() {
        val tasks = listOf(
            task("rbg_old_exited", 11, 1000),
            task("rbg_running", 22, 2000),
            task("rbg_mid_exited", 33, 3000),
            task("rbg_new_exited", 44, 4000),
        )
        val kept = evictOldestExited(tasks, runningIds = setOf("rbg_running"), maxEntries = 2)
        assertEquals(listOf("rbg_running", "rbg_new_exited"), kept.map { it.id })
    }

    @Test
    fun `eviction keeps running tasks even when over the cap`() {
        val tasks = listOf(
            task("rbg_r1", 11, 1000),
            task("rbg_r2", 22, 2000),
        )
        val kept = evictOldestExited(tasks, runningIds = setOf("rbg_r1", "rbg_r2"), maxEntries = 1)
        assertEquals(listOf("rbg_r1", "rbg_r2"), kept.map { it.id })
    }

    @Test
    fun `eviction is a no-op within the cap`() {
        val tasks = listOf(task("rbg_1", 11, 1000))
        assertEquals(tasks, evictOldestExited(tasks, runningIds = emptySet()))
    }
}
