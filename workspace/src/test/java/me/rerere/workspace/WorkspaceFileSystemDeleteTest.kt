package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

/**
 * [WorkspaceFileSystem.delete] 入口的软链语义（只删链接本身）与
 * [deleteRecursivelyNoFollow] 的删除容错：权限被收紧的目录不再让整棵树夭折；
 * 单个条目失败记下来继续遍历，最后如实返回 false。
 *
 * 注意：root 不受权限位限制，mode 000 的端到端删除在 root 下仍走正常路径；
 * 失败分支由直接调用 [DeleteTreeVisitor.visitFileFailed] 的用例覆盖，
 * 非 root 环境下同一用例走真实失败路径。
 */
class WorkspaceFileSystemDeleteTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `deletes nested tree and keeps symlink targets intact`() {
        val root = tempFolder.newFolder("workspace")
        val sub = File(root, "sub").apply { mkdirs() }
        File(sub, "a.txt").writeText("a")
        File(root, "top.txt").writeText("top")
        val targetDir = tempFolder.newFolder("target")
        File(targetDir, "keep.txt").writeText("keep")
        Files.createSymbolicLink(File(root, "linkdir").toPath(), targetDir.toPath())
        Files.createSymbolicLink(File(root, "link.txt").toPath(), Paths.get("top.txt"))

