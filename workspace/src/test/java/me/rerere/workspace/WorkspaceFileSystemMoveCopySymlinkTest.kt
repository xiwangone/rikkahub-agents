package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

/**
 * [WorkspaceFileSystem.move] / [WorkspaceFileSystem.copy] 与
 * [copyRecursivelyNoFollow] 的软链语义：源与目标按末级字面分量定位，
 * 移动软链移链接本身，复制软链明确拒绝，覆盖软链只替换链接本身，
 * 任何情况下都不动链接目标内容。
 */
class WorkspaceFileSystemMoveCopySymlinkTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun existsNoFollow(file: File): Boolean =
        Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    @Test
    fun `move file symlink moves the link itself and keeps target`() {
        val root = tempFolder.newFolder("workspace")
        val real = File(root, "real.txt").apply { writeText("keep") }
        val alias = File(root, "alias.txt")
        Files.createSymbolicLink(alias.toPath(), Paths.get("real.txt"))

        val entry = WorkspaceFileSystem().move(root, "alias.txt", "moved.txt")

        assertFalse(existsNoFollow(alias))
        val moved = File(root, "moved.txt")
        assertTrue(Files.isSymbolicLink(moved.toPath()))
        assertEquals(Paths.get("real.txt"), Files.readSymbolicLink(moved.toPath()))
        assertEquals("keep", real.readText())
        assertTrue(entry.isSymlink)
        assertEquals("moved.txt", entry.path)
    }

    @Test
    fun `move directory symlink pointing outside keeps outside contents`() {
        val root = tempFolder.newFolder("workspace")
        val outside = tempFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), outside.toPath())

        WorkspaceFileSystem().move(root, "alias", "moved")

        assertFalse(existsNoFollow(alias))
        assertTrue(Files.isSymbolicLink(File(root, "moved").toPath()))
        assertEquals("keep", File(outside, "keep.txt").readText())
    }

    @Test
    fun `move broken symlink works`() {
        val root = tempFolder.newFolder("workspace")
        val alias = File(root, "dangling")
        Files.createSymbolicLink(alias.toPath(), Paths.get("missing.txt"))

        WorkspaceFileSystem().move(root, "dangling", "moved")

        assertFalse(existsNoFollow(alias))
        assertTrue(Files.isSymbolicLink(File(root, "moved").toPath()))
    }

    @Test
    fun `move onto existing symlink replaces link only and keeps its target`() {
        val root = tempFolder.newFolder("workspace")
        val keep = File(root, "keep.txt").apply { writeText("keep") }
        val alias = File(root, "alias.txt")
        Files.createSymbolicLink(alias.toPath(), keep.toPath())
        File(root, "src.txt").writeText("src")

        WorkspaceFileSystem().move(root, "src.txt", "alias.txt", overwrite = true)

        assertFalse(Files.isSymbolicLink(alias.toPath()))
        assertEquals("src", alias.readText())
        assertEquals("keep", keep.readText())
    }

    @Test
    fun `move refuses moving through a parent symlink to outside`() {
        val root = tempFolder.newFolder("workspace")
        val outside = tempFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        Files.createSymbolicLink(File(root, "alias").toPath(), outside.toPath())

        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceFileSystem().move(root, "alias/keep.txt", "moved.txt")
        }
        assertEquals("keep", File(outside, "keep.txt").readText())
    }

    @Test
    fun `copy top level symlink is refused and target content is not copied`() {
        val root = tempFolder.newFolder("workspace")
        val real = File(root, "real.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(root, "alias.txt").toPath(), real.toPath())

        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceFileSystem().copy(root, "alias.txt", "copied.txt")
        }
        assertFalse(existsNoFollow(File(root, "copied.txt")))
        assertEquals("keep", real.readText())
    }

    @Test
    fun `copy tree with nested symlink is refused and partial target removed`() {
        val root = tempFolder.newFolder("workspace")
        val outside = tempFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        val tree = File(root, "tree").apply { mkdirs() }
        File(tree, "own.txt").writeText("own")
        Files.createSymbolicLink(File(tree, "alias").toPath(), outside.toPath())

        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceFileSystem().copy(root, "tree", "copied")
        }
        assertFalse(existsNoFollow(File(root, "copied")))
        assertEquals("keep", File(outside, "keep.txt").readText())
    }

    @Test
    fun `copy onto existing symlink replaces link only and keeps its target`() {
        val root = tempFolder.newFolder("workspace")
        val keep = File(root, "keep.txt").apply { writeText("keep") }
        val alias = File(root, "alias.txt")
        Files.createSymbolicLink(alias.toPath(), keep.toPath())
        File(root, "src.txt").writeText("src")

        WorkspaceFileSystem().copy(root, "src.txt", "alias.txt", overwrite = true)

        assertFalse(Files.isSymbolicLink(alias.toPath()))
        assertEquals("src", alias.readText())
        assertEquals("keep", keep.readText())
        assertEquals("src", File(root, "src.txt").readText())
    }

    @Test
    fun `move and copy plain tree still work`() {
        val root = tempFolder.newFolder("workspace")
        val tree = File(root, "tree").apply { mkdirs() }
        File(tree, "a.txt").writeText("a")
        File(tree, "sub").mkdirs()
        File(tree, "sub/b.txt").writeText("b")

        WorkspaceFileSystem().copy(root, "tree", "copied")
        assertEquals("a", File(root, "copied/a.txt").readText())
        assertEquals("b", File(root, "copied/sub/b.txt").readText())

        WorkspaceFileSystem().move(root, "tree", "moved")
        assertFalse(existsNoFollow(tree))
        assertEquals("a", File(root, "moved/a.txt").readText())
    }

    @Test
    fun `copyRecursivelyNoFollow copies plain tree and refuses nested symlink`() {
        val root = tempFolder.newFolder("workspace")
        val tree = File(root, "tree").apply { mkdirs() }
        File(tree, "a.txt").writeText("a")

        copyRecursivelyNoFollow(tree, File(root, "copied"))
        assertEquals("a", File(root, "copied/a.txt").readText())

        val outside = tempFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        Files.createSymbolicLink(File(tree, "alias").toPath(), outside.toPath())
        assertThrows(IllegalArgumentException::class.java) {
            copyRecursivelyNoFollow(tree, File(root, "copied2"))
        }
        assertEquals("keep", File(outside, "keep.txt").readText())
    }
}
