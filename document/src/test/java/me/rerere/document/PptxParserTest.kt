package me.rerere.document

import android.app.Application

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class PptxParserTest {
    private fun parseSlide(slideXml: String): String {
        val tmp = File.createTempFile("large_slide", ".pptx")
        try {
            ZipOutputStream(tmp.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("ppt/slides/slide1.xml"))
                zos.write(slideXml.toByteArray())
                zos.closeEntry()
            }
            return PptxParser.parse(tmp)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `large shape text is bounded before slide truncation`() {
        val payload = "x".repeat(1_100_000)
        val parsed = parseSlide(
            "<p:sld xmlns:p=\"p\" xmlns:a=\"a\"><p:sp><p:txBody>" +
                "<a:p><a:r><a:t>$payload</a:t></a:r></a:p></p:txBody></p:sp></p:sld>",
        )
        assertTrue(parsed.take(200), parsed.contains("[Truncated slide]"))
        assertTrue(parsed.length <= 1_000_100)
    }

    @Test
    fun `large table cell text is bounded before markdown rendering`() {
        val payload = "x".repeat(1_100_000)
        val parsed = parseSlide(
            "<p:sld xmlns:p=\"p\" xmlns:a=\"a\"><p:graphicFrame><a:tbl>" +
                "<a:tr><a:tc><a:p><a:r><a:t>$payload</a:t></a:r></a:p></a:tc></a:tr>" +
                "</a:tbl></p:graphicFrame></p:sld>",
        )
        assertTrue(parsed.take(200), parsed.contains("[Truncated slide]"))
        assertTrue(parsed.length <= 1_000_100)
    }
}
