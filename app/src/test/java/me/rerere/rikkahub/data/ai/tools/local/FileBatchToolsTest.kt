package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** JSON-escape a path before embedding it in a hand-written JSON literal:
 *  Windows absolute paths contain backslashes, which are illegal JSON escapes. */
private fun jp(path: String): String = path.replace("\\", "\\\\")

class FileBatchToolsTest {

    /** The path guard canonicalises paths and matches POSIX prefixes (`/system`, `/proc`, …),
     *  which cannot hold on a non-POSIX host (Windows). Skip those assertions off-POSIX; the
     *  suite runs in full on Android / Linux CI. */
    private fun assumePosix() = org.junit.Assume.assumeTrue(
        "POSIX path semantics required for canonical-path prefix checks",
        java.io.File.separatorChar == '/',
    )

    @get:Rule
    val tmp = TemporaryFolder()

    private fun invoke(tool: Tool, args: String): JsonObject {
        val text = runBlocking {
            (tool.execute(Json.parseToJsonElement(args)) as List<*>)
                .filterIsInstance<UIMessagePart.Text>()
                .first().text
        }
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.success() = this["success"]?.jsonPrimitive?.intOrNull
    private fun JsonObject.failedPaths() =
        this["failed"]?.jsonArray?.map { it.jsonObject["path"]?.jsonPrimitive?.content }

    // ---------- batch_copy ----------

    @Test fun `batch_copy copies an explicit list`() {
        val a = tmp.newFile("a.txt").apply { writeText("A") }
        val b = tmp.newFile("b.txt").apply { writeText("B") }
        val dst = tmp.newFolder("out")
        val res = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(2, res.success())
        assertTrue(res.failedPaths()!!.isEmpty())
        assertTrue(File(dst, "a.txt").exists())
        assertTrue(File(dst, "b.txt").exists())
    }

    @Test fun `batch_copy resolves a glob pattern`() {
        tmp.newFile("one.log").writeText("1")
        tmp.newFile("two.log").writeText("2")
        tmp.newFile("keep.txt").writeText("k")
        val dst = tmp.newFolder("logs")
        val res = invoke(
            batchCopyTool(),
            """{"root":"${jp(tmp.root.absolutePath)}","pattern":"*.log","dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(2, res.success())
        assertTrue(File(dst, "one.log").exists())
        assertFalse(File(dst, "keep.txt").exists())
    }

    @Test fun `batch_copy reports a missing source as failed without aborting`() {
        val a = tmp.newFile("real.txt").apply { writeText("R") }
        val dst = tmp.newFolder("out2")
        val res = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(tmp.root.absolutePath)}/ghost.txt"],"dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(1, res.success())
        assertEquals(listOf("${tmp.root.absolutePath}/ghost.txt"), res.failedPaths())
    }

    @Test fun `batch_copy blocks a system path inside the batch`() {
        assumePosix()
        val a = tmp.newFile("ok.txt").apply { writeText("O") }
        val dst = tmp.newFolder("out3")
        val res = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}","/system/build.prop"],"dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(1, res.success())
        assertEquals(listOf("/system/build.prop"), res.failedPaths())
    }

    @Test fun `batch_copy rejects a system dst_dir`() {
        assumePosix()
        val res = invoke(batchCopyTool(), """{"paths":["/x"],"dst_dir":"/system/out"}""")
        assertEquals("bad_request", res["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `batch_copy requires paths or root+pattern`() {
        val dst = tmp.newFolder("out4")
        val res = invoke(batchCopyTool(), """{"dst_dir":"${jp(dst.absolutePath)}"}""")
        assertEquals("bad_request", res["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ---------- batch_move ----------

    @Test fun `batch_move moves files and leaves none behind`() {
        val a = tmp.newFile("m1.txt").apply { writeText("1") }
        val b = tmp.newFile("m2.txt").apply { writeText("2") }
        val dst = tmp.newFolder("moved")
        val res = invoke(
            batchMoveTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(2, res.success())
        assertFalse(a.exists())
        assertTrue(File(dst, "m1.txt").exists())
    }

    @Test fun `batch_move respects overwrite=false`() {
        val a = tmp.newFile("dup.txt").apply { writeText("new") }
        val dst = tmp.newFolder("dest")
        File(dst, "dup.txt").writeText("old")
        val res = invoke(
            batchMoveTool(),
            """{"paths":["${jp(a.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(0, res.success())
        assertEquals(listOf(a.absolutePath), res.failedPaths())
        assertEquals("old", File(dst, "dup.txt").readText())
    }

    @Test fun `batch_move overwrite=true swaps in new content without temp leftovers`() {
        // Regression: the old path deleted the target up front, risking loss on a failed
        // move. The swap must replace content, remove src, and leave no temp siblings.
        val a = tmp.newFile("ow.txt").apply { writeText("new") }
        val dst = tmp.newFolder("owdest")
        File(dst, "ow.txt").writeText("old")
        val res = invoke(
            batchMoveTool(),
            """{"paths":["${jp(a.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}","overwrite":true}""",
        )
        assertEquals(1, res.success())
        assertFalse(a.exists())
        assertEquals("new", File(dst, "ow.txt").readText())
        assertFalse(dst.listFiles().orEmpty().any { it.name.contains(".rkmv-") })
    }

    @Test fun `batch_move overwrite copy failure restores original target and removes temp`() {
        // Branch where the old target was already moved aside and the source
        // rename fails, so the copy step runs and throws mid-copy.
        val src = tmp.newFile("swap.txt").apply { writeText("new") }
        val dst = tmp.newFolder("swapdest")
        File(dst, "swap.txt").writeText("old")
        val error = batchMoveOne(
            path = src.absolutePath,
            destination = dst,
            overwrite = true,
            copyTree = { _, temp ->
                temp.writeText("partial")
                throw IOException("synthetic copy failure")
            },
            rename = { from, to ->
                if (from == src) false else from.renameTo(to)
            },
        )
        assertEquals("synthetic copy failure", error.error)
        assertEquals(emptyList<String>(), error.residuals)
        assertEquals("old", File(dst, "swap.txt").readText())
        assertEquals("new", src.readText())
        assertFalse(dst.listFiles().orEmpty().any { it.name.contains(".rkmv-") })
    }

    @Test fun `batch_move overwrite copy failure before backup removes temp and keeps target`() {
        // Branch where the old target cannot be moved aside first, so the
        // copy to a temp runs while the original target is still in place.
        val src = tmp.newFile("late.txt").apply { writeText("new") }
        val dst = tmp.newFolder("latedest")
        val target = File(dst, "late.txt").apply { writeText("old") }
        val error = batchMoveOne(
            path = src.absolutePath,
            destination = dst,
            overwrite = true,
            copyTree = { _, temp ->
                temp.writeText("partial")
                throw IOException("synthetic copy failure")
            },
            rename = { from, to ->
                if (from == target) false else from.renameTo(to)
            },
        )
        assertEquals("synthetic copy failure", error.error)
        assertEquals("old", target.readText())
        assertEquals("new", src.readText())
        assertFalse(dst.listFiles().orEmpty().any { it.name.contains(".rkmv-") })
    }

    @Test fun `batch_move staging cleanup failure reports residual path`() {
        // Copy fails and removing the partial temp also fails: the
        // leftover staging path must be reported, not only logged.
        val src = tmp.newFile("resid.txt").apply { writeText("new") }
        val dst = tmp.newFolder("residdest")
        File(dst, "resid.txt").writeText("old")
        val outcome = batchMoveOne(
            path = src.absolutePath,
            destination = dst,
            overwrite = true,
            copyTree = { _, temp ->
                temp.writeText("partial")
                throw IOException("synthetic copy failure")
            },
            rename = { from, to -> if (from == src) false else from.renameTo(to) },
            deleteTree = { false },
        )
        assertEquals("synthetic copy failure", outcome.error)
        assertEquals(1, outcome.residuals.size)
        assertTrue(outcome.residuals.single().contains(".rkmv-new-"))
        assertEquals("old", File(dst, "resid.txt").readText())
    }

    @Test fun `batch_move new-target staging cleanup failure reports residual path`() {
        // No existing target: rename fails, copy to the target fails, and
        // the partial target cannot be removed. Its path must reach residuals.
        val src = tmp.newFile("newtarget.txt").apply { writeText("new") }
        val dst = tmp.newFolder("newtargetdest")
        val outcome = batchMoveOne(
            path = src.absolutePath,
            destination = dst,
            overwrite = false,
            copyTree = { _, temp ->
                temp.writeText("partial")
                throw IOException("synthetic copy failure")
            },
            rename = { _, _ -> false },
            deleteTree = { false },
        )
        assertEquals("synthetic copy failure", outcome.error)
        assertEquals(listOf(File(dst, "newtarget.txt").absolutePath), outcome.residuals)
        assertEquals("new", src.readText())
    }

    @Test fun `batch_move late-backup staging cleanup failure reports residual path`() {
        // Existing target cannot be moved aside first: copy to temp fails,
        // and temp cleanup also fails. The staging path must reach residuals.
        val src = tmp.newFile("latebackup.txt").apply { writeText("new") }
        val dst = tmp.newFolder("latebackupdest")
        val target = File(dst, "latebackup.txt").apply { writeText("old") }
        val outcome = batchMoveOne(
            path = src.absolutePath,
            destination = dst,
            overwrite = true,
            copyTree = { _, temp ->
                temp.writeText("partial")
                throw IOException("synthetic copy failure")
            },
            rename = { from, _ -> from != target },
            deleteTree = { false },
        )
        assertEquals("synthetic copy failure", outcome.error)
        assertEquals(1, outcome.residuals.size)
        assertTrue(outcome.residuals.single().contains(".rkmv-new-"))
        assertEquals("old", target.readText())
        assertEquals("new", src.readText())
    }

    @Test fun `batch_move backup cleanup failure reports residual on success`() {
        val src = tmp.newFile("bk.txt").apply { writeText("new") }
        val dst = tmp.newFolder("bkdest")
        File(dst, "bk.txt").writeText("old")
        val outcome = batchMoveOne(
            path = src.absolutePath,
            destination = dst,
            overwrite = true,
            deleteTree = { false },
        )
        assertEquals(null, outcome.error)
        assertEquals("new", File(dst, "bk.txt").readText())
        assertEquals(1, outcome.residuals.size)
        assertTrue(outcome.residuals.single().contains(".rkmv-old-"))
    }

    // ---------- batch_delete ----------

    @Test fun `batch_delete removes an explicit list`() {
        val a = tmp.newFile("d1.txt")
        val b = tmp.newFile("d2.txt")
        val res = invoke(
            batchDeleteTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}"]}""",
        )
        assertEquals(2, res.success())
        assertFalse(a.exists())
        assertFalse(b.exists())
    }

    @Test fun `batch_delete fails a non-empty directory without recursive`() {
        val dir = tmp.newFolder("full")
        File(dir, "child.txt").writeText("c")
        val res = invoke(batchDeleteTool(), """{"paths":["${jp(dir.absolutePath)}"]}""")
        assertEquals(0, res.success())
        assertEquals(listOf(dir.absolutePath), res.failedPaths())
        assertTrue(dir.exists())
    }

    @Test fun `batch_delete clears a non-empty directory with recursive`() {
        val dir = tmp.newFolder("full2")
        File(dir, "child.txt").writeText("c")
        val res = invoke(
            batchDeleteTool(),
            """{"paths":["${jp(dir.absolutePath)}"],"recursive":true}""",
        )
        assertEquals(1, res.success())
        assertFalse(dir.exists())
    }

    @Test fun `batch_delete removes symlinks themselves and keeps target contents`() {
        assumePosix()
        val real = tmp.newFolder("real")
        File(real, "keep.txt").writeText("keep")
        val alias = File(tmp.root, "alias")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), real.toPath())
        val dangling = File(tmp.root, "dangling")
        java.nio.file.Files.createSymbolicLink(dangling.toPath(), File(tmp.root, "missing").toPath())
        val res = invoke(
            batchDeleteTool(),
            """{"paths":["${jp(alias.absolutePath)}","${jp(dangling.absolutePath)}"]}""",
        )
        assertEquals(2, res.success())
        assertFalse(java.nio.file.Files.exists(alias.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(java.nio.file.Files.exists(dangling.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(real, "keep.txt").readText())
    }

    @Test fun `batch_delete recursive blocks app sandbox ancestor before preview`() {
        assumePosix()
        val appRoot = "/data/data/${BuildConfig.APPLICATION_ID}"
        val res = invoke(
            batchDeleteTool(),
            """{"paths":["$appRoot"],"recursive":true,"dry_run":true}""",
        )
        assertEquals(0, res.success())
        assertEquals(listOf(appRoot), res.failedPaths())
        assertTrue(res["preview"]?.jsonArray?.isEmpty() == true)
    }

    @Test fun `batch_delete blocks a system path`() {
        assumePosix()
        val res = invoke(batchDeleteTool(), """{"paths":["/system/x","/proc/1"]}""")
        assertEquals(0, res.success())
        assertEquals(2, res.failedPaths()!!.size)
    }

    // ---------- dry_run / collision / invalid entries / total ----------

    @Test fun `batch_copy dry_run previews without copying`() {
        val a = tmp.newFile("p1.txt").apply { writeText("1") }
        val dst = tmp.newFolder("preview-out")
        val res = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}","dry_run":true}""",
        )
        assertEquals(1, res.success())
        assertEquals(1, res["total"]?.jsonPrimitive?.intOrNull)
        assertEquals("true", res["dry_run"]?.jsonPrimitive?.content)
        assertEquals(1, res["preview"]?.jsonArray?.size)
        assertFalse(File(dst, "p1.txt").exists())
        assertTrue(a.exists())
    }

    @Test fun `batch_move dry_run previews without moving`() {
        val a = tmp.newFile("p2.txt").apply { writeText("2") }
        val dst = tmp.newFolder("preview-moved")
        val res = invoke(
            batchMoveTool(),
            """{"paths":["${jp(a.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}","dry_run":true}""",
        )
        assertEquals(1, res.success())
        assertEquals(1, res["total"]?.jsonPrimitive?.intOrNull)
        assertTrue(a.exists())
        assertFalse(File(dst, "p2.txt").exists())
    }

    @Test fun `batch same-name collision is prechecked and reported`() {
        val dirA = tmp.newFolder("col-a")
        val dirB = tmp.newFolder("col-b")
        val a = File(dirA, "same.txt").apply { writeText("A") }
        val b = File(dirB, "same.txt").apply { writeText("B") }
        val dst = tmp.newFolder("col-out")
        val dry = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}","dry_run":true}""",
        )
        assertEquals(1, dry.success())
        assertEquals(2, dry["total"]?.jsonPrimitive?.intOrNull)
        assertEquals(listOf(b.absolutePath), dry.failedPaths())
        assertTrue(
            dry["failed"]!!.jsonArray[0].jsonObject["error"]!!
                .jsonPrimitive.content.contains("name_collision")
        )
        assertFalse(File(dst, "same.txt").exists())

        val real = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}"],"dst_dir":"${jp(dst.absolutePath)}","overwrite":true}""",
        )
        assertEquals(1, real.success())
        assertEquals(listOf(b.absolutePath), real.failedPaths())
        // First source wins deterministically; the collision never silently overwrites.
        assertEquals("A", File(dst, "same.txt").readText())
    }

    @Test fun `batch invalid entries land in failed and total adds up`() {
        val a = tmp.newFile("valid.txt").apply { writeText("V") }
        val dst = tmp.newFolder("invalid-out")
        val res = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}",42,""],"dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals(1, res.success())
        assertEquals(3, res["total"]?.jsonPrimitive?.intOrNull)
        assertEquals(2, res.failedPaths()!!.size)
        assertTrue(File(dst, "valid.txt").exists())
    }

    @Test fun `batch paths plus root pattern is rejected`() {
        val a = tmp.newFile("both.txt").apply { writeText("B") }
        val dst = tmp.newFolder("both-out")
        val res = invoke(
            batchCopyTool(),
            """{"paths":["${jp(a.absolutePath)}"],"root":"${jp(tmp.root.absolutePath)}","pattern":"*.txt","dst_dir":"${jp(dst.absolutePath)}"}""",
        )
        assertEquals("bad_request", res["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertTrue(
            res["message"]?.jsonPrimitive?.content.orEmpty().contains("not both")
        )
        assertFalse(File(dst, "both.txt").exists())
    }

    @Test fun `batch_delete invalid entries and total are reported`() {
        val a = tmp.newFile("del-valid.txt").apply { writeText("V") }
        val res = invoke(
            batchDeleteTool(),
            """{"paths":["${jp(a.absolutePath)}",null],"dry_run":true}""",
        )
        assertEquals(1, res.success())
        assertEquals(2, res["total"]?.jsonPrimitive?.intOrNull)
        assertEquals(1, res.failedPaths()!!.size)
        assertTrue(a.exists())
    }

    @Test fun `batch descriptions carry example prefer and dry run guidance`() {
        listOf(batchCopyTool(), batchMoveTool(), batchDeleteTool()).forEach { tool ->
            assertTrue("${tool.name} needs Example:", tool.description.contains("Example:"))
            assertTrue("${tool.name} needs Prefer", tool.description.contains("Prefer batch_"))
            assertTrue(
                "${tool.name} needs device suffix",
                tool.description.contains("Device files only"),
            )
        }
        assertTrue(batchDeleteTool().description.contains("dry_run=true first"))
    }
}
