package me.rerere.document

import android.app.Application

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class DocxParserTest {

    @Test
    fun `missing document xml returns descriptive message`() {
        val tmp = File.createTempFile("empty_docx", ".docx")
        try {
            ZipOutputStream(tmp.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("[Content_Types].xml"))
                zos.write("<Types/>".toByteArray())
                zos.closeEntry()
            }
            val parsed = DocxParser.parse(tmp)
            assertTrue(parsed.contains("Unable to find document content"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `large table cell payload is bounded before markdown rendering`() {
        val payload = "x".repeat(1_100_000)
        val cells = List(6) {
            "<w:tc><w:p><w:r><w:t>$payload</w:t></w:r></w:p></w:tc>"
        }.joinToString("")
        val xml = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:tbl><w:tr>$cells</w:tr></w:tbl></w:body></w:document>"
        val tmp = File.createTempFile("large_table", ".docx")
        try {
            ZipOutputStream(tmp.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("word/document.xml"))
                zos.write(xml.toByteArray())
                zos.closeEntry()
            }
            val parsed = DocxParser.parse(tmp)
            assertTrue(parsed.take(200), parsed.contains("[Truncated: showing first 5000000 characters]"))
            assertTrue(parsed.length <= 5_000_100)
        } finally {
            tmp.delete()
        }
    }
    @Test
    fun `corrupt archive returns IO error message instead of throwing`() {
        val tmp = File.createTempFile("corrupt_docx", ".docx")
        try {
            tmp.writeText("not a zip archive")
            val parsed = DocxParser.parse(tmp)
            assertTrue(parsed.startsWith("Error parsing DOCX file:"))
        } finally {
            tmp.delete()
        }
    }
}
