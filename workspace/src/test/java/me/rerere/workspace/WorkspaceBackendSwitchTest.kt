package me.rerere.workspace

import me.rerere.common.log.AppLogger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class WorkspaceBackendSwitchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // 在 executeCommand 的 chroot 回退分支加了 AppLogger.w；纯 JVM 单测
    // 没有 sink 时 AppLogger 直调 android.util.Log（stub），会抛
    // RuntimeException。装空 sink，测完再装一次，避免影响后续测试。
    private val noopSink =
        object : AppLogger.Sink {
            override fun d(tag: String, message: String) = Unit

            override fun i(tag: String, message: String) = Unit

            override fun w(tag: String, message: String) = Unit

            override fun w(tag: String, message: String, tr: Throwable?) = Unit

            override fun e(tag: String, message: String) = Unit

            override fun e(tag: String, message: String, tr: Throwable?) = Unit
        }

    @Before
    fun setUp() {
        AppLogger.install(noopSink)
    }

    @After
    fun tearDown() {
        AppLogger.install(noopSink)
    }

    private class RecordingRunner(
        private val tag: String,
        private val probeResult: ChrootProbeResult? = ChrootProbeResult(pass = 6, fail = 0, warn = 0, raw = "summary: pass=6 fail=0 warn=0", branch = "A"),
        private val simulateSuUnavailable: Boolean = false,
    ) : WorkspaceShellRunner {
        var executeCount = 0
        var unmountCount = 0

        override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
            executeCount++
            if (simulateSuUnavailable) {
                return WorkspaceCommandResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "chroot backend unavailable: su not accessible (Permission denied).",
                )
            }
            return WorkspaceCommandResult(
                exitCode = 0,
                stdout = "$tag:${context.command}",
                stderr = "",
            )
        }

        override fun start(context: WorkspaceShellContext): Process =
            throw UnsupportedOperationException("not used in unit test")

        override fun probe(context: WorkspaceShellContext): ChrootProbeResult? = probeResult

        override fun unmount(context: WorkspaceShellContext): WorkspaceCommandResult {
            unmountCount++
            context.linuxDir.listFiles()?.filter { it.name.startsWith(".chroot-") }?.forEach { it.deleteRecursively() }
            return WorkspaceCommandResult(exitCode = 0, stdout = "unmounted clean", stderr = "")
        }
    }

    @Test
    fun `migration from legacy workspaceChrootEnabled is idempotent`() {
        assertEquals(
            WorkspaceShellBackend.PROOT,
            WorkspaceShellBackend.fromPreference(rawBackend = null, legacyChrootEnabled = null),
        )
        assertEquals(
            WorkspaceShellBackend.PROOT,
            WorkspaceShellBackend.fromPreference(rawBackend = null, legacyChrootEnabled = false),
        )
        assertEquals(
            WorkspaceShellBackend.ROOT_CHROOT,
            WorkspaceShellBackend.fromPreference(rawBackend = null, legacyChrootEnabled = true),
        )
        for (mode in WorkspaceShellBackend.entries) {
            val first = WorkspaceShellBackend.fromPreference(rawBackend = mode.name, legacyChrootEnabled = true)
            val second = WorkspaceShellBackend.fromPreference(rawBackend = first.name, legacyChrootEnabled = false)
            assertEquals(mode, first)
            assertEquals(first, second)
        }
    }

    @Test
    fun `dispatch routes between proot root_chroot and disabled and falls back when runner missing`() {
        val baseDir = tmp.newFolder("workspaces-dispatch")
        val prootRunner = RecordingRunner("proot")
        val chrootRunner = RecordingRunner("chroot")
        var currentBackend = WorkspaceShellBackend.PROOT
        val fallbackReasons = mutableListOf<String>()

        val manager = WorkspaceManager(
            baseDir = baseDir,
            shellRunner = prootRunner,
            chrootRunner = chrootRunner,
            backend = { currentBackend },
        ).apply {
            onBackendFallback = { fallbackReasons.add(it) }
        }
        manager.ensureWorkspace("ws1")

        // 1. Default PROOT
        val r1 = manager.executeCommand("ws1", "id")
        assertEquals("proot:id", r1.stdout)
        assertEquals(1, prootRunner.executeCount)
        assertEquals(0, chrootRunner.executeCount)
        assertNull(manager.lastFallbackReason)

        // 2. Switch to ROOT_CHROOT (3 consecutive calls - #23 regression check)
        currentBackend = WorkspaceShellBackend.ROOT_CHROOT
        repeat(3) { idx ->
            val r = manager.executeCommand("ws1", "cmd-$idx")
            assertEquals("chroot:cmd-$idx", r.stdout)
        }
        assertEquals(3, chrootRunner.executeCount)
        assertEquals(WorkspaceShellBackend.ROOT_CHROOT, manager.effectiveBackend("ws1"))

        // 3. Switch to DISABLED
        currentBackend = WorkspaceShellBackend.DISABLED
        val rDisabled = manager.executeCommand("ws1", "id")
        assertEquals(-1, rDisabled.exitCode)
        assertTrue(rDisabled.stderr.contains("disabled"))

        // 4. Null chrootRunner auto-fallback to PROOT
        val managerNoChroot = WorkspaceManager(
            baseDir = baseDir,
            shellRunner = prootRunner,
            chrootRunner = null,
            backend = { WorkspaceShellBackend.ROOT_CHROOT },
        ).apply {
            onBackendFallback = { fallbackReasons.add(it) }
        }
        val rFallback = managerNoChroot.executeCommand("ws1", "whoami")
        assertEquals("proot:whoami", rFallback.stdout)
        assertNotNull(managerNoChroot.lastFallbackReason)
        assertEquals(WorkspaceShellBackend.PROOT, managerNoChroot.effectiveBackend("ws1"))
        assertTrue(fallbackReasons.any { it.contains("runner_unavailable") })
    }

    @Test
    fun `probe failure and su unavailable automatically fall back to proot with reason`() {
        val baseDir = tmp.newFolder("workspaces-probe-fail")
        val prootRunner = RecordingRunner("proot")
        val failedProbeRunner = RecordingRunner(
            tag = "chroot",
            probeResult = ChrootProbeResult(
                pass = 4,
                fail = 1,
                warn = 0,
                raw = "FAIL: chroot(2): Function not implemented",
                branch = "B",
            ),
        )
        val reasons = mutableListOf<String>()
        val manager = WorkspaceManager(
            baseDir = baseDir,
            shellRunner = prootRunner,
            chrootRunner = failedProbeRunner,
            backend = { WorkspaceShellBackend.ROOT_CHROOT },
        ).apply {
            onBackendFallback = { reasons.add(it) }
        }
        manager.ensureWorkspace("ws1")

        val res = manager.executeCommand("ws1", "uname -a")
        assertEquals("proot:uname -a", res.stdout)
        assertEquals(0, failedProbeRunner.executeCount)
        assertEquals(1, prootRunner.executeCount)
        assertEquals(WorkspaceShellBackend.PROOT, manager.effectiveBackend("ws1"))
        assertTrue(reasons.single().contains("probe_failed(branch=B, fail=1)"))

        // Mid-session su unavailable fallback
        val suLostRunner = RecordingRunner(
            tag = "chroot",
            simulateSuUnavailable = true,
        )
        val managerSuLost = WorkspaceManager(
            baseDir = baseDir,
            shellRunner = prootRunner,
            chrootRunner = suLostRunner,
            backend = { WorkspaceShellBackend.ROOT_CHROOT },
        )
        val res2 = managerSuLost.executeCommand("ws1", "ls")
        assertEquals("proot:ls", res2.stdout)
        assertEquals(WorkspaceShellBackend.PROOT, managerSuLost.effectiveBackend("ws1"))
        assertTrue(managerSuLost.lastFallbackReason.orEmpty().contains("su_unavailable"))
    }

    @Test
    fun `switching between proot and root_chroot does not modify rootfs or workspace files`() {
        val baseDir = tmp.newFolder("workspaces-lossless")
        val prootRunner = RecordingRunner("proot")
        val chrootRunner = RecordingRunner("chroot")
        var currentBackend = WorkspaceShellBackend.PROOT

        val manager = WorkspaceManager(
            baseDir = baseDir,
            shellRunner = prootRunner,
            chrootRunner = chrootRunner,
            backend = { currentBackend },
        )
        manager.ensureWorkspace("ws1")

        val filesRoot = manager.filesDir("ws1")
        val linuxRoot = manager.linuxDir("ws1")
        File(filesRoot, "project").mkdirs()
        val userFile = File(filesRoot, "project/main.py").apply { writeText("print('hello world')\n") }
        File(linuxRoot, "etc").mkdirs()
        val osRelease = File(linuxRoot, "etc/os-release").apply { writeText("ID=alpine\nVERSION_ID=3.21.3\n") }
        val resolvConf = File(linuxRoot, "etc/resolv.conf").apply { writeText("nameserver 1.1.1.1\n") }
        // Simulate leftover state marker that unmountChroot must clean without touching real files
        val staleMarker = File(linuxRoot, ".chroot-mounted").apply { writeText("1") }

        fun sha256(file: File): String =
            MessageDigest.getInstance("SHA-256")
                .digest(file.readBytes())
                .joinToString("") { "%02x".format(it) }

        val beforeUserHash = sha256(userFile)
        val beforeOsHash = sha256(osRelease)
        val beforeResolvHash = sha256(resolvConf)

        // Switch PROOT -> ROOT_CHROOT -> PROOT
        currentBackend = WorkspaceShellBackend.ROOT_CHROOT
        assertEquals("chroot:pwd", manager.executeCommand("ws1", "pwd").stdout)

        currentBackend = WorkspaceShellBackend.PROOT
        manager.unmountChroot("ws1")
        manager.resetBackendState("ws1")
        assertEquals("proot:pwd", manager.executeCommand("ws1", "pwd").stdout)

        assertEquals(beforeUserHash, sha256(userFile))
        assertEquals(beforeOsHash, sha256(osRelease))
        assertEquals(beforeResolvHash, sha256(resolvConf))
        assertTrue(!staleMarker.exists())
        assertEquals(1, chrootRunner.unmountCount)
    }

    @Test
    fun `chroot-run script uses unshare -m with make-rprivate and avoids proc mounts string matching`() {
        val candidates = listOf(
            File("../deps/chroot/chroot-run.sh"),
            File("deps/chroot/chroot-run.sh"),
        )
        val script = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("chroot-run.sh not found: ${candidates.joinToString { it.path }}")
        val codeLines = script.readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        assertTrue(codeLines.contains("unshare -m"))
        assertTrue(!codeLines.contains("--propagation"))
        val content = codeLines
        assertTrue(content.contains("mount --make-rprivate /"))
        // 退出与信号各挂一条 trap：INT/TERM 带退出码，避免被中断后仍继续跑
        assertTrue(content.contains("trap 'do_unmount_quiet' EXIT"))
        assertTrue(content.contains("trap 'do_unmount_quiet; exit 130' INT"))
        assertTrue(content.contains("trap 'do_unmount_quiet; exit 143' TERM"))
        assertTrue(!content.contains("is_mounted()"))
    }

    /**
     * 回归：只读保护盖不上时必须拒启，而不是打一行 ERR 继续跑。
     * 盖子盖上的目标写时报 EROFS，盖不上的目标仍可写、写入会静默落进数据分区，
     * 两者不能走同一条"降级继续"的路。
     */
    @Test
    fun `chroot-run script refuses to start when a read-only guard fails`() {
        val candidates = listOf(
            File("../deps/chroot/chroot-run.sh"),
            File("deps/chroot/chroot-run.sh"),
        )
        val script = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("chroot-run.sh not found: ${candidates.joinToString { it.path }}")
        val codeLines = script.readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        // 工作区挂载：盖子盖不上时记标志，循环结束后先于 STRICT 判断拒启（不看 STRICT）。
        assertTrue(codeLines.contains("ws_guard_failed=1"))
        assertTrue(codeLines.contains("if [ \"\$ws_guard_failed\" -ne 0 ]"))
        assertTrue(
            codeLines.indexOf("ws_guard_failed\" -ne 0") < codeLines.indexOf("CHROOT_MOUNTS_STRICT:-0"),
        )
        // 可选绑定：绑定失败时盖只读 tmpfs，盖不上记标志，do_mounts 末尾拒启。
        assertTrue(codeLines.contains("BIND_GUARD_FAILED=1"))
        assertTrue(codeLines.contains("if [ \"\$BIND_GUARD_FAILED\" -ne 0 ]"))
        // files 目录缺失时直接拒启，不让 /workspace 以 rootfs 里的空目录继续跑。
        assertTrue(codeLines.contains("workspace files dir missing"))
    }

    /**
     * 打包走 assets 那份，静态断言读 deps 那份：两份失同步时只改一处等于没改。
     */
    @Test
    fun `chroot-run script copies in deps and assets stay identical`() {
        val deps = listOf(
            File("../deps/chroot/chroot-run.sh"),
            File("deps/chroot/chroot-run.sh"),
        ).firstOrNull { it.isFile } ?: throw AssertionError("deps copy of chroot-run.sh not found")
        val assets = listOf(
            File("../app/src/main/assets/chroot/chroot-run.sh"),
            File("app/src/main/assets/chroot/chroot-run.sh"),
        ).firstOrNull { it.isFile } ?: throw AssertionError("assets copy of chroot-run.sh not found")
        assertTrue(deps.readBytes().contentEquals(assets.readBytes()))
    }

    /**
     * 回归：宿主 / 为 shared 且改不了传播属性时，命名空间内新建的挂载会传播回宿主、
     * 命名空间销毁带不走；固定名单覆盖不到 CHROOT_MOUNTS 的任意目标，只能靠登记 +
     * 退出时逆序卸载，并用 mountinfo 扫描兜底清旧版本遗留。
     */
    @Test
    fun `chroot-run script records mounts and unmounts them on exit`() {
        val candidates = listOf(
            File("../deps/chroot/chroot-run.sh"),
            File("deps/chroot/chroot-run.sh"),
        )
        val script = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("chroot-run.sh not found: ${candidates.joinToString { it.path }}")
        val codeLines = script.readLines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n")
        // 登记函数存在，且只登记 rootfs 内路径（防 umount 任意目录）
        assertTrue(codeLines.contains("record_mount()"))
        assertTrue(codeLines.contains("\"\$ROOTFS\"/*) echo \"\$1\" >> \"\$MOUNT_RECORD\""))
        // 退出时按登记逆序卸载 + mountinfo 扫描兜底（子先父后靠深度降序）
        // 按路径深度降序（子先父后）后串行卸载，不再整表丢进后台并行
        assertTrue(codeLines.contains("n = split(\$0, a, \"/\")"))
        assertTrue(codeLines.contains("sort -rn"))
        // CHROOT_MOUNTS 的 bind 成功与降级路径都要登记
        assertTrue(codeLines.contains("record_mount \"\$ROOTFS\$ws_dst\""))
        assertTrue(codeLines.contains("record_mount \"\$ROOTFS\$3\""))
        // 诊断：不再声称依赖 slave 语义，shared 时明确告警
        assertTrue(codeLines.contains("is shared and propagation cannot be made private"))
        assertTrue(!codeLines.contains("relying on slave semantics"))
    }
}
