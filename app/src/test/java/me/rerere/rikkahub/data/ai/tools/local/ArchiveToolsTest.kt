package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** JSON-escape a path before embedding it in a hand-written JSON literal:
 *  Windows absolute paths contain backslashes, which are illegal JSON escapes. */
private fun jp(path: String): String = path.replace("\\", "\\\\")

/**
 * Phase 25 — Archive tools. file:// zip / unzip / list paths are fully JVM-testable
 * (openIn / openOut only touch java.io.File for file:// URIs, never the Context). The
 * content:// branches need an instrumented test.
 */
class ArchiveToolsTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test fun `zip then unzip round-trips a directory`() {
        val srcDir = tmp.newFolder("src")
        File(srcDir, "a.txt").writeText("alpha")
        File(srcDir, "b.txt").writeText("beta")
        val nested = File(srcDir, "sub").apply { mkdirs() }
        File(nested, "c.txt").writeText("gamma")

        val zipPath = "${tmp.root.absolutePath}/out.zip"
        val zipResult = obj(execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["${jp(srcDir.absolutePath)}"],"destination":"${jp(zipPath)}"}""",
        ))
        assertTrue(zipResult["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(3, zipResult["entry_count"]!!.jsonPrimitive.content.toInt())
        assertTrue(File(zipPath).exists())

        val destDir = "${tmp.root.absolutePath}/extracted"
        val unzipResult = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(zipPath)}","destination_dir":"${jp(destDir)}"}""",
        ))
        assertTrue(unzipResult["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(3, unzipResult["entries_extracted"]!!.jsonPrimitive.content.toInt())
        // byte-equal verification of one of the round-tripped files
        val extractedA = File(destDir).walkTopDown().first { it.name == "a.txt" }
        assertEquals("alpha", extractedA.readText())
        val extractedC = File(destDir).walkTopDown().first { it.name == "c.txt" }
        assertEquals("gamma", extractedC.readText())
    }

    @Test fun `unzip rejects path-traversal entry`() {
        // Hand-craft a malicious zip with a ../ escape entry.
        val evilZip = File(tmp.root, "evil.zip")
        ZipOutputStream(evilZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("../../escape.txt"))
            zos.write("pwned".toByteArray())
            zos.closeEntry()
        }
        val destDir = tmp.newFolder("safe").absolutePath
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(evilZip.absolutePath)}","destination_dir":"${jp(destDir)}"}""",
        ))
        assertEquals("unsafe_zip_entry", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `unzip rejects symlink escape to sibling with shared prefix`() {
        val destDir = tmp.newFolder("dest")
        val siblingDir = tmp.newFolder("dest-escape")
        Files.createSymbolicLink(File(destDir, "alias").toPath(), siblingDir.toPath())
        val evilZip = File(tmp.root, "symlink-escape.zip")
        ZipOutputStream(evilZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("alias/marker.txt"))
            zos.write("outside".toByteArray())
            zos.closeEntry()
        }
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(evilZip.absolutePath)}","destination_dir":"${jp(destDir.absolutePath)}"}""",
        ))
        assertFalse(File(siblingDir, "marker.txt").exists())
        assertEquals("unsafe_zip_entry", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `unzip rejects symlink escape to unrelated directory`() {
        val destDir = tmp.newFolder("dest2")
        val outsideDir = tmp.newFolder("outside")
        Files.createSymbolicLink(File(destDir, "link").toPath(), outsideDir.toPath())
        val evilZip = File(tmp.root, "symlink-escape2.zip")
        ZipOutputStream(evilZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("link/marker.txt"))
            zos.write("outside".toByteArray())
            zos.closeEntry()
        }
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(evilZip.absolutePath)}","destination_dir":"${jp(destDir.absolutePath)}"}""",
        ))
        assertFalse(File(outsideDir, "marker.txt").exists())
        assertEquals("unsafe_zip_entry", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `isUnsafeZipEntry catches escapes`() {
        assertTrue(isUnsafeZipEntry("../../etc/passwd"))
        assertTrue(isUnsafeZipEntry("../escape.txt"))
        assertTrue(isUnsafeZipEntry("/absolute/path"))
        assertTrue(isUnsafeZipEntry("a/../../b"))
        assertTrue(isUnsafeZipEntry("C:\\windows\\system32"))
        assertFalse(isUnsafeZipEntry("normal/path/file.txt"))
        assertFalse(isUnsafeZipEntry("file.txt"))
        assertFalse(isUnsafeZipEntry("sub/dir/file..name.txt"))
    }

    @Test fun `unzip skips overwrite conflicts by default`() {
        val srcDir = tmp.newFolder("o_src")
        File(srcDir, "dup.txt").writeText("v1")
        val zipPath = "${tmp.root.absolutePath}/o.zip"
        execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["${jp(srcDir.absolutePath)}"],"destination":"${jp(zipPath)}"}""",
        )
        val destDir = tmp.newFolder("o_dest")
        // Pre-create the colliding file.
        File(destDir, "o_src/dup.txt").apply { parentFile?.mkdirs(); writeText("existing") }
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(zipPath)}","destination_dir":"${jp(destDir.absolutePath)}"}""",
        ))
        assertTrue(result["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0, result["entries_extracted"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, result["skipped_count"]!!.jsonPrimitive.content.toInt())
        assertEquals("existing", File(destDir, "o_src/dup.txt").readText())
    }

    @Test fun `unzip counts directory entries against the member limit`() {
        val zipFile = File(tmp.root, "directory-count.zip")
        ZipOutputStream(zipFile.outputStream()).use { archive ->
            listOf("one/", "two/", "file.txt").forEach { name ->
                archive.putNextEntry(ZipEntry(name))
                if (!name.endsWith('/')) archive.write("x".toByteArray())
                archive.closeEntry()
            }
        }
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT, maxEntries = 2),
            """{"source":"${jp(zipFile.absolutePath)}","destination_dir":"${jp(tmp.newFolder("directory-count-out").absolutePath)}"}""",
        ))
        assertEquals("zip_bomb", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
        assertTrue(result["message"]?.jsonPrimitive?.content.orEmpty().contains("more than 2"))
    }

    @Test fun `list_zip_contents returns entry shape`() {
        val srcDir = tmp.newFolder("l_src")
        File(srcDir, "one.txt").writeText("hello world")
        val zipPath = "${tmp.root.absolutePath}/l.zip"
        execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["${jp(srcDir.absolutePath)}"],"destination":"${jp(zipPath)}"}""",
        )
        val result = obj(execTool(
            listZipContentsTool(NULL_CONTEXT),
            """{"source":"${jp(zipPath)}"}""",
        ))
        val entries = result["entries"]!!.jsonArray
        assertEquals(1, entries.size)
        val entry = entries[0].jsonObject
        assertTrue(entry["name"]!!.jsonPrimitive.content.endsWith("one.txt"))
        assertEquals(11L, entry["size"]!!.jsonPrimitive.content.toLong())
        assertFalse(entry["is_dir"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test fun `list_zip_contents rejects a non-zip file`() {
        val notZip = tmp.newFile("notzip.txt")
        notZip.writeText("definitely not a zip")
        val result = obj(execTool(
            listZipContentsTool(NULL_CONTEXT),
            """{"source":"${jp(notZip.absolutePath)}"}""",
        ))
        assertEquals("invalid_zip", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    @Test fun `zip_files errors on unreadable source`() {
        val result = obj(execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["/nonexistent/path/xyz"],"destination":"${jp(tmp.root.absolutePath)}/x.zip"}""",
        ))
        assertEquals("source_unreadable", result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content)
    }

    // --- #66: entry names mangled for archives made on Chinese Windows ----------------------
    //
    // Zip tools on Chinese Windows write entry names as raw GBK bytes and do not set the
    // UTF-8 general-purpose flag (bit 11), which is exactly what ZipOutputStream(out, GBK)
    // below reproduces. These fixture tests are also what proves which of the two known JDK
    // zip-coder failure modes (thrown IllegalArgumentException vs. a substituted U+FFFD) this
    // platform exhibits for a malformed name -- both are handled either way.

    @Test fun `GBK-encoded entry name round-trips through unzip_file`() {
        val gbkZip = File(tmp.root, "gbk.zip")
        val chineseName = "测试文件.txt"
        ZipOutputStream(gbkZip.outputStream(), Charset.forName("GBK")).use { zos ->
            zos.putNextEntry(ZipEntry(chineseName))
            zos.write("content".toByteArray())
            zos.closeEntry()
        }
        val destDir = tmp.newFolder("gbk_extracted").absolutePath
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(gbkZip.absolutePath)}","destination_dir":"${jp(destDir)}"}""",
        ))
        assertTrue("expected success, got $result", result["success"]!!.jsonPrimitive.content.toBoolean())
        val extracted = File(destDir).walkTopDown().firstOrNull { it.name == chineseName }
        assertTrue(
            "expected an entry named $chineseName under ${jp(destDir)}",
            extracted != null,
        )
    }

    @Test fun `GBK-encoded entry name round-trips through list_zip_contents`() {
        val gbkZip = File(tmp.root, "gbk_list.zip")
        val chineseName = "报告.docx"
        ZipOutputStream(gbkZip.outputStream(), Charset.forName("GBK")).use { zos ->
            zos.putNextEntry(ZipEntry(chineseName))
            zos.write("content".toByteArray())
            zos.closeEntry()
        }
        val result = obj(execTool(
            listZipContentsTool(NULL_CONTEXT),
            """{"source":"${jp(gbkZip.absolutePath)}"}""",
        ))
        val entries = result["entries"]!!.jsonArray
        assertEquals(1, entries.size)
        assertEquals(chineseName, entries[0].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test fun `a UTF-8 entry name (with the UTF-8 flag set) still lists correctly`() {
        // The default ZipOutputStream(OutputStream) constructor writes UTF-8 and sets bit 11,
        // which the JDK zip coder honours per entry regardless of the charset passed to the
        // reader -- so a name like this must decode correctly even after the GBK fallback
        // exists.
        val zip = File(tmp.root, "utf8.zip")
        val name = "café_résumé.txt"
        ZipOutputStream(zip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry(name))
            zos.write("x".toByteArray())
            zos.closeEntry()
        }
        val result = obj(execTool(listZipContentsTool(NULL_CONTEXT), """{"source":"${jp(zip.absolutePath)}"}"""))
        assertEquals(name, result["entries"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test fun `an all-ASCII archive is unaffected by the charset probe`() {
        val srcDir = tmp.newFolder("ascii_src")
        File(srcDir, "plain.txt").writeText("hello")
        val zipPath = "${tmp.root.absolutePath}/ascii.zip"
        execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["${jp(srcDir.absolutePath)}"],"destination":"${jp(zipPath)}"}""",
        )
        val listed = obj(execTool(listZipContentsTool(NULL_CONTEXT), """{"source":"${jp(zipPath)}"}"""))
        assertTrue(listed["entries"]!!.jsonArray[0].jsonObject["name"]!!.jsonPrimitive.content.endsWith("plain.txt"))

        val destDir = "${tmp.root.absolutePath}/ascii_extracted"
        val unzipped = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(zipPath)}","destination_dir":"${jp(destDir)}"}""",
        ))
        assertTrue(unzipped["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("hello", File(destDir).walkTopDown().first { it.name == "plain.txt" }.readText())
    }

    @Test fun `isMalformedZipEntryName detects the U+FFFD replacement character`() {
        assertTrue(isMalformedZipEntryName("caf\uFFFD.txt"))
        assertFalse(isMalformedZipEntryName("normal.txt"))
    }

    @Test fun `zip_files refuses existing destination by default and overwrites on request`() {
        val src = tmp.newFile("zsrc.txt").apply { writeText("new content") }
        val zipPath = File(tmp.root, "exists.zip").apply { writeText("previous archive") }
        val refused = obj(execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["${jp(src.absolutePath)}"],"destination":"${jp(zipPath.absolutePath)}"}""",
        ))
        assertEquals(
            "destination_exists",
            refused["data"]!!.jsonObject["error"]?.jsonPrimitive?.content,
        )
        assertEquals("previous archive", zipPath.readText())

        val replaced = obj(execTool(
            zipFilesTool(NULL_CONTEXT),
            """{"sources":["${jp(src.absolutePath)}"],"destination":"${jp(zipPath.absolutePath)}","overwrite":true}""",
        ))
        assertTrue(replaced["success"]!!.jsonPrimitive.content.toBoolean())
        val listed = obj(execTool(
            listZipContentsTool(NULL_CONTEXT),
            """{"source":"${jp(zipPath.absolutePath)}"}""",
        ))
        assertEquals(1, listed["entries"]!!.jsonArray.size)
        assertFalse(tmp.root.listFiles().orEmpty().any { it.name.contains(".rkzip-") })
    }

    @Test fun `zip write failure keeps original destination and leaves no temp`() {
        val dest = File(tmp.root, "keep.zip").apply { writeText("original") }
        val sources = listOf(
            ArchiveSource("ok.txt") { "ok".byteInputStream() },
            ArchiveSource("gone.txt") { null },
        )
        val result = zipToFileDestination(sources, dest, overwrite = true, level = 6)
        assertEquals("source_unreadable", result.errorCode)
        assertEquals("original", dest.readText())
        assertEquals(null, result.residual)
        assertFalse(tmp.root.listFiles().orEmpty().any { it.name.contains(".rkzip-") })
    }

    @Test fun `atomic replace failure restores the original destination`() {
        val dest = File(tmp.root, "swap.zip").apply { writeText("original") }
        val temp = File(tmp.root, "temp.zip").apply { writeText("new") }
        var calls = 0
        val error = replaceFileAtomically(temp, dest) { from, to ->
            calls++
            // dest->backup succeeds, temp->dest fails, backup->dest restores.
            if (calls == 2) false else from.renameTo(to)
        }
        assertTrue(error!!.contains("original restored"))
        assertEquals("original", dest.readText())
    }

    @Test fun `unzip skips conflicting entries and extracts the rest`() {
        val zipFile = File(tmp.root, "skip.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("dup.txt")); zos.write("v2".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("fresh.txt")); zos.write("fresh".toByteArray()); zos.closeEntry()
        }
        val destDir = tmp.newFolder("skip_dest")
        File(destDir, "dup.txt").writeText("existing")
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(zipFile.absolutePath)}","destination_dir":"${jp(destDir.absolutePath)}"}""",
        ))
        assertTrue(result["success"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(1, result["entries_extracted"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, result["skipped_count"]!!.jsonPrimitive.content.toInt())
        assertEquals(
            "dup.txt",
            result["skipped"]!!.jsonArray[0].jsonPrimitive.content,
        )
        assertEquals(0, result["failed_count"]!!.jsonPrimitive.content.toInt())
        assertEquals("existing", File(destDir, "dup.txt").readText())
        assertEquals("fresh", File(destDir, "fresh.txt").readText())
    }

    @Test fun `unzip abort reports how much was already extracted`() {
        val zipFile = File(tmp.root, "abort.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("ok.txt")); zos.write("ok".toByteArray()); zos.closeEntry()
            zos.putNextEntry(ZipEntry("../escape.txt")); zos.write("x".toByteArray()); zos.closeEntry()
        }
        val destDir = tmp.newFolder("abort_dest")
        val result = obj(execTool(
            unzipFileTool(NULL_CONTEXT),
            """{"source":"${jp(zipFile.absolutePath)}","destination_dir":"${jp(destDir.absolutePath)}"}""",
        ))
        assertEquals(
            "unsafe_zip_entry",
            result["data"]!!.jsonObject["error"]?.jsonPrimitive?.content,
        )
        assertEquals(
            1,
            result["data"]!!.jsonObject["entries_extracted"]!!.jsonPrimitive.content.toInt(),
        )
        assertEquals("ok", File(destDir, "ok.txt").readText())
    }

    /** Fake content-tree node for writeEntryToTreeGeneric failure branches. */
    private class FakeNode(var name: String, val isDir: Boolean) {
        val children = mutableMapOf<String, FakeNode>()
    }

    @Test fun `content tree write failures are reported not folded into success`() {
        val root = FakeNode("root", isDir = true)
        val budget = longArrayOf(1024)
        // Provider refuses createFile.
        val createRefused = writeEntryToTreeGeneric(
            root = root, entryName = "a.txt", overwrite = false,
            zis = "data".byteInputStream(), budget = budget,
            ops = TreeOps(
            findChild = { dir, name -> dir.children[name] },
            createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
            isDirectory = { it.isDir },
            delete = { true },
            createFile = { _, _ -> null },
            openOutput = { java.io.ByteArrayOutputStream() },
            ),
        )
        assertTrue(createRefused.error!!.contains("could not create file"))
        assertEquals(null, createRefused.bytes)

        // Existing file + overwrite=false is a skip, not a failure.
        root.children["b.txt"] = FakeNode("b.txt", isDir = false)
        val skipped = writeEntryToTreeGeneric(
            root = root, entryName = "b.txt", overwrite = false,
            zis = "data".byteInputStream(), budget = budget,
            ops = TreeOps(
            findChild = { dir, name -> dir.children[name] },
            createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
            isDirectory = { it.isDir },
            delete = { true },
            createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
            openOutput = { java.io.ByteArrayOutputStream() },
            ),
        )
        assertTrue(skipped.skipped)

        // A provider that cannot rename must preserve the existing file and report failure.
        val original = root.children["b.txt"]!!
        val renameRefused = writeEntryToTreeGeneric(
            root = root, entryName = "b.txt", overwrite = true,
            zis = "data".byteInputStream(), budget = budget,
            ops = TreeOps(
                findChild = { dir, name -> dir.children[name] },
                createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
                isDirectory = { it.isDir },
                delete = { node -> root.children.remove(node.name) != null },
                createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
                openOutput = { java.io.ByteArrayOutputStream() },
                rename = { _, _, _ -> false },
            ),
        )
        assertTrue(renameRefused.error!!.contains("original preserved"))
        assertTrue(root.children["b.txt"] === original)
    }

    @Test fun `overwrite stages output before replacing existing file`() {
        val root = FakeNode("root", isDir = true)
        val original = FakeNode("b.txt", isDir = false)
        root.children[original.name] = original
        val result = writeEntryToTreeGeneric(
            root, "b.txt", true, "new".byteInputStream(), longArrayOf(1024),
            TreeOps(
                findChild = { dir, name -> dir.children[name] },
                createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
                isDirectory = { it.isDir },
                delete = { node -> root.children.remove(node.name) != null },
                createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
                openOutput = { java.io.ByteArrayOutputStream() },
                rename = { dir, node, newName ->
                    if (dir.children.containsKey(newName)) false else {
                        dir.children.remove(node.name)
                        node.name = newName
                        dir.children[newName] = node
                        true
                    }
                },
            ),
        )
        assertEquals(3L, result.bytes)
        assertTrue(root.children["b.txt"] !== original)
        assertEquals(1, root.children.size)
    }

    @Test fun `failed staging write preserves existing file`() {
        val root = FakeNode("root", isDir = true)
        val original = FakeNode("b.txt", isDir = false)
        root.children[original.name] = original
        val result = writeEntryToTreeGeneric(
            root, "b.txt", true, "new".byteInputStream(), longArrayOf(1024),
            TreeOps(
                findChild = { dir, name -> dir.children[name] },
                createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
                isDirectory = { it.isDir },
                delete = { node -> root.children.remove(node.name) != null },
                createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
                openOutput = { null },
                rename = { _, _, _ -> false },
            ),
        )
        assertTrue(result.error!!.contains("original preserved"))
        assertTrue(root.children["b.txt"] === original)
        assertEquals(1, root.children.size)
    }

    @Test fun `failed replacement rename rolls back original`() {
        val root = FakeNode("root", isDir = true)
        val original = FakeNode("b.txt", isDir = false)
        root.children[original.name] = original
        var renameCount = 0
        val result = writeEntryToTreeGeneric(
            root, "b.txt", true, "new".byteInputStream(), longArrayOf(1024),
            TreeOps(
                findChild = { dir, name -> dir.children[name] },
                createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
                isDirectory = { it.isDir },
                delete = { node -> root.children.remove(node.name) != null },
                createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
                openOutput = { java.io.ByteArrayOutputStream() },
                rename = { dir, node, newName ->
                    renameCount++
                    if (renameCount == 2 || dir.children.containsKey(newName)) false else {
                        dir.children.remove(node.name)
                        node.name = newName
                        dir.children[newName] = node
                        true
                    }
                },
            ),
        )
        assertTrue(result.error!!.contains("original restored"))
        assertTrue(root.children["b.txt"] === original)
        assertEquals(1, root.children.size)
    }

    @Test fun `list_zip_contents guards system paths and caps entries`() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '/')
        val blocked = obj(execTool(
            listZipContentsTool(NULL_CONTEXT),
            """{"source":"/system/etc/archive.zip"}""",
        ))
        assertEquals(
            "path_blocked",
            blocked["data"]!!.jsonObject["error"]?.jsonPrimitive?.content,
        )

        val zipFile = File(tmp.root, "many.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            for (i in 1..3) {
                zos.putNextEntry(ZipEntry("f$i.txt"))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
        }
        val capped = obj(execTool(
            listZipContentsTool(NULL_CONTEXT, maxEntries = 2),
            """{"source":"file://${jp(zipFile.absolutePath)}"}""",
        ))
        assertEquals(2, capped["entries"]!!.jsonArray.size)
        assertEquals(3, capped["total_entries"]!!.jsonPrimitive.content.toInt())
        assertTrue(capped["truncated"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test fun `SAF cancellation opening a new output deletes the partial file and propagates`() {
        val root = FakeNode("root", isDir = true)
        val cancellation = kotlinx.coroutines.CancellationException("cancel open")
        val thrown = try {
            writeEntryToTreeGeneric(
                root, "a.txt", false, "data".byteInputStream(), longArrayOf(1024),
                TreeOps(
                    findChild = { dir, name -> dir.children[name] },
                    createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
                    isDirectory = { it.isDir },
                    delete = { node -> root.children.remove(node.name) != null },
                    createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
                    openOutput = { throw cancellation },
                ),
            )
            null
        } catch (failure: kotlinx.coroutines.CancellationException) {
            failure
        }
        assertTrue(thrown === cancellation)
        assertTrue(root.children.isEmpty())
    }

    @Test fun `SAF cancellation during replacement rename restores original and propagates`() {
        val root = FakeNode("root", isDir = true)
        val original = FakeNode("b.txt", isDir = false)
        root.children[original.name] = original
        val cancellation = kotlinx.coroutines.CancellationException("cancel rename")
        var renameCount = 0
        val thrown = try {
            writeEntryToTreeGeneric(
                root, "b.txt", true, "new".byteInputStream(), longArrayOf(1024),
                TreeOps(
                    findChild = { dir, name -> dir.children[name] },
                    createDirectory = { dir, name -> FakeNode(name, true).also { dir.children[name] = it } },
                    isDirectory = { it.isDir },
                    delete = { node -> root.children.remove(node.name) != null },
                    createFile = { dir, name -> FakeNode(name, false).also { dir.children[name] = it } },
                    openOutput = { java.io.ByteArrayOutputStream() },
                    rename = { dir, node, newName ->
                        renameCount++
                        if (renameCount == 2) throw cancellation
                        if (dir.children.containsKey(newName)) false else {
                            dir.children.remove(node.name)
                            node.name = newName
                            dir.children[newName] = node
                            true
                        }
                    },
                ),
            )
            null
        } catch (failure: kotlinx.coroutines.CancellationException) {
            failure
        }
        assertTrue(thrown === cancellation)
        assertTrue(root.children["b.txt"] === original)
        assertEquals(1, root.children.size)
    }

    @Test fun `normalizeArchivePath boundary values`() {
        // content:// passes through untouched apart from trailing whitespace
        assertEquals(
            "content://tree/primary%3ADownload",
            normalizeArchivePath("content://tree/primary%3ADownload  "),
        )
        // file:// prefix is stripped, surrounding whitespace trimmed
        assertEquals("/tmp/a.zip", normalizeArchivePath("file:///tmp/a.zip"))
        assertEquals("/tmp/a.zip", normalizeArchivePath("  /tmp/a.zip  "))
        // bare file:// collapses to root, empty/blank stay empty (callers reject)
        assertEquals("/", normalizeArchivePath("file://"))
        assertEquals("", normalizeArchivePath(""))
        assertEquals("", normalizeArchivePath("   "))
    }
}
