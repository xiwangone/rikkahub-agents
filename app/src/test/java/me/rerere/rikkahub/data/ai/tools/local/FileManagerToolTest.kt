package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.Tool

/** JSON-escape a path before embedding it in a hand-written JSON literal:
 *  Windows absolute paths contain backslashes, which are illegal JSON escapes. */
private fun jp(path: String): String = path.replace("\\", "\\\\")

private fun invokeTool(tool: Tool, args: String): JsonObject {
    val text = runBlocking {
        (tool.execute(Json.parseToJsonElement(args)) as? List<*>)
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.first()?.text ?: "{}"
    }
    return Json.parseToJsonElement(text).jsonObject
}

class FileManagerToolTest {

    /** The path guard canonicalises paths and matches POSIX prefixes (`/system`, `/proc`, …),
     *  which cannot hold on a non-POSIX host (Windows). Skip those assertions off-POSIX; the
     *  suite runs in full on Android / Linux CI. */
    private fun assumePosix() = org.junit.Assume.assumeTrue(
        "POSIX path semantics required for canonical-path prefix checks",
        java.io.File.separatorChar == '/',
    )

    @get:Rule
    val tmp = TemporaryFolder()

    // ========== PathSafetyGuard integration via tools ==========

    @Test fun `list_files blocks system path`() {
        assumePosix()
        val result = invokeTool(listFilesTool(), """{"path":"/system"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `read_file blocks proc path`() {
        assumePosix()
        val result = invokeTool(readFileTool(), """{"path":"/proc/1/status"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `delete_file blocks vendor path`() {
        assumePosix()
        val result = invokeTool(deleteFileTool(), """{"path":"/vendor/lib"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `write_binary_file blocks other app sandbox`() {
        assumePosix()
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"/data/data/com.evil.app/evil.db","base64_content":"dGVzdA=="}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `move_file blocks traversal in src`() {
        assumePosix()
        val result = invokeTool(moveFileTool(),
            """{"src":"/sdcard/../../system/lib","dst":"/sdcard/out.so"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `copy_file blocks traversal in dst`() {
        assumePosix()
        val result = invokeTool(copyFileTool(),
            """{"src":"/sdcard/good.txt","dst":"../../../system/evil.txt"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `create_directory blocks sys path`() {
        assumePosix()
        val result = invokeTool(createDirectoryTool(), """{"path":"/sys/newdir"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `file_info blocks dev path`() {
        assumePosix()
        val result = invokeTool(fileInfoTool(), """{"path":"/dev/zero"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `find_files blocks apex path`() {
        assumePosix()
        val result = invokeTool(findFilesTool(), """{"root":"/apex","query":"lib"}""")
        assertEquals("path_blocked", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ========== list_files ==========

    @Test fun `list_files returns files in temp dir`() {
        val dir = tmp.newFolder("music")
        File(dir, "song.mp3").writeText("dummy")
        File(dir, "notes.txt").writeText("hello")
        val result = invokeTool(listFilesTool(), """{"path":"${jp(dir.absolutePath)}"}""")
        assertNull(result["error"])
        val files = result["files"]?.let { Json.parseToJsonElement(it.toString()) }
        assertNotNull(files)
        assertFalse(result["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test fun `list_files returns not_found for missing dir`() {
        val result = invokeTool(listFilesTool(), """{"path":"/nonexistent/path/xyz"}""")
        assertEquals("not_found", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `list_files returns not_a_directory for a file`() {
        val f = tmp.newFile("test.txt")
        val result = invokeTool(listFilesTool(), """{"path":"${jp(f.absolutePath)}"}""")
        assertEquals("not_a_directory", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ========== file_info ==========

    @Test fun `file_info exists=false for missing path`() {
        val result = invokeTool(fileInfoTool(), """{"path":"${jp(tmp.root.absolutePath)}/nofile.bin"}""")
        assertFalse(result["exists"]!!.jsonPrimitive.boolean)
    }

    @Test fun `file_info returns correct size`() {
        val f = tmp.newFile("data.bin")
        f.writeBytes(ByteArray(1234))
        val result = invokeTool(fileInfoTool(), """{"path":"${jp(f.absolutePath)}"}""")
        assertTrue(result["exists"]!!.jsonPrimitive.boolean)
        assertEquals(1234L, result["size_bytes"]!!.jsonPrimitive.content.toLong())
    }

    // ========== create_directory ==========

    @Test fun `create_directory creates new dir`() {
        val path = "${tmp.root.absolutePath}/newdir/sub"
        val result = invokeTool(createDirectoryTool(), """{"path":"${jp(path)}"}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertTrue(result["created"]!!.jsonPrimitive.boolean)
        assertTrue(File(path).isDirectory)
    }

    @Test fun `create_directory created=false if already exists`() {
        val dir = tmp.newFolder("existing")
        val result = invokeTool(createDirectoryTool(), """{"path":"${jp(dir.absolutePath)}"}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(result["created"]!!.jsonPrimitive.boolean)
    }

    // ========== write_binary_file ==========

    @Test fun `write_binary_file writes bytes`() {
        val path = "${tmp.root.absolutePath}/out.bin"
        // base64 of "hello"
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"${jp(path)}","base64_content":"aGVsbG8="}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertEquals("hello", File(path).readText())
    }

    @Test fun `write_binary_file refuses overwrite by default`() {
        val f = tmp.newFile("exists.bin")
        f.writeText("original")
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"${jp(f.absolutePath)}","base64_content":"aGVsbG8="}""")
        assertEquals("file_exists", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertEquals("original", f.readText()) // unchanged
    }

    @Test fun `write_binary_file overwrites when overwrite=true`() {
        val f = tmp.newFile("ow.bin")
        f.writeText("old")
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"${jp(f.absolutePath)}","base64_content":"bmV3","overwrite":true}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertEquals("new", f.readText())
    }

    @Test fun `write_binary_file rejects invalid base64`() {
        assumePosix()
        val path = "${tmp.root.absolutePath}/bad.bin"
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"${jp(path)}","base64_content":"!!!not-base64!!!"}""")
        assertEquals("bad_base64", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `write_binary_file rejects oversized base64 without allow_large`() {
        val path = "${tmp.root.absolutePath}/huge.bin"
        val oversized = "A".repeat((((16L * 1024 * 1024 + 2L) / 3L) * 4L + 4L).toInt())
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"${jp(path)}","base64_content":"$oversized"}""")
        assertEquals("payload_too_large", result["data"]?.jsonObject["error"]?.jsonPrimitive?.content)
        assertFalse(File(path).exists())
    }

    @Test fun `write_binary_file overwrite leaves no temp files`() {
        val f = tmp.newFile("atomic.bin")
        f.writeText("old")
        val result = invokeTool(writeBinaryFileTool(),
            """{"path":"${jp(f.absolutePath)}","base64_content":"bmV3","overwrite":true}""")
        assertTrue(result["success"]?.jsonPrimitive?.boolean == true)
        assertEquals("new", f.readText())
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.contains(".rkwr-") })
    }

    // ========== all-files-access guard: own app-specific dirs exempt ==========

    @Test fun `own app external dir matches data media obb only for own package`() {
        val pkg = "excp.rikkahub.agents"
        assertTrue(isOwnAppExternalDir("/storage/emulated/0/Android/data/$pkg/files/a.bin", pkg))
        assertTrue(isOwnAppExternalDir("/storage/emulated/0/Android/media/$pkg/a.bin", pkg))
        assertTrue(isOwnAppExternalDir("/sdcard/Android/obb/$pkg/main.obb", pkg))
        assertFalse(isOwnAppExternalDir("/storage/emulated/0/Android/data/com.other.app/a.bin", pkg))
        assertFalse(isOwnAppExternalDir("/storage/emulated/0/Android/data/$pkg.evil/a.bin", pkg))
        assertFalse(isOwnAppExternalDir("/storage/emulated/0/Download/a.bin", pkg))
    }

    @Test fun `all files guard exempts own app dir but blocks shared storage`() {
        assumePosix()
        val pkg = "excp.rikkahub.agents"
        val own = "/storage/emulated/0/Android/data/$pkg/files/a.bin"
        assertNull(allFilesAccessGuard(own, sdkInt = 30, packageName = pkg) { false })
        val shared = "/storage/emulated/0/Download/a.bin"
        val blocked = allFilesAccessGuard(shared, sdkInt = 30, packageName = pkg) { false }
        assertTrue(blocked?.contains("permission_denied") == true)
        assertNull(allFilesAccessGuard(shared, sdkInt = 30, packageName = pkg) { true })
        assertNull(allFilesAccessGuard(shared, sdkInt = 29, packageName = pkg) { false })
    }

    // ========== atomic write: directory / symlink / fallback ==========

    @Test fun `atomic write refuses directory target`() {
        val dir = tmp.newFolder("target-dir")
        var threw = false
        try {
            atomicWriteBinaryFile(dir, "new".toByteArray())
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(dir.isDirectory)
    }

    @Test fun `atomic write follows symlink target and keeps the link`() {
        assumePosix()
        val real = tmp.newFile("real.bin")
        real.writeText("old")
        val link = File(tmp.root, "link.bin")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        assertTrue(atomicWriteBinaryFile(link, "new".toByteArray()))
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("new", real.readText())
        assertEquals("new", link.readText())
    }

    @Test fun `atomic write refuses symlink to directory`() {
        assumePosix()
        val dir = tmp.newFolder("real-dir")
        val link = File(tmp.root, "dir-link")
        Files.createSymbolicLink(link.toPath(), dir.toPath())
        var threw = false
        try {
            atomicWriteBinaryFile(link, "new".toByteArray())
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(dir.isDirectory)
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test fun `atomic write rename failure keeps original file`() {
        val f = tmp.newFile("keep.bin")
        f.writeText("original")
        val ok = atomicWriteBinaryFile(f, "new".toByteArray()) { _, _ -> false }
        assertFalse(ok)
        assertEquals("original", f.readText())
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.contains(".rkwr-") })
    }

    @Test fun `atomic write fallback restores original when swap fails`() {
        val f = tmp.newFile("restore.bin")
        f.writeText("original")
        var calls = 0
        val ok = atomicWriteBinaryFile(f, "new".toByteArray()) { src, dst ->
            calls++
            // tmp->target fails, target->backup succeeds, tmp->target fails
            // again, backup->target (restore) succeeds.
            if (calls == 1 || calls == 3) false else src.renameTo(dst)
        }
        assertFalse(ok)
        assertEquals("original", f.readText())
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.contains(".rkwr-") })
    }

    @Test fun `atomic write fallback succeeds when rename over existing refused`() {
        val f = tmp.newFile("fallback.bin")
        f.writeText("old")
        var calls = 0
        val ok = atomicWriteBinaryFile(f, "new".toByteArray()) { src, dst ->
            calls++
            if (calls == 1) false else src.renameTo(dst)
        }
        assertTrue(ok)
        assertEquals("new", f.readText())
        assertTrue(tmp.root.listFiles().orEmpty().none { it.name.contains(".rkwr-") })
    }

    // ========== write_binary_file size guard (shared file/content) ==========

    @Test fun `write binary size guard caps and allow_large bypasses`() {
        val cap = MAX_WRITE_BINARY_BASE64_CHARS.toInt()
        assertNull(writeBinarySizeGuard(cap, allowLarge = false))
        val blocked = writeBinarySizeGuard(cap + 4, allowLarge = false)
        assertTrue(blocked?.contains("payload_too_large") == true)
        assertNull(writeBinarySizeGuard(cap + 4, allowLarge = true))
    }

    // ========== write_text_file ==========

    @Test fun `write_text_file auto creates Yao shared-storage parents`() {
        // The managed folder is "Yao" — the guard matches that exact prefix,
        // so the assertions must use it too.
        assertTrue(
            shouldAutoCreateParent(
                "/storage/emulated/0/Documents/Yao/nested/note.txt",
                "/storage/emulated/0/Documents/Yao/nested/note.txt"
            )
        )
        assertTrue(
            shouldAutoCreateParent(
                "/storage/emulated/0/Download/Yao/nested/note.txt",
                "/storage/emulated/0/Download/Yao/nested/note.txt"
            )
        )
        assertFalse(
            shouldAutoCreateParent(
                "/sdcard/Documents/OtherApp/note.txt",
                "/sdcard/Documents/OtherApp/note.txt"
            )
        )
    }

    @Test fun `write_text_file deletes the temp file when the write itself fails`() {
        // Regression: the atomic-write temp ("<name>.rkwr-<nanoTime>") must be cleaned up on
        // EVERY failure path, including a throw from the temp write itself. Force that throw
        // by pointing at a path whose "parent" is a regular file: the parent exists (so the
        // parent_missing guard passes) but no file can be created under it, so writeBytes
        // throws. The temp must not be left orphaned beside the bogus parent.
        val notADir = tmp.newFile("not-a-dir")
        notADir.writeText("x")
        val target = "${notADir.absolutePath}/child.txt"
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(target)}","content":"data","overwrite":true}"""
        )
        assertEquals("write_failed", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertFalse(tmp.root.listFiles()!!.any { it.name.contains(".rkwr-") })
    }

    @Test fun `write_text_file overwrite replaces content atomically without temp leftovers`() {
        // Regression: the truncate path now writes a temp sibling then renames over the
        // target. Verify content is replaced and no .rkwr- temp is left behind. The truncate
        // path never touches Context, so the ghost NULL_CONTEXT is safe here.
        val f = tmp.newFile("atomic.txt")
        f.writeText("old contents")
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(f.absolutePath)}","content":"new contents","overwrite":true}"""
        )
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertEquals("new contents", f.readText())
        assertFalse(tmp.root.listFiles()!!.any { it.name.contains(".rkwr-") })
    }

    // ========== write_text_file edit mode (old_text / new_text) ==========

    @Test fun `write_text_file edit mode replaces a unique anchor`() {
        val f = tmp.newFile("edit.txt")
        f.writeText("alpha\nbeta\ngamma\n")
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(f.absolutePath)}","old_text":"beta","new_text":"BETA"}"""
        )
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertEquals("edit", result["mode"]!!.jsonPrimitive.content)
        assertEquals("1", result["replacements"]!!.jsonPrimitive.content)
        assertEquals("alpha\nBETA\ngamma\n", f.readText())
        assertFalse(tmp.root.listFiles()!!.any { it.name.contains(".rkwr-") })
    }

