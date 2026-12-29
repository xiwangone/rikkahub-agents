package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileAuditToolsTest {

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

    private fun jp(path: String): String = path.replace("\\", "\\\\")

    @Test
    fun `storage audit reports categories largest and orphans`() {
        val filesDir = tmp.newFolder("files")
        val upload = File(filesDir, "upload").apply { mkdirs() }
        File(upload, "kept.bin").writeBytes(ByteArray(100))
        File(upload, "orphan.bin").writeBytes(ByteArray(300))
        File(filesDir, "avatars").apply { mkdirs() }
        File(filesDir, "avatars/a.png").writeBytes(ByteArray(50))
        File(filesDir, "databases").apply { mkdirs() }
        File(filesDir, "databases/secret.db").writeBytes(ByteArray(999))

        val audit = buildStorageAudit(
            filesDir = filesDir,
            topN = 10,
            nowMs = System.currentTimeMillis(),
            managedPaths = setOf("upload/kept.bin"),
        )
        assertEquals(450L, audit["total_bytes"]?.jsonPrimitive?.content?.toLong())
        val categories = audit["categories"]?.jsonArray
            ?.associate {
                it.jsonObject["category"]?.jsonPrimitive?.content to
                    it.jsonObject["bytes"]?.jsonPrimitive?.content?.toLong()
            }
        assertEquals(400L, categories?.get("upload"))
        assertEquals(50L, categories?.get("avatars"))
        val largest = audit["largest_files"]?.jsonArray?.first()?.jsonObject
        assertTrue(largest?.get("path")?.jsonPrimitive?.content?.endsWith("orphan.bin") == true)
        val orphans = audit["upload_orphans"]?.jsonObject
        assertEquals(1, orphans?.get("files")?.jsonPrimitive?.content?.toInt())
        assertEquals(300L, orphans?.get("bytes")?.jsonPrimitive?.content?.toLong())
        assertEquals(
            "/upload/orphan.bin",
            orphans?.get("sample_paths")?.jsonArray?.first()?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `batch_read reads many and reports per file errors`() {
        val a = tmp.newFile("a.txt").apply { writeText("alpha") }
        val b = tmp.newFile("b.bin").apply { writeBytes(ByteArray(64) { 0 }) }
        val missing = File(tmp.root, "missing.txt")
        val res = invoke(
            batchReadTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}","${jp(missing.absolutePath)}"]}""",
        )
        val results = res["results"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        assertEquals(3, results.size)
        assertEquals("alpha", results[0]["content"]?.jsonPrimitive?.content)
        assertEquals("true", results[1]["binary"]?.jsonPrimitive?.content)
        assertEquals("not_found", results[2]["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `batch_read rejects too many paths`() {
        val paths = (1..21).joinToString(",") { "\"/tmp/f$it.txt\"" }
        val res = invoke(batchReadTool(), """{"paths":[$paths]}""")
        assertTrue(res.toString().contains("too_many_paths"))
    }

    @Test
    fun `grep_files finds literal and regex matches with glob`() {
        val root = tmp.newFolder("src")
        File(root, "a.md").writeText("hello world\nsecond HELLO\n")
        File(root, "b.txt").writeText("hello txt\n")
        val sub = File(root, "sub").apply { mkdirs() }
        File(sub, "c.md").writeText("say hello again\n")

        val literal = grepFiles(root, "hello", useRegex = false, glob = "*.md", recursive = true, maxResults = 10)
        assertEquals(2, literal.matches.size)
        assertEquals(2, literal.scannedFiles)

        val regex = grepFiles(root, "(?i)hello", useRegex = true, glob = null, recursive = false, maxResults = 10)
        assertEquals(3, regex.matches.size)
        assertFalse(regex.truncated)
    }

    @Test
    fun `grep_files caps results and marks truncated`() {
        val root = tmp.newFolder("many")
        File(root, "a.txt").writeText((1..20).joinToString("\n") { "hit $it" })
        val outcome = grepFiles(root, "hit", useRegex = false, glob = null, recursive = true, maxResults = 5)
        assertEquals(5, outcome.matches.size)
        assertTrue(outcome.truncated)
    }

    @Test
    fun `previewDelete reports bytes without deleting`() {
        val dir = tmp.newFolder("tree")
        File(dir, "a.txt").writeBytes(ByteArray(10))
        File(dir, "b.txt").writeBytes(ByteArray(20))
        val preview = previewDelete(dir, recursive = true)
        assertEquals("true", preview["would_delete"]?.jsonPrimitive?.content)
        assertEquals(30L, preview["bytes"]?.jsonPrimitive?.content?.toLong())
        assertTrue(dir.exists())

        val blocked = previewDelete(dir, recursive = false)
        assertEquals("not_empty", blocked["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `batch_delete dry_run previews and keeps files`() {
        val a = tmp.newFile("del-a.txt").apply { writeBytes(ByteArray(11)) }
        val b = tmp.newFile("del-b.txt").apply { writeBytes(ByteArray(22)) }
        val res = invoke(
            batchDeleteTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(b.absolutePath)}"],"dry_run":true}""",
        )
        assertEquals("true", res["dry_run"]?.jsonPrimitive?.content)
        assertEquals(33L, res["bytes_freed"]?.jsonPrimitive?.content?.toLong())
        assertEquals(2, res["preview"]?.jsonArray?.size)
        assertTrue(a.exists())
        assertTrue(b.exists())
    }

    @Test
    fun `delete_file dry_run previews and keeps file`() {
        val a = tmp.newFile("keep.txt").apply { writeBytes(ByteArray(7)) }
        val res = invoke(
            deleteFileTool(),
            """{"path":"${jp(a.absolutePath)}","dry_run":true}""",
        )
        assertEquals("true", res["dry_run"]?.jsonPrimitive?.content)
        assertEquals(7L, res["bytes_freed"]?.jsonPrimitive?.content?.toLong())
        assertTrue(a.exists())
    }

    @Test
    fun `batch_read invalid entries land in results and total adds up`() {
        val a = tmp.newFile("ok.txt").apply { writeText("alpha") }
        val res = invoke(
            batchReadTool(),
            """{"paths":["${jp(a.absolutePath)}",42,""]}""",
        )
        val results = res["results"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        assertEquals(3, results.size)
        assertEquals(3, res["total"]?.jsonPrimitive?.content?.toInt())
        assertEquals(1, res["success"]?.jsonPrimitive?.content?.toInt())
        assertEquals("alpha", results[0]["content"]?.jsonPrimitive?.content)
        assertEquals("invalid_path_entry", results[1]["error"]?.jsonPrimitive?.content)
        assertEquals("invalid_path_entry", results[2]["error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `batch_read and audit descriptions carry example prefer and device suffix`() {
        val batchRead = batchReadTool().description
        assertTrue(batchRead.contains("Example:"))
        assertTrue(batchRead.contains("Prefer batch_read"))
        assertTrue(batchRead.contains("Device files only"))
        assertTrue(storageAuditTool().description.contains("Device files only"))
        assertTrue(grepFilesTool().description.contains("Device files only"))
    }
}
