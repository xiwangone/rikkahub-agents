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
    fun `ordinary dotted identifiers remain valid`() {
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))
        assertEquals(".cache", manager.workspaceDir(".cache").name)
        assertEquals("root..backup", manager.workspaceDir("root..backup").name)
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