    @Test fun `write_text_file edit mode tolerates indentation drift`() {
        val f = tmp.newFile("indent.txt")
        f.writeText("fun main() {\n    println(1)\n}\n")
        // Anchor uses a TAB while the file indents with 4 spaces, so it can never be an exact
        // substring — the line-trimmed strategy has to take over.
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(f.absolutePath)}","old_text":"\tprintln(1)","new_text":"\tprintln(2)"}"""
        )
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertEquals("line_trimmed", result["strategy"]!!.jsonPrimitive.content)
        assertTrue(f.readText().contains("println(2)"))
    }

    @Test fun `write_text_file edit mode refuses an ambiguous anchor`() {
        val f = tmp.newFile("dup.txt")
        f.writeText("x = 1\nx = 1\n")
        val before = f.readText()
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(f.absolutePath)}","old_text":"x = 1","new_text":"x = 2"}"""
        )
        assertEquals("edit_anchor_problem", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertEquals(before, f.readText())
    }

    @Test fun `write_text_file edit mode replace_all rewrites every occurrence`() {
        val f = tmp.newFile("all.txt")
        f.writeText("a\nb\na\n")
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(f.absolutePath)}","old_text":"a","new_text":"z","replace_all":true}"""
        )
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertEquals("2", result["replacements"]!!.jsonPrimitive.content)
        assertEquals("z\nb\nz\n", f.readText())
    }

    @Test fun `write_text_file edit mode rejects content and old_text together`() {
        val f = tmp.newFile("conflict.txt")
        f.writeText("abc")
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(f.absolutePath)}","content":"whole","old_text":"abc","new_text":"x"}"""
        )
        assertEquals("conflicting_args", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertEquals("abc", f.readText())
    }

    @Test fun `write_text_file edit mode reports a missing file`() {
        val result = invokeTool(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${jp(File(tmp.root, "nope.txt").absolutePath)}","old_text":"a","new_text":"b"}"""
        )
        assertEquals("file_not_found", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ========== delete_file ==========

    @Test fun `delete_file removes a file`() {
        val f = tmp.newFile("del.txt")
        f.writeText("bye")
        val result = invokeTool(deleteFileTool(), """{"path":"${jp(f.absolutePath)}"}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(f.exists())
    }

    @Test fun `delete_file batch deletes many and reports per-path failures`() {
        val a = tmp.newFile("batch-a.txt").apply { writeText("a") }
        val b = tmp.newFile("batch-b.txt").apply { writeText("b") }
        val missing = File(tmp.root, "batch-missing.txt")
        val result = invokeTool(
            deleteFileTool(),
            """{"paths":["${jp(a.absolutePath)}","${jp(missing.absolutePath)}","${jp(b.absolutePath)}"]}""",
        )
        assertFalse(result["success"]!!.jsonPrimitive.boolean)
        assertEquals(2, result["deleted"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, result["failed"]!!.jsonPrimitive.content.toInt())
        assertFalse(a.exists())
        assertFalse(b.exists())
    }

    @Test fun `delete_file batch rejects more than the cap`() {
        val paths = (1..51).joinToString(",") { "\"/tmp/batch-$it.txt\"" }
        val result = invokeTool(deleteFileTool(), """{"paths":[$paths]}""")
        assertEquals("too_many_paths", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `delete_file refuses non-empty dir without recursive`() {
        val dir = tmp.newFolder("nonempty")
        File(dir, "child.txt").writeText("x")
        val result = invokeTool(deleteFileTool(), """{"path":"${jp(dir.absolutePath)}"}""")
        assertEquals("not_empty", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertTrue(dir.exists()) // unchanged
    }

    @Test fun `delete_file recursively deletes dir`() {
        val dir = tmp.newFolder("rdel")
        File(dir, "a.txt").writeText("a")
        File(dir, "b.txt").writeText("b")
        val result = invokeTool(deleteFileTool(),
            """{"path":"${jp(dir.absolutePath)}","recursive":true}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(dir.exists())
    }

    @Test fun `delete_file removes directory symlink itself and keeps target contents`() {
        assumePosix()
        val real = tmp.newFolder("real")
        File(real, "keep.txt").writeText("keep")
        val alias = File(tmp.root, "alias")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), real.toPath())
        val result = invokeTool(deleteFileTool(), """{"path":"${jp(alias.absolutePath)}"}""")
        assertEquals(true, result["success"]?.jsonPrimitive?.boolean)
        assertFalse(java.nio.file.Files.exists(alias.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", File(real, "keep.txt").readText())
    }

    @Test fun `delete_file removes broken symlink`() {
        assumePosix()
        val alias = File(tmp.root, "dangling")
        java.nio.file.Files.createSymbolicLink(alias.toPath(), File(tmp.root, "missing").toPath())
        val result = invokeTool(deleteFileTool(), """{"path":"${jp(alias.absolutePath)}"}""")
        assertEquals(true, result["success"]?.jsonPrimitive?.boolean)
        assertFalse(java.nio.file.Files.exists(alias.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun `delete_file returns not_found for missing path`() {
        val result = invokeTool(deleteFileTool(),
            """{"path":"${jp(tmp.root.absolutePath)}/ghost.txt"}""")
        assertEquals("not_found", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ========== move_file ==========

    @Test fun `move_file renames a file`() {
        val src = tmp.newFile("src.txt")
        src.writeText("content")
        val dst = "${tmp.root.absolutePath}/dst.txt"
        val result = invokeTool(moveFileTool(),
            """{"src":"${jp(src.absolutePath)}","dst":"${jp(dst)}"}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(src.exists())
        assertEquals("content", File(dst).readText())
    }

    @Test fun `move_file refuses overwrite by default`() {
        val src = tmp.newFile("msrc.txt")
        val dst = tmp.newFile("mdst.txt")
        src.writeText("source"); dst.writeText("original")
        val result = invokeTool(moveFileTool(),
            """{"src":"${jp(src.absolutePath)}","dst":"${jp(dst.absolutePath)}"}""")
        assertEquals("destination_exists", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `move_file overwrite swaps in new content and removes src`() {
        // Regression: the old path deleted dst up front, risking loss on a failed move.
        // Now the swap must replace dst's content and leave src gone on success.
        val src = tmp.newFile("oswsrc.txt")
        val dst = tmp.newFile("oswdst.txt")
        src.writeText("source"); dst.writeText("original")
        val result = invokeTool(moveFileTool(),
            """{"src":"${jp(src.absolutePath)}","dst":"${jp(dst.absolutePath)}","overwrite":true}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertFalse(src.exists())
        assertEquals("source", dst.readText())
        // No temp backup/new siblings left behind.
        assertFalse(tmp.root.listFiles()!!.any { it.name.contains(".rkmv-") })
    }

    // ========== copy_file ==========

    @Test fun `copy_file copies content`() {
        val src = tmp.newFile("csrc.txt")
        src.writeText("hello world")
        val dst = "${tmp.root.absolutePath}/cdst.txt"
        val result = invokeTool(copyFileTool(),
            """{"src":"${jp(src.absolutePath)}","dst":"${jp(dst)}"}""")
        assertTrue(result["success"]!!.jsonPrimitive.boolean)
        assertTrue(src.exists()) // original preserved
        assertEquals("hello world", File(dst).readText())
    }

    @Test fun `copy_file refuses overwrite by default`() {
        val src = tmp.newFile("csrc2.txt")
        val dst = tmp.newFile("cdst2.txt")
        src.writeText("new"); dst.writeText("old")
        val result = invokeTool(copyFileTool(),
            """{"src":"${jp(src.absolutePath)}","dst":"${jp(dst.absolutePath)}"}""")
        assertEquals("destination_exists", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertEquals("old", dst.readText()) // unchanged
    }

    // ========== read_file ==========

    @Test fun `read_file returns text content`() {
        val f = tmp.newFile("read.txt")
        f.writeText("the quick brown fox")
        val result = invokeTool(readFileTool(), """{"path":"${jp(f.absolutePath)}"}""")
        assertEquals("the quick brown fox", result["content"]?.jsonPrimitive?.content)
        assertFalse(result["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test fun `read_file returns truncated=true when file larger than max_bytes`() {
        val f = tmp.newFile("big.txt")
        f.writeBytes(ByteArray(200) { 'A'.code.toByte() })
        val result = invokeTool(readFileTool(),
            """{"path":"${jp(f.absolutePath)}","max_bytes":100}""")
        assertTrue(result["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(100, result["bytes_read"]?.jsonPrimitive?.content?.toInt())
    }

    @Test fun `read_file returns not_found for missing file`() {
        val result = invokeTool(readFileTool(),
            """{"path":"${jp(tmp.root.absolutePath)}/missing.txt"}""")
        assertEquals("not_found", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `read_file returns is_directory for dir`() {
        val d = tmp.newFolder("rdir")
        val result = invokeTool(readFileTool(), """{"path":"${jp(d.absolutePath)}"}""")
        assertEquals("is_directory", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ========== find_files ==========

    @Test fun `find_files finds by substring`() {
        val dir = tmp.newFolder("find")
        File(dir, "alpha.txt").writeText("a")
        File(dir, "beta.txt").writeText("b")
        File(dir, "gamma.mp3").writeText("c")
        val result = invokeTool(findFilesTool(),
            """{"root":"${jp(dir.absolutePath)}","query":"alpha"}""")
        assertNull(result["error"])
        val files = result["files"].toString()
        assertTrue(files.contains("alpha.txt"))
        assertFalse(files.contains("beta.txt"))
    }

    @Test fun `find_files finds by glob`() {
        val dir = tmp.newFolder("findglob")
        File(dir, "song1.mp3").writeText("s")
        File(dir, "song2.mp3").writeText("s")
        File(dir, "doc.pdf").writeText("d")
        val result = invokeTool(findFilesTool(),
            """{"root":"${jp(dir.absolutePath)}","query":"*.mp3"}""")
        assertNull(result["error"])
        val files = result["files"].toString()
        assertTrue(files.contains("song1.mp3"))
        assertTrue(files.contains("song2.mp3"))
        assertFalse(files.contains("doc.pdf"))
    }

    @Test fun `find_files returns not_found for missing root`() {
        val result = invokeTool(findFilesTool(),
            """{"root":"/nonexistent/xyz","query":"foo"}""")
        assertEquals("not_found", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // ========== Phase 25: content:// support ==========

    @Test fun `content uri detection routes content scheme`() {
        assertTrue(ContentUriSafetyGuard.isContentUri("content://com.android.externalstorage.documents/tree/x"))
        assertFalse(ContentUriSafetyGuard.isContentUri("/sdcard/file.txt"))
        assertFalse(ContentUriSafetyGuard.isContentUri("file:///sdcard/file.txt"))
    }

    @Test fun `content uri safety guard does structural validation only`() {
        // Well-formed content URI from any DocumentsProvider passes — no authority allowlist.
        assertNull(ContentUriSafetyGuard.check("content://com.dropbox.android.documents/tree/abc"))
        assertNull(ContentUriSafetyGuard.check("content://media/external/images/media/123"))
        // Malformed ones are blocked.
        assertNotNull(ContentUriSafetyGuard.check("content:///tree/missing-authority"))
        assertNotNull(ContentUriSafetyGuard.check("notcontent://x/y"))
    }

    @Test fun `not-granted envelope reports the authority`() {
        val json = ContentUriResolver.notGrantedEnvelope(
            "content://com.android.externalstorage.documents/tree/usb"
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals("directory_not_granted", obj["data"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertEquals(
            "com.android.externalstorage.documents",
            obj["data"]!!.jsonObject["authority"]!!.jsonPrimitive.content,
        )
    }

    @Test fun `file-manager tool descriptions advertise content uri support`() {
        // Every extended file tool's description must tell the LLM it accepts content://.
        listOf(
            listFilesTool(), readFileTool(), writeBinaryFileTool(), deleteFileTool(),
            moveFileTool(), copyFileTool(), createDirectoryTool(), fileInfoTool(),
            findFilesTool(),
        ).forEach { tool ->
            assertTrue(
                "${tool.name} description must mention content://",
                tool.description.contains("content://"),
            )
        }
    }

    @Test fun `fmErrEnvelope hints workspace tools when path is under linux workspace mount`() {
        val raw = fmErrEnvelope("not_found", "File not found: /workspace/notes.md")
        val obj = Json.parseToJsonElement(raw).jsonObject["data"]!!.jsonObject
        assertEquals("not_found", obj["error"]!!.jsonPrimitive.content)
        assertTrue(obj["hint"]!!.jsonPrimitive.content.contains("workspace_read_file"))
    }

    @Test fun `resolveAgentReadPath maps upload and tool_outputs safely`() {
        val fakeFilesDir = java.nio.file.Files.createTempDirectory("app_files").toFile()
        val uploadDir = java.io.File(fakeFilesDir, "upload").apply { mkdirs() }
        val outputDir = java.io.File(fakeFilesDir, "tool_outputs").apply { mkdirs() }
        val resolvedUpload = resolveAgentReadPath("/upload/report.pdf") { fakeFilesDir }
        assertEquals(java.io.File(uploadDir, "report.pdf").canonicalPath, resolvedUpload)
        val resolvedOut = resolveAgentReadPath("/tool_outputs/run1.txt") { fakeFilesDir }
        assertEquals(java.io.File(outputDir, "run1.txt").canonicalPath, resolvedOut)
        // Traversal attempts must NOT resolve inside uploadDir
        val traversal = resolveAgentReadPath("/upload/../secrets.txt") { fakeFilesDir }
        assertEquals("/upload/../secrets.txt", traversal)
    }

    // ========== removeMovedSource (move_file source cleanup) ==========

    @Test fun `removeMovedSource deletes an existing source`() {
        val src = tmp.newFile("src.txt")
        assertTrue(removeMovedSource(src))
        assertFalse(src.exists())
    }

    @Test fun `removeMovedSource treats a missing source as already removed`() {
        val src = File(tmp.root, "gone.txt")
        assertTrue(removeMovedSource(src))
    }

    @Test fun `removeMovedSource reports a failed delete instead of hiding it`() {
        val src = tmp.newFile("locked.txt")
        assertFalse(removeMovedSource(src) { false })
        assertTrue(src.exists())
    }

    @Test fun `removeMovedSource deletes a directory recursively`() {
        val dir = tmp.newFolder("dir")
        File(dir, "child.txt").writeText("x")
        assertTrue(removeMovedSource(dir))
        assertFalse(dir.exists())
    }

    @Test fun `removeMovedSource does not delete through a nested symlink`() {
        val outside = tmp.newFolder("outside")
        File(outside, "keep.txt").writeText("keep")
        val dir = tmp.newFolder("tree")
        Files.createSymbolicLink(File(dir, "link").toPath(), outside.toPath())
        assertTrue(removeMovedSource(dir))
        assertFalse(dir.exists())
        assertTrue(File(outside, "keep.txt").exists())
    }

    @Test fun `copyTreeNoFollow refuses nested symlink source and destination`() {
        val outside = tmp.newFolder("outside2")
        File(outside, "secret.txt").writeText("secret")
        val src = tmp.newFolder("src-tree")
        File(src, "ok.txt").writeText("ok")
        Files.createSymbolicLink(File(src, "link.txt").toPath(), File(outside, "secret.txt").toPath())
        val dst = File(tmp.root, "dst-tree")
        var refused = false
        try {
            copyTreeNoFollow(src, dst, overwrite = false)
        } catch (e: IOException) {
            refused = true
        }
        assertTrue(refused)
        assertFalse(File(dst, "link.txt").exists())

        val plain = tmp.newFolder("plain")
        File(plain, "a.txt").writeText("a")
        val dstLink = File(tmp.root, "dst-link")
        Files.createSymbolicLink(dstLink.toPath(), outside.toPath())
        refused = false
        try {
            copyTreeNoFollow(File(plain, "a.txt"), dstLink, overwrite = true)
        } catch (e: IOException) {
            refused = true
        }
        assertTrue(refused)
        assertEquals("secret", File(outside, "secret.txt").readText())
    }

    @Test fun `restoreMoveBackup restores the original and reports a missing backup`() {
        val backup = tmp.newFile("dst.txt.rkmv-old-1")
        backup.writeText("original")
        val dst = File(tmp.root, "dst.txt")
        assertEquals(null, restoreMoveBackup(backup, dst))
        assertEquals("original", dst.readText())

        val missing = File(tmp.root, "gone.rkmv-old-2")
        val report = restoreMoveBackup(missing, File(tmp.root, "other.txt"))
        assertTrue(report.orEmpty().contains("gone.rkmv-old-2"))
    }
}
