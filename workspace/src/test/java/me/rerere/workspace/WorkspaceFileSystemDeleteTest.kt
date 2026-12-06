package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Paths

/**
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
}
