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
import org.junit.Test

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
        // 预检单独拼一条不带 "$@" 的 awk：外层 "$@" 是远端包装的位置参数
        //（sh -c '...' rikkahub <envFile> <cwd> <cmd>），拼进 awk 会被当成程序文件。
        // 内层管道的过滤器仍用 "$@"，那里的 "$@" 由内层 set -- 控制。
        assertTrue(cmd.contains("printf '' | awk -v MIN=4 -v FMIN=8"))
        assertFalse(cmd.contains("printf '' | awk \"\$@\""))
        assertTrue(cmd.contains("} 2>&1 | awk \"\$@\""))
        // The log limiter is a second awk in the same pipeline: it must get the
        // same mawk interactive options, or it block-buffers the log lines.
        assertTrue(cmd.contains("| awk \"\$@\" -v MAX="))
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
        assertTrue(cmd.contains("BG_PID=111"))
        assertTrue(cmd.contains("BG_PID=222"))
        assertTrue(cmd.contains("kill -0 \"\$BG_PID\" 2>/dev/null"))
        // Blocks must be newline-separated or the shell rejects the command.
        assertTrue(cmd.contains("}\n{ echo '__RIKKAHUB_BG_TASK_BEGIN__ rbg_2'"))
        assertTrue(cmd.contains("tail -c $REMOTE_BG_LOG_TAIL_BYTES '/remote/ws/.rikkahub-bg/rbg_1/log'"))
        assertTrue(cmd.contains("BG_EXITCODE=\$(cat '/remote/ws/.rikkahub-bg/rbg_2/exit' 2>/dev/null)"))
        assertTrue(cmd.contains("BG_LOGSIZE=\$(wc -c < '/remote/ws/.rikkahub-bg/rbg_1/log' 2>/dev/null | tr -d ' ')"))
    }

    @Test
    fun `status command reports invalid pid as exited without probing`() {
        val cmd = buildStatusCommand(listOf(task("rbg_bad", -1, 1000)))
        assertTrue(cmd.contains("BG_STATUS=EXITED"))
        // Pid falls back to the pidfile, then a non-positive pid never probes.
        assertTrue(cmd.contains("cat '/remote/ws/.rikkahub-bg/rbg_bad/pid'"))
        assertTrue(cmd.contains("[ \"\$BG_PID\" -le 0 ]"))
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
        // Exit marker and process identity are checked before any signal;
        // group signalling only for a process-group leader.
        assertTrue(cmd.contains("[ -s '/remote/ws/.rikkahub-bg/rbg_1/exit' ]"))
        assertTrue(cmd.contains("BG_KILL=STALE"))
        assertTrue(cmd.contains("kill -TERM -\"\$BG_PID\""))
        assertTrue(cmd.contains("kill -KILL -\"\$BG_PID\""))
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
        // Pid is recovered from the pidfile first; the guard then refuses
        // non-positive pids before any signal is sent.
        assertTrue(cmd.contains("cat '/remote/ws/.rikkahub-bg/rbg_1/pid'"))
        assertTrue(cmd.contains("[ \"\$BG_PID\" -le 0 ]"))
        assertTrue(cmd.contains("echo 'BG_KILL=OK'"))
        assertTrue(cmd.contains("rm -rf -- '/remote/ws/.rikkahub-bg/rbg_1'"))
    }

    @Test
    fun `parse kill output only accepts the OK marker`() {
        assertTrue(parseKillOutput("BG_KILL=OK\n"))
        assertTrue(parseKillOutput("some noise\nBG_KILL=OK\n"))
        assertTrue(parseKillOutput("BG_KILL=STALE\n"))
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

    @Test
    fun `parse status output empty and out of block garbage yields empty map`() {
        assertTrue(parseStatusOutput("").isEmpty())
        assertTrue(parseStatusOutput("   \n\n").isEmpty())
        val garbageOnly = listOf(
            "Welcome to the remote host",
            "BG_STATUS=RUNNING",
            "BG_EXITCODE=0",
            "BG_LOGSIZE=42",
            "__RIKKAHUB_BG_LOG_BEGIN__",
            "stray log line",
            "__RIKKAHUB_BG_LOG_END__",
            "__RIKKAHUB_BG_TASK_END__",
        ).joinToString("\n")
        assertTrue(parseStatusOutput(garbageOnly).isEmpty())
    }

    @Test
    fun `parse status output malformed fields drop to null exit code`() {
        val malformed = listOf(
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_1",
            "BG_STATUS=EXITED",
            "BG_EXITCODE=abc",
            "BG_LOGSIZE=xyz",
            "__RIKKAHUB_BG_LOG_BEGIN__",
            "oops",
            "__RIKKAHUB_BG_LOG_END__",
            "__RIKKAHUB_BG_TASK_END__",
        ).joinToString("\n")
        val probe = parseStatusOutput(malformed).getValue("rbg_1")
        assertFalse(probe.running)
        assertNull(probe.exitCode)
        assertEquals(-1L, probe.logSizeBytes)
        assertTrue(probe.logTail.contains("oops"))

        val badNumbers = listOf(
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_2",
            "BG_STATUS=WEIRD",
            "BG_EXITCODE=3.5",
            "__RIKKAHUB_BG_TASK_END__",
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_3",
            "BG_STATUS=EXITED",
            "BG_EXITCODE=99999999999999999999",
            "__RIKKAHUB_BG_TASK_END__",
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_4",
            "BG_STATUS=RUNNING",
            "BG_EXITCODE=5",
            "__RIKKAHUB_BG_TASK_END__",
        ).joinToString("\n")
        val parsed = parseStatusOutput(badNumbers)
        // An unknown status value leaves running unset, which flushes as exited.
        assertFalse(parsed.getValue("rbg_2").running)
        assertNull(parsed.getValue("rbg_2").exitCode)
        assertNull(parsed.getValue("rbg_3").exitCode)
        // A running task reports no exit code even if a stale value is present.
        assertTrue(parsed.getValue("rbg_4").running)
        assertNull(parsed.getValue("rbg_4").exitCode)
    }

    @Test
    fun `parse status output malformed unclosed block still flushes`() {
        val unclosed = listOf(
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_open",
            "BG_STATUS=EXITED",
            "BG_EXITCODE=7",
            "BG_LOGSIZE=12",
            "__RIKKAHUB_BG_LOG_BEGIN__",
            "line1",
            "line2",
        ).joinToString("\n")
        val malformedResult = parseStatusOutput(unclosed)
        assertEquals(1, malformedResult.size)
        val probe = malformedResult.getValue("rbg_open")
        assertFalse(probe.running)
        assertEquals(7, probe.exitCode)
        assertEquals(12L, probe.logSizeBytes)
        assertEquals("line1\nline2\n", probe.logTail)

        // A following begin marker flushes the previous unclosed block.
        val twoBlocks = listOf(
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_first",
            "BG_STATUS=RUNNING",
            "__RIKKAHUB_BG_TASK_BEGIN__ rbg_second",
            "BG_STATUS=EXITED",
            "BG_EXITCODE=0",
            "__RIKKAHUB_BG_TASK_END__",
        ).joinToString("\n")
        val parsed = parseStatusOutput(twoBlocks)
        assertEquals(2, parsed.size)
        assertTrue(parsed.getValue("rbg_first").running)
        assertEquals(0, parsed.getValue("rbg_second").exitCode)
    }

    @Test
    fun `parse kill output empty and invalid markers are false`() {
        assertFalse(parseKillOutput(""))
        assertFalse(parseKillOutput("   \n"))
        assertFalse(parseKillOutput("no marker here\n"))
        assertFalse(parseKillOutput("BG_KILL=FAILED\n"))
        assertFalse(parseKillOutput("BG_KILL=OKAY\n"))
        assertFalse(parseKillOutput("BG_KILL=OK extra\n"))
        assertFalse(parseKillOutput("prefix BG_KILL=OK\n"))
        assertFalse(parseKillOutput("BG_KILL=ok\n"))
        assertTrue(parseKillOutput("some noise\nBG_KILL=OK\n"))
        assertTrue(parseKillOutput("  BG_KILL=OK  \r\n"))
    }

    private fun runShell(command: String): Pair<Int, String> {
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
        return process.waitFor() to output
    }

    private fun localTask(dir: java.io.File, id: String, pid: Int): RemoteBackgroundTask {
        val taskDir = java.io.File(dir, id).apply { mkdirs() }
        java.io.File(taskDir, "log").writeText("hello\n")
        return RemoteBackgroundTask(
            id = id,
            workspaceId = "ws1",
            command = "sleep 60",
            cwd = "",
            pid = pid,
            logPath = java.io.File(taskDir, "log").absolutePath,
            pidPath = java.io.File(taskDir, "pid").absolutePath,
            exitPath = java.io.File(taskDir, "exit").absolutePath,
            startedAtMillis = 1000,
        )
    }

    @Test
    fun `multi task status command runs in a real shell`() {
        val dir = java.nio.file.Files.createTempDirectory("rbg-status").toFile()
        try {
            val exited = localTask(dir, "rbg_a", 999999)
            java.io.File(dir, "rbg_a/exit").writeText("0")
            val missing = localTask(dir, "rbg_b", 999998)
            val (exit, output) = runShell(buildStatusCommand(listOf(exited, missing)))
            assertEquals(output, 0, exit)
            val parsed = parseStatusOutput(output)
            assertEquals(2, parsed.size)
            assertFalse(parsed.getValue("rbg_a").running)
            assertEquals(0, parsed.getValue("rbg_a").exitCode)
            assertFalse(parsed.getValue("rbg_b").running)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `kill command does not signal a reused pid`() {
        val dir = java.nio.file.Files.createTempDirectory("rbg-kill").toFile()
        val sleeper = ProcessBuilder("sleep", "30").start()
        try {
            val task = localTask(dir, "rbg_a", sleeper.pid().toInt())
            // Identity that cannot match the sleeper's start time.
            java.io.File(dir, "rbg_a/identity").writeText("1")
            val taskDir = java.io.File(dir, "rbg_a").absolutePath
            val (exit, output) = runShell(buildKillCommand(task.pid, taskDir))
            assertEquals(output, 0, exit)
            assertTrue(output.contains("BG_KILL=STALE"))
            assertTrue("reused pid must not be signalled", sleeper.isAlive)
        } finally {
            sleeper.destroyForcibly()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `launch command caps the remote log`() {
        val cmd = buildLaunchCommand(
            taskDir = "/remote/ws/.rikkahub-bg/rbg_1",
            pidPath = "/remote/ws/.rikkahub-bg/rbg_1/pid",
            exitPath = "/remote/ws/.rikkahub-bg/rbg_1/exit",
            logPath = "/remote/ws/.rikkahub-bg/rbg_1/log",
            command = "yes",
        )
        assertTrue(cmd.contains("MAX=${me.rerere.workspace.ssh.REMOTE_BG_LOG_MAX_BYTES}"))
        assertTrue(cmd.contains("log truncated"))
        assertTrue(cmd.contains("/identity"))
    }
}
