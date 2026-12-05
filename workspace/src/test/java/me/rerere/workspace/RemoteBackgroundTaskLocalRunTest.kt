package me.rerere.workspace

import me.rerere.workspace.ssh.buildLaunchCommand
import me.rerere.workspace.ssh.parseLaunchedPid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * 远程后台任务本地执行回归（不连接远端，在 /bin/sh 下真实跑生成的启动命令）：
 * 密钥遮掩、退出码、awk 缺失/损坏时 fail fast、日志实时可见。
 * 命令拼装与输出解析的纯逻辑测试在 [RemoteBackgroundTaskTest]。
 */
class RemoteBackgroundTaskLocalRunTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun `local sh run with remote style positional args starts the task`() {
        assumePosix()
        val dir = tempFolder.newFolder("bg-posargs")
        val taskDir = File(dir, ".rikkahub-bg/rbg_1").absolutePath
        val cmd = buildLaunchCommand(
            taskDir = taskDir,
            pidPath = "$taskDir/pid",
            exitPath = "$taskDir/exit",
            logPath = "$taskDir/log",
            command = "echo hi",
        )
        // 远端包装形态：sh -c '<launch>' rikkahub <envFile> <cwd> <cmd>，外层 "$@" 非空；
        // 旧实现预检 awk "$@" 会把 envFile 当程序文件，每次报 AWK_FILTER_FAILED。
        val run = runLaunchCommand(
            cmd,
            emptyMap(),
            dir,
            args = listOf("rikkahub", "/tmp/fake-env", dir.absolutePath, "true"),
        )
        assertEquals(0, run.exitCode)
        assertFalse(run.stdout.contains("AWK_FILTER_FAILED"))
        val pid = parseLaunchedPid(run.stdout)
        assertNotNull(pid)
        try {
            assertTrue(waitForFile(File("$taskDir/exit")))
            assertTrue(waitUntil(timeoutMs = 10_000L) { !isAlive(pid!!) })
            assertEquals("0", File("$taskDir/exit").readText().trim())
        } finally {
            if (pid != null) killProcessGroup(pid)
        }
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
        args: List<String> = emptyList(),
    ): LaunchedRun {
        val pb = ProcessBuilder(listOf("/bin/sh", "-c", cmd) + args)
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
}
