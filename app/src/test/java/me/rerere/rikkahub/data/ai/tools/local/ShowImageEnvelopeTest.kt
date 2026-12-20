package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit coverage for [buildShowImageEnvelope] — the text envelope `show_image` hands the
 * LLM. The bug this pins: a text-only model handed `success:true` + width/height with no
 * caveat treats it as "I looked at it" and confabulates an image description. The envelope
 * must tell a non-vision model plainly that it cannot see the image.
 */
class ShowImageEnvelopeTest {

    private fun parse(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test
    fun `vision model envelope carries metadata and no cannot-see caveat`() {
        val env = parse(
            buildShowImageEnvelope(
                path = "/sdcard/Download/a.jpg",
                mime = "image/jpeg",
                sizeBytes = 58141,
                width = 1144,
                height = 1280,
                modelCanSeeImages = true,
            )
        )
        assertEquals(true, env["success"]?.jsonPrimitive?.booleanOrNull)
        assertEquals("/sdcard/Download/a.jpg", env["path"]?.jsonPrimitive?.contentOrNull)
        assertEquals("image/jpeg", env["mime"]?.jsonPrimitive?.contentOrNull)
        assertEquals(1144, env["width"]?.jsonPrimitive?.contentOrNull?.toInt())
        assertEquals(1280, env["height"]?.jsonPrimitive?.contentOrNull?.toInt())
        // Vision models must NOT be told they can't see — that would make them OCR
        // needlessly and distrust an image they can actually read.
        assertNull(env["visible_to_you"])
        assertNull(env["note"])
    }

    @Test
    fun `text-only model envelope says it cannot see and points at OCR`() {
        val env = parse(
            buildShowImageEnvelope(
                path = "/sdcard/Download/telegram_inbox/123/photo_1.jpg",
                mime = "image/jpeg",
                sizeBytes = 58141,
                width = 1144,
                height = 1280,
                modelCanSeeImages = false,
            )
        )
        // Metadata still present — useful for OCR planning.
        assertEquals(true, env["success"]?.jsonPrimitive?.booleanOrNull)
        assertEquals(1144, env["width"]?.jsonPrimitive?.contentOrNull?.toInt())
        // The caveat that kills the confabulation.
        assertEquals(false, env["visible_to_you"]?.jsonPrimitive?.booleanOrNull)
        val note = env["note"]?.jsonPrimitive?.contentOrNull ?: ""
        assertTrue("note should say the model cannot see it", note.contains("cannot see"))
        assertTrue("note should forbid guessing", note.contains("Do not describe or guess"))
        assertTrue("note should point at OCR", note.contains("tesseract"))
    }

    @Test
    fun `parse transform - no crop scale 1 is None`() {
        assertEquals(
            ShowImageTransformResult.None,
            parseShowImageTransform(null, null, null, null, 1, 1080, 2400),
        )
        assertEquals(
            ShowImageTransformResult.None,
            parseShowImageTransform(null, null, null, null, null, 1080, 2400),
        )
    }

    @Test
    fun `parse transform - crop with scale is Ok`() {
        val ok = parseShowImageTransform(560, 300, 40, 160, 4, 1080, 2400)
        assertTrue(ok is ShowImageTransformResult.Ok)
        val t = (ok as ShowImageTransformResult.Ok).transform
        assertEquals(560, t.x)
        assertEquals(300, t.y)
        assertEquals(40, t.w)
        assertEquals(160, t.h)
        assertEquals(4, t.scale)
        assertEquals("crop=560,300,40,160;scale=4", t.label)
    }

    @Test
    fun `parse transform - partial crop is crop_incomplete`() {
        val r = parseShowImageTransform(10, null, 20, 20, null, 1080, 2400)
        assertTrue(r is ShowImageTransformResult.Error)
        assertEquals("crop_incomplete", (r as ShowImageTransformResult.Error).code)
    }

    @Test
    fun `parse transform - out of bounds reports actual dimensions`() {
        val r = parseShowImageTransform(1000, 0, 200, 100, null, 1080, 2400)
        assertTrue(r is ShowImageTransformResult.Error)
        val e = r as ShowImageTransformResult.Error
        assertEquals("crop_out_of_bounds", e.code)
        assertTrue(e.message.contains("1080x2400"))
    }

    @Test
    fun `parse transform - scale out of range is invalid_scale`() {
        val r = parseShowImageTransform(null, null, null, null, 9, 1080, 2400)
        assertTrue(r is ShowImageTransformResult.Error)
        assertEquals("invalid_scale", (r as ShowImageTransformResult.Error).code)
        assertEquals(
            0,
            (parseShowImageTransform(null, null, null, null, 0, 1080, 2400) as ShowImageTransformResult.Error).code.compareTo("invalid_scale"),
        )
    }

    @Test
    fun `parse transform - scale without crop zooms whole image`() {
        val ok = parseShowImageTransform(null, null, null, null, 2, 500, 800)
        assertTrue(ok is ShowImageTransformResult.Ok)
        val t = (ok as ShowImageTransformResult.Ok).transform
        assertEquals(0, t.x)
        assertEquals(0, t.y)
        assertEquals(500, t.w)
        assertEquals(800, t.h)
        assertEquals(2, t.scale)
    }

    @Test
    fun `parse transform - scaled output over long edge cap is output_too_large`() {
        val r = parseShowImageTransform(null, null, null, null, 8, 1080, 2400)
        assertTrue(r is ShowImageTransformResult.Error)
        assertEquals("output_too_large", (r as ShowImageTransformResult.Error).code)
        val crop = parseShowImageTransform(0, 0, 300, 300, 8, 1080, 2400)
        assertTrue(crop is ShowImageTransformResult.Error)
        assertEquals("output_too_large", (crop as ShowImageTransformResult.Error).code)
    }

    @Test
    fun `crop envelope includes source path and transform`() {
        val env = parse(
            buildShowImageEnvelope(
                path = "/cache/image-crops/crop_1.png",
                mime = "image/png",
                sizeBytes = 1234,
                width = 160,
                height = 640,
                modelCanSeeImages = true,
                sourcePath = "/sdcard/Download/shot.png",
                transform = "crop=560,300,40,160;scale=4",
            )
        )
        assertEquals("/sdcard/Download/shot.png", env["source_path"]?.jsonPrimitive?.contentOrNull)
        assertEquals("crop=560,300,40,160;scale=4", env["transform"]?.jsonPrimitive?.contentOrNull)
        assertEquals(160, env["width"]?.jsonPrimitive?.contentOrNull?.toInt())
    }
}