        assertTrue(deleteRecursivelyNoFollow(root))
        assertFalse(root.exists())
        // 目录软链只删链接本身，不删目标内容
        assertTrue(File(targetDir, "keep.txt").exists())
    }

    @Test
    fun `deleting missing path succeeds`() {
        assertTrue(deleteRecursivelyNoFollow(File(tempFolder.root, "missing")))
    }

    @Test
    fun `deleting top level directory symlink removes only the link`() {
        val targetDir = tempFolder.newFolder("target")
        File(targetDir, "keep.txt").writeText("keep")
        val link = File(tempFolder.root, "link")
        Files.createSymbolicLink(link.toPath(), targetDir.toPath())

        assertTrue(deleteRecursivelyNoFollow(link))
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(targetDir, "keep.txt").readText())
    }

    @Test
    fun `deletes tree with unreadable directory`() {
        val root = tempFolder.newFolder("workspace")
        val locked = File(root, "locked").apply { mkdirs() }
        File(locked, "inside.txt").writeText("x")
        File(root, "top.txt").writeText("top")
        locked.setReadable(false, false)
        locked.setWritable(false, false)
        locked.setExecutable(false, false)

        assertTrue(deleteRecursivelyNoFollow(root))
        assertFalse(root.exists())
    }

    @Test
    fun `visitFileFailed retries unreadable directory and returns continue`() {
        val root = tempFolder.newFolder("workspace")
        val locked = File(root, "locked").apply { mkdirs() }
        File(locked, "inside.txt").writeText("x")
        locked.setReadable(false, false)
        locked.setWritable(false, false)
        locked.setExecutable(false, false)

        val visitor = DeleteTreeVisitor()
        val result = visitor.visitFileFailed(
            locked.toPath(),
            IOException("simulated access failure"),
        )
        assertEquals(FileVisitResult.CONTINUE, result)
        assertFalse(visitor.failed)
        assertFalse(locked.exists())
        assertTrue(root.exists())
    }

    @Test
    fun `visitFileFailed records failure and continues when retry cannot fix it`() {
        // 名字超过文件系统上限的路径：连判定类型都失败，重试删不掉，记失败但不抛异常。
        val missing = File(tempFolder.root, "x".repeat(300))
        val visitor = DeleteTreeVisitor()
        val result = visitor.visitFileFailed(
            missing.toPath(),
            IOException("simulated access failure"),
        )
        assertEquals(FileVisitResult.CONTINUE, result)
        assertTrue(visitor.failed)
    }

    @Test
    fun `visitFileFailed does not retry the same directory twice`() {
        // 重试也删不掉的目录：第二次访问只记账，不再递归重试（否则同一路径会一直递归）。
        val dir = tempFolder.newFolder("retried")
        File(dir, "child.txt").writeText("x")
        val visitor = DeleteTreeVisitor()
        visitor.retriedDirs.add(dir.toPath())

        val result = visitor.visitFileFailed(dir.toPath(), IOException("simulated access failure"))

        assertEquals(FileVisitResult.CONTINUE, result)
        assertTrue(visitor.failed)
        // 没有再次重试：子树原样留在磁盘上
        assertTrue(File(dir, "child.txt").exists())
    }

    @Test
    fun `postVisitDirectory records failure and continues on non-empty directory`() {
        val dir = tempFolder.newFolder("busy")
        File(dir, "child.txt").writeText("x")

        val visitor = DeleteTreeVisitor()
        val result = visitor.postVisitDirectory(dir.toPath(), null)
        assertEquals(FileVisitResult.CONTINUE, result)
        assertTrue(visitor.failed)
        assertTrue(dir.exists())
    }

    @Test
    fun `postVisitDirectory still tries to delete when child failed`() {
        val dir = tempFolder.newFolder("empty")

        val visitor = DeleteTreeVisitor()
        val result = visitor.postVisitDirectory(
            dir.toPath(),
            IOException("simulated child failure"),
        )
        assertEquals(FileVisitResult.CONTINUE, result)
        assertTrue(visitor.failed)
        assertFalse(dir.exists())
    }

    @Test
    fun `delete entry removes directory symlink itself and keeps target contents`() {
        val root = tempFolder.newFolder("workspace")
        val real = File(root, "real").apply { mkdirs() }
        File(real, "keep.txt").writeText("keep")
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), real.toPath())

        assertTrue(WorkspaceFileSystem().delete(root, "alias", recursive = true))
        assertFalse(Files.exists(alias.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(real, "keep.txt").readText())
    }

    @Test
    fun `delete entry removes file symlink itself and keeps target file`() {
        val root = tempFolder.newFolder("workspace")
        val real = File(root, "real.txt").apply { writeText("keep") }
        val alias = File(root, "alias.txt")
        Files.createSymbolicLink(alias.toPath(), real.toPath())

        assertTrue(WorkspaceFileSystem().delete(root, "alias.txt"))
        assertFalse(Files.exists(alias.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", real.readText())
    }

    @Test
    fun `delete entry removes broken symlink`() {
        val root = tempFolder.newFolder("workspace")
        val alias = File(root, "dangling")
        Files.createSymbolicLink(alias.toPath(), File(root, "missing").toPath())

        assertTrue(WorkspaceFileSystem().delete(root, "dangling"))
        assertFalse(Files.exists(alias.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `delete entry removes symlink pointing outside root and keeps outside contents`() {
        val root = tempFolder.newFolder("workspace")
        val outside = tempFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), outside.toPath())

        assertTrue(WorkspaceFileSystem().delete(root, "alias"))
        assertFalse(Files.exists(alias.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(outside, "keep.txt").readText())
    }

    @Test
    fun `delete entry still deletes plain directory recursively`() {
        val root = tempFolder.newFolder("workspace")
        val tree = File(root, "tree").apply { mkdirs() }
        val nested = File(tree, "nested").apply { mkdirs() }
        File(nested, "a.txt").writeText("a")
        File(tree, "b.txt").writeText("b")

        assertTrue(WorkspaceFileSystem().delete(root, "tree", recursive = true))
        assertFalse(tree.exists())
        assertTrue(root.exists())
    }

    @Test
    fun `delete entry keeps nested symlink targets when deleting a tree`() {
        val root = tempFolder.newFolder("workspace")
        val real = File(root, "real").apply { mkdirs() }
        File(real, "keep.txt").writeText("keep")
        val tree = File(root, "tree").apply { mkdirs() }
        File(tree, "own.txt").writeText("own")
        Files.createSymbolicLink(File(tree, "alias").toPath(), real.toPath())
        Files.createSymbolicLink(File(tree, "alias.txt").toPath(), File(real, "keep.txt").toPath())

        assertTrue(WorkspaceFileSystem().delete(root, "tree", recursive = true))
        assertFalse(tree.exists())
        assertEquals("keep", File(real, "keep.txt").readText())
    }

    @Test
    fun `delete entry refuses paths that resolve to the root itself`() {
        val root = tempFolder.newFolder("workspace")
        File(root, "keep.txt").writeText("keep")
        File(root, "sub").mkdirs()

        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceFileSystem().delete(root, "sub/..", recursive = true)
        }
        assertTrue(File(root, "keep.txt").exists())
    }

    @Test
    fun `delete entry refuses deleting through a parent symlink to outside`() {
        val root = tempFolder.newFolder("workspace")
        val outside = tempFolder.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        Files.createSymbolicLink(File(root, "alias").toPath(), outside.toPath())

        assertThrows(IllegalArgumentException::class.java) {
            WorkspaceFileSystem().delete(root, "alias/keep.txt")
        }
        assertEquals("keep", File(outside, "keep.txt").readText())
    }
}
