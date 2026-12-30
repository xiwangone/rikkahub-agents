package me.rerere.workspace

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceManagerRootBoundaryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `dot roots are rejected before delete side effects`() {
        val parent = tmp.newFolder("parent")
        val baseDir = File(parent, "workspaces").apply { mkdirs() }
        val sentinel = File(parent, "keep.txt").apply { writeText("preserve") }
        val manager = WorkspaceManager(baseDir)

        listOf(".", "..", "../keep.txt").forEach { root ->
            expectIllegalArgument { manager.deleteWorkspace(root) }
            expectIllegalArgument { manager.workspaceDir(root) }
            expectIllegalArgument { manager.ensureWorkspace(root) }
        }

        assertTrue("base directory must remain", baseDir.isDirectory)
        assertTrue("outside sentinel must remain", sentinel.readText() == "preserve")
        assertTrue("no workspace child may be created", baseDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `root symlink to an external directory is rejected and cleanup skips it`() {
        val parent = tmp.newFolder("parent")
        val baseDir = File(parent, "workspaces").apply { mkdirs() }
        val outside = File(parent, "outside").apply { mkdirs() }
        val tempMarker = File(outside, "tmp/keep.txt").apply {
            parentFile?.mkdirs()
            writeText("preserve")
        }
        Files.createSymbolicLink(File(baseDir, "alias").toPath(), outside.toPath())
        val manager = WorkspaceManager(baseDir)

        expectIllegalArgument { manager.workspaceDir("alias") }
        expectIllegalArgument { manager.ensureWorkspace("alias") }
        expectIllegalArgument { manager.deleteWorkspace("alias") }
        manager.cleanupAllTempDirs()

        assertTrue("outside marker must remain", tempMarker.readText() == "preserve")
        assertTrue("symlink must remain untouched", Files.isSymbolicLink(File(baseDir, "alias").toPath()))
    }

    @Test
    fun `cleanup skips rootfs temp symlinks that point outside workspace`() {
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))

        manager.ensureWorkspace("tmp-link")
        val outsideTmp = tmp.newFolder("outside-tmp")
        val tmpMarker = File(outsideTmp, "keep.txt").apply { writeText("preserve") }
        val linuxTmp = File(manager.linuxDir("tmp-link"), "tmp")
        Files.createSymbolicLink(linuxTmp.toPath(), outsideTmp.toPath())

        manager.ensureWorkspace("var-tmp-link")
        val outsideVarTmp = tmp.newFolder("outside-var-tmp")
        val varTmpMarker = File(outsideVarTmp, "keep.txt").apply { writeText("preserve") }
        val varDir = File(manager.linuxDir("var-tmp-link"), "var").apply { mkdirs() }
        val linuxVarTmp = File(varDir, "tmp")
        Files.createSymbolicLink(linuxVarTmp.toPath(), outsideVarTmp.toPath())

        manager.ensureWorkspace("var-parent-link")
        val outsideVar = tmp.newFolder("outside-var")
        val outsideNestedTmp = File(outsideVar, "tmp").apply { mkdirs() }
        val nestedTmpMarker = File(outsideNestedTmp, "keep.txt").apply { writeText("preserve") }
        val linuxVar = File(manager.linuxDir("var-parent-link"), "var")
        Files.createSymbolicLink(linuxVar.toPath(), outsideVar.toPath())

        manager.ensureWorkspace("linux-root-link")
        val outsideLinux = tmp.newFolder("outside-linux")
        val outsideLinuxTmp = File(outsideLinux, "tmp").apply { mkdirs() }
        val linuxRootMarker = File(outsideLinuxTmp, "keep.txt").apply { writeText("preserve") }
        val linuxRoot = manager.linuxDir("linux-root-link")
        assertTrue("created linux directory must be removable", linuxRoot.delete())
        Files.createSymbolicLink(linuxRoot.toPath(), outsideLinux.toPath())

        manager.cleanupAllTempDirs()

        listOf(tmpMarker, varTmpMarker, nestedTmpMarker, linuxRootMarker).forEach {
            assertTrue("external marker must remain: ${it.path}", it.readText() == "preserve")
        }
        listOf(linuxTmp, linuxVarTmp, linuxVar, linuxRoot).forEach {
            assertTrue("workspace symlink must remain: ${it.path}", Files.isSymbolicLink(it.toPath()))
        }
    }

    @Test
    fun `subdirectory symlinks are rejected and temp cleanup skips the link`() {
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))
        manager.ensureWorkspace("ws")
        val outside = tmp.newFolder("outside-sub")
        val marker = File(outside, "keep.txt").apply { writeText("preserve") }
        // files/linux/tmp 任一子目录换成指向区外的软链，操作入口都必须拒绝。
        listOf("files", "linux", "tmp").forEach { name ->
            val sub = File(manager.workspaceDir("ws"), name)
            assertTrue(sub.delete())
            Files.createSymbolicLink(sub.toPath(), outside.toPath())
            expectIllegalArgument { manager.ensureWorkspace("ws") }
            when (name) {
                "files" -> expectIllegalArgument { manager.filesDir("ws") }
                "linux" -> {
                    expectIllegalArgument { manager.linuxDir("ws") }
                    // 探测入口按「没有」处理，不抛错中断列表类调用。
                    assertTrue(!manager.hasRootfs("ws"))
                    assertTrue(manager.readDistroInfo("ws") == null)
                }
                else -> expectIllegalArgument { manager.tempDir("ws") }
            }
            assertTrue("outside marker must remain", marker.readText() == "preserve")
            if (name == "tmp") {
                // 临时目录本身是软链时跳过清理：链接与区外内容都不动。
                manager.cleanupAllTempDirs()
                assertTrue(Files.isSymbolicLink(sub.toPath()))
                assertTrue(marker.readText() == "preserve")
            } else {
                assertTrue(sub.delete())
                assertTrue(sub.mkdirs())
            }
        }
    }

    @Test
    fun `ordinary dotted identifiers remain valid`() {
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))
        assertEquals(".cache", manager.workspaceDir(".cache").name)
        assertEquals("root..backup", manager.workspaceDir("root..backup").name)
    }

    @Test
    fun `tmp blocked by ordinary file is moved aside and workspace initializes`() {
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))
        val dir = manager.ensureWorkspace("ws-tmp-file")
        // 模拟 shell 在工作区根 touch tmp：删目录后放普通文件占位。
        assertTrue(File(dir, "tmp").delete())
        File(dir, "tmp").writeText("blocking")
        manager.ensureWorkspace("ws-tmp-file")
        assertTrue(File(dir, "tmp").isDirectory)
        val aside = dir.listFiles().orEmpty().filter { it.name.startsWith("tmp.blocked-") }
        assertEquals(1, aside.size)
        assertEquals("blocking", aside.single().readText())
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
