package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.nio.charset.Charset
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private fun invokeWrite(tool: Tool, args: String): JsonObject {
    val text = runBlocking {
        (tool.execute(Json.parseToJsonElement(args)) as? List<*>)
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.first()?.text ?: "{}"
    }
    return Json.parseToJsonElement(text).jsonObject
}

private fun errorCode(result: JsonObject): String? =
    result["data"]?.jsonObject?.get("error")?.jsonPrimitive?.content

class WriteFileToolEncodingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // Two CJK chars via escapes: GBK bytes D6D0 CEC4, UTF-8 E4B8AD E69687.
    private val cjk = "\u4e2d\u6587"

    @Test fun `resolveWriteCharset accepts the supported family only`() {
        assertEquals(Charsets.UTF_8, resolveWriteCharset(null))
        assertEquals(Charsets.UTF_8, resolveWriteCharset("utf8"))
        assertEquals(Charset.forName("GBK"), resolveWriteCharset("gbk"))
        assertEquals(Charsets.UTF_16, resolveWriteCharset("UTF-16"))
        assertEquals(Charsets.UTF_16LE, resolveWriteCharset("utf_16le"))
        assertEquals(Charsets.UTF_16BE, resolveWriteCharset("UTF-16BE"))
        assertNull(resolveWriteCharset("shift_jis"))
        assertNull(resolveWriteCharset("latin1"))
    }

    @Test fun `encodeTextStrict refuses unmappable characters instead of replacing`() {
        val gbk = Charset.forName("GBK")
        assertArrayEquals(
            byteArrayOf(0xD6.toByte(), 0xD0.toByte(), 0xCE.toByte(), 0xC4.toByte()),
            encodeTextStrict(cjk, gbk),
        )
        // Emoji has no GBK mapping: strict encode must fail, not write '?'.
        assertNull(encodeTextStrict("\uD83D\uDE00", gbk))
        assertArrayEquals(cjk.toByteArray(Charsets.UTF_8), encodeTextStrict(cjk, Charsets.UTF_8))
    }

    @Test fun `write_text_file writes GBK bytes and reports encoding`() {
        val target = File(tmp.root, "gbk.txt")
        val result = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"$cjk","encoding":"GBK"}""",
        )
        assertTrue(result.getValue("success").jsonPrimitive.boolean)
        assertEquals("GBK", result.getValue("encoding").jsonPrimitive.content)
        assertArrayEquals(
            byteArrayOf(0xD6.toByte(), 0xD0.toByte(), 0xCE.toByte(), 0xC4.toByte()),
            target.readBytes(),
        )
        // Read side decodes the same bytes back with its encoding hint.
        assertEquals(cjk, String(target.readBytes(), Charset.forName("GBK")))
    }

    @Test fun `write_text_file writes UTF-16 with BOM and UTF-16LE without`() {
        val bom = File(tmp.root, "utf16.txt")
        val r1 = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${bom.absolutePath}","content":"ab","encoding":"UTF-16"}""",
        )
        assertTrue(r1.getValue("success").jsonPrimitive.boolean)
        assertArrayEquals(
            byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0, 0x61, 0, 0x62),
            bom.readBytes(),
        )
        val le = File(tmp.root, "utf16le.txt")
        val r2 = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${le.absolutePath}","content":"ab","encoding":"UTF-16LE"}""",
        )
        assertTrue(r2.getValue("success").jsonPrimitive.boolean)
        assertArrayEquals(byteArrayOf(0x61, 0, 0x62, 0), le.readBytes())
    }

    @Test fun `write_text_file refuses unknown encoding and unmappable content`() {
        val target = File(tmp.root, "bad.txt")
        val unknown = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"x","encoding":"shift_jis"}""",
        )
        assertEquals("invalid_encoding", errorCode(unknown))
        assertFalse(target.exists())
        val unmappable = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"\uD83D\uDE00","encoding":"GBK"}""",
        )
        assertEquals("encoding_unmappable", errorCode(unmappable))
        assertFalse(target.exists())
    }

    @Test fun `write_text_file full write caps at 1 MiB and writes nothing over cap`() {
        val target = File(tmp.root, "big.txt")
        val over = "a".repeat(MAX_FULL_WRITE_BYTES + 1)
        val result = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"$over","overwrite":true}""",
        )
        assertEquals("content_too_large", errorCode(result))
        val hint = result.getValue("data").jsonObject["hint"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(hint.contains("append=true"))
        assertTrue(hint.contains("old_text"))
        assertFalse(target.exists())
    }

    @Test fun `write_text_file accepts exactly 1 MiB and append chunks under cap`() {
        val target = File(tmp.root, "exact.txt")
        val exact = "a".repeat(MAX_FULL_WRITE_BYTES)
        val r1 = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"$exact","overwrite":true}""",
        )
        assertTrue(r1.getValue("success").jsonPrimitive.boolean)
        assertEquals(MAX_FULL_WRITE_BYTES.toLong(), target.length())
        // Each append chunk is capped per call, not by resulting file size.
        val r2 = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"tail","append":true}""",
        )
        assertTrue(r2.getValue("success").jsonPrimitive.boolean)
        assertEquals(MAX_FULL_WRITE_BYTES + 4L, target.length())
    }

    @Test fun `write_text_file edit mode and UTF-16 append refuse non-UTF8 encoding`() {
        val target = File(tmp.root, "edit.txt")
        target.writeText("alpha beta")
        val edit = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","old_text":"beta","new_text":"BETA","encoding":"GBK"}""",
        )
        assertEquals("invalid_encoding", errorCode(edit))
        assertEquals("alpha beta", target.readText())
        val append = invokeWrite(
            writeTextFileTool(NULL_CONTEXT),
            """{"path":"${target.absolutePath}","content":"x","append":true,"encoding":"UTF-16"}""",
        )
        assertEquals("invalid_encoding", errorCode(append))
        assertEquals("alpha beta", target.readText())
    }
}
