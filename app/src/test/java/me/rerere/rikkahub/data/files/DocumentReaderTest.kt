package me.rerere.rikkahub.data.files

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocumentReaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun reader(): DocumentReader =
        DocumentReader(File(tempFolder.root, "cache-${System.nanoTime()}"))

    private fun document(file: File, mime: String, name: String = file.name) =
        UIMessagePart.Document(url = file.toURI().toString(), fileName = name, mime = mime)

    @Test
    fun `normalize mime type handles empty blank and malformed values`() {
        assertEquals("text/plain", normalizeMimeType("Text/Plain; charset=utf-8"))
        assertEquals("application/pdf", normalizeMimeType(" application/pdf "))
        assertEquals("", normalizeMimeType(""))
        assertEquals("text/*", normalizeMimeType("text/*"))
    }

    // ---- content sniffing ----

    @Test
    fun `detects utf8 chinese and ansi escapes as text`() {
        assertEquals(
            Charsets.UTF_8,
            detectTextCharset(ByteArrayInputStream("hello 世界".toByteArray(Charsets.UTF_8))),
        )
        assertEquals(
            Charsets.UTF_8,
            detectTextCharset(ByteArrayInputStream("\u001B[31mred\u001B[0m\n".toByteArray())),
        )
        assertEquals(Charsets.UTF_8, detectTextCharset(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun `detects utf16 with and without bom`() {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "hello".toByteArray(Charset.forName("UTF-16LE"))
        assertEquals("UTF-16LE", detectTextCharset(ByteArrayInputStream(bom))?.name())
        val noBom = "hello world, plain ascii in utf16".toByteArray(Charset.forName("UTF-16LE"))
        assertEquals("UTF-16LE", detectTextCharset(ByteArrayInputStream(noBom))?.name())
        val be = "hello world, plain ascii in utf16".toByteArray(Charset.forName("UTF-16BE"))
        assertEquals("UTF-16BE", detectTextCharset(ByteArrayInputStream(be))?.name())
    }

    @Test
    fun `detects gbk chinese but not latin1 or binary`() {
        val gbk = Charset.forName("GBK")
        assertEquals(gbk, detectTextCharset(ByteArrayInputStream("中文文档内容测试".toByteArray(gbk))))
        val latin1 = "café résumé naïve façade".toByteArray(Charset.forName("ISO-8859-1"))
        assertNull(detectTextCharset(ByteArrayInputStream(latin1)))
        val binary = ByteArray(4096) { index -> (index * 37 % 256).toByte() }
        assertNull(detectTextCharset(ByteArrayInputStream(binary)))
        assertNull(detectTextCharset(ByteArrayInputStream(byteArrayOf(1, 2, 0, 3, 4))))
    }

    @Test
    fun `sniffing reads a slow stream fully`() {
        val bytes = "x".repeat(9000).toByteArray()
        val slow = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= bytes.size) return -1
                val count = minOf(7, len, bytes.size - pos)
                System.arraycopy(bytes, pos, b, off, count)
                pos += count
                return count
            }
        }
        assertEquals(Charsets.UTF_8, detectTextCharset(slow))
    }

    // ---- snapshot / plain text ----

    @Test
    fun `snapshot keeps full text within retain bound and excerpts beyond it`() {
        val content = "HEAD_MARK" + "x".repeat(50_000) + "TAIL_MARK"
        val file = tempFolder.newFile("big.dat").apply { writeText(content) }
        val result = reader().snapshot(document(file, "application/octet-stream"), retainChars = 8_000)
        val snapshot = (result as DocumentSnapshotResult.Text).snapshot
        assertEquals(content.length.toLong(), snapshot.totalChars)
        assertNull(snapshot.fullText)
        assertTrue(snapshot.excerpt.contains("HEAD_MARK"))
        assertTrue(snapshot.excerpt.contains("TAIL_MARK"))
        assertTrue(snapshot.excerpt.length <= 2_000 + "\n...\n".length)
    }

    @Test
    fun `snapshot reads utf16 and gbk text files`() {
        val utf16 = tempFolder.newFile("note.eml").apply {
            writeBytes(
                byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
                    "Subject: hi\nbody".toByteArray(Charset.forName("UTF-16LE")),
            )
        }
        val utf16Result = reader().snapshot(document(utf16, "message/rfc822"), retainChars = 8_000)
        assertEquals(
            "Subject: hi\nbody",
            (utf16Result as DocumentSnapshotResult.Text).snapshot.fullText,
        )

        val gbk = Charset.forName("GBK")
        val gbkFile = tempFolder.newFile("gbk.txt").apply {
            writeBytes("中文文档内容".toByteArray(gbk))
        }
        val gbkResult = reader().snapshot(document(gbkFile, "text/plain"), retainChars = 8_000)
        assertEquals("中文文档内容", (gbkResult as DocumentSnapshotResult.Text).snapshot.fullText)
    }

    @Test
    fun `binary content is binary whatever the name or mime says`() {
        val xlsx = tempFolder.newFile("sheet.xlsx").apply {
            ZipOutputStream(outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("xl/workbook.xml"))
                zip.write("<workbook/>".toByteArray())
                zip.closeEntry()
            }
        }
        val mime = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        assertEquals(DocumentSnapshotResult.Binary, reader().snapshot(document(xlsx, mime), 8_000))

        val disguised = tempFolder.newFile("fake.txt").apply {
            writeBytes(ByteArray(2048) { index -> (index * 91 % 256).toByte() })
        }
        assertEquals(
            DocumentSnapshotResult.Binary,
            reader().snapshot(document(disguised, "text/plain"), 8_000),
        )
    }

    @Test
    fun `missing file is unreadable and short id is stable`() {
        val missing = File(tempFolder.root, "gone.txt")
        val doc = document(missing, "text/plain")
        assertTrue(reader().snapshot(doc, 8_000) is DocumentSnapshotResult.Unreadable)
        assertEquals(doc.documentShortId, document(missing, "text/plain", "other.txt").documentShortId)
        assertEquals(8, doc.documentShortId.length)
    }

    @Test
    fun `hasLongText follows the inline limit`() {
        val file = tempFolder.newFile("long.txt").apply { writeText("x".repeat(9_000)) }
        val doc = document(file, "text/plain")
        assertTrue(reader().hasLongText(doc, 8_000))
        assertFalse(reader().hasLongText(doc, 9_000))
        val binary = tempFolder.newFile("bin.dat").apply {
            writeBytes(ByteArray(9_000) { index -> (index * 53 % 256).toByte() })
        }
        assertFalse(reader().hasLongText(document(binary, "application/octet-stream"), 8_000))
    }

    // ---- range reads ----

    @Test
    fun `range paging reassembles the whole text`() {
        val content = (1..500).joinToString("\n") { "line $it " + "y".repeat(37) }
        var offset = 0L
        val rebuilt = StringBuilder()
        while (true) {
            val range = readTextRange(StringReader(content), offset, maxChars = 1_000)
            assertEquals(content.length.toLong(), range.totalChars)
            rebuilt.append(range.text)
            if (range.endOffset >= range.totalChars) break
            assertTrue(range.endOffset > offset)
            offset = range.endOffset
        }
        assertEquals(content, rebuilt.toString())
    }

    @Test
    fun `range never splits a surrogate pair`() {
        val content = "a".repeat(99) + "\uD83D\uDE00" + "b".repeat(100)
        val first = readTextRange(StringReader(content), offset = 0, maxChars = 100)
        assertEquals(99L, first.endOffset)
        assertFalse(first.text.endsWith("\uD83D"))
        val second = readTextRange(StringReader(content), offset = first.endOffset, maxChars = 100)
        assertTrue(second.text.startsWith("\uD83D\uDE00"))
        // Offset landing on the low surrogate backs up to the pair start.
        val inside = readTextRange(StringReader(content), offset = 100, maxChars = 10)
        assertEquals(99L, inside.startOffset)
        assertTrue(inside.text.startsWith("\uD83D\uDE00"))
    }

    @Test
    fun `range beyond the end is empty with the total`() {
        val range = readTextRange(StringReader("hello"), offset = 99, maxChars = 10)
        assertEquals("", range.text)
        assertEquals(5L, range.totalChars)
    }

    // ---- search ----

    @Test
    fun `search is literal case insensitive and crosses lines`() {
        val content = "Alpha\nbeta GAMMA delta\nalpha beta\nprice is 1.50 (approx)"
        val result = searchText(StringReader(content), "alpha beta", offset = 0, maxResults = 20)
        assertEquals(2L, result.totalMatches)
        assertEquals(0L, result.matches[0].offset)
        val literal = searchText(StringReader(content), "1.50 (approx)", offset = 0, maxResults = 20)
        assertEquals(1L, literal.totalMatches)
        val regexChars = searchText(StringReader(content), "a.*a", offset = 0, maxResults = 20)
        assertEquals(0L, regexChars.totalMatches)
    }

    @Test
    fun `search allows optional whitespace between ideographs`() {
        val content = "这 是 一 份 中 文 文 档，内容完整。"
        val result = searchText(StringReader(content), "中文文档", offset = 0, maxResults = 20)
        assertEquals(1L, result.totalMatches)
        assertTrue(result.matches[0].snippet.contains("中"))
    }

    @Test
    fun `search reports sections and pages past the result cap`() {
        val builder = StringBuilder("---Page 1:\nintro\n---Page 2:\n")
        repeat(30) { index -> builder.append("needle $index\n") }
        builder.append("## Slide 7\nneedle last\n")
        val content = builder.toString()
        val first = searchText(StringReader(content), "needle", offset = 0, maxResults = 20)
        assertEquals(31L, first.totalMatches)
        assertEquals(20, first.matches.size)
        assertEquals("page 2", first.matches[0].section)
        val nextOffset = requireNotNull(first.nextOffset)
        val rest = searchText(StringReader(content), "needle", offset = nextOffset, maxResults = 20)
        assertEquals(11L, rest.totalMatches)
        assertEquals("slide 7", rest.matches.last().section)
    }

    @Test
    fun `search streams across chunk boundaries`() {
        val content = "x".repeat(20_000) + " boundary needle here " + "y".repeat(20_000) +
            " boundary needle again"
        val result = searchText(StringReader(content), "boundary needle", offset = 0, maxResults = 20)
        assertEquals(2L, result.totalMatches)
        assertEquals(content.length.toLong(), result.totalChars)
    }

    // ---- parser cache ----

    // Parser-backed formats use a fake extractor in unit tests: the real
    // parsers need Android/native libraries that JVM tests do not have.
    private fun fakeParserReader(cacheDir: File): DocumentReader =
        DocumentReader(cacheDir) { file, _ -> file.readText() }

    private fun docxFile(name: String, text: String): File =
        tempFolder.newFile(name).apply { writeText(text) }

    @Test
    fun `parser extraction is cached and invalidated by file change`() {
        val cacheDir = tempFolder.newFolder("cache2")
        val reader = fakeParserReader(cacheDir)
        val mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        val file = docxFile("report.docx", "quarterly numbers")
        val first = reader.snapshot(document(file, mime), retainChars = 8_000)
        assertTrue(
            (first as DocumentSnapshotResult.Text).snapshot.fullText.orEmpty()
                .contains("quarterly numbers"),
        )
        val cacheFiles = File(cacheDir, "document_text").listFiles().orEmpty()
        assertEquals(1, cacheFiles.size)

        // Same content again: cache hit, still one cache file.
        reader.snapshot(document(file, mime), retainChars = 8_000)
        assertEquals(1, File(cacheDir, "document_text").listFiles().orEmpty().size)

        // Changed file (different length): new extraction, new cache entry.
        val changed = docxFile("report2.docx", "revised quarterly numbers with more text")
        file.writeBytes(changed.readBytes())
        file.setLastModified(System.currentTimeMillis() + 10_000)
        val second = reader.snapshot(document(file, mime), retainChars = 8_000)
        assertTrue(
            (second as DocumentSnapshotResult.Text).snapshot.fullText.orEmpty()
                .contains("revised quarterly"),
        )
    }

    @Test
    fun `parser failure is not cached and text renamed as pdf still reads`() {
        val cacheDir = tempFolder.newFolder("cache3")
        val reader = DocumentReader(cacheDir) { _, _ -> "Error parsing document: broken" }
        val broken = tempFolder.newFile("broken.pdf").apply {
            writeBytes(ByteArray(1024) { index -> (index * 31 % 256).toByte() })
        }
        val result = reader.snapshot(document(broken, "application/pdf"), retainChars = 8_000)
        assertTrue(result is DocumentSnapshotResult.Unreadable)
        assertTrue(File(cacheDir, "document_text").listFiles().orEmpty().isEmpty())

        val renamed = tempFolder.newFile("notes.pdf").apply { writeText("plain notes here") }
        val renamedResult = reader.snapshot(document(renamed, "application/pdf"), retainChars = 8_000)
        assertEquals(
            "plain notes here",
            (renamedResult as DocumentSnapshotResult.Text).snapshot.fullText,
        )
    }

    @Test
    fun `forget removes only the deleted attachment cache`() {
        val cacheDir = tempFolder.newFolder("cache4")
        val reader = fakeParserReader(cacheDir)
        val mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        val first = docxFile("first.docx", "first document")
        val second = docxFile("second.docx", "second document")
        reader.snapshot(document(first, mime), retainChars = 8_000)
        reader.snapshot(document(second, mime), retainChars = 8_000)
        assertEquals(2, File(cacheDir, "document_text").listFiles().orEmpty().size)
        reader.forget(listOf(first))
        assertEquals(1, File(cacheDir, "document_text").listFiles().orEmpty().size)
    }
}
