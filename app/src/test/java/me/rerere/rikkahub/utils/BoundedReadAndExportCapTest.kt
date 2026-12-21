package me.rerere.rikkahub.utils

import me.rerere.rikkahub.ui.components.ui.MAX_EXPORT_BITMAP_PIXELS
import me.rerere.rikkahub.ui.components.ui.clampExportBitmapHeightPx
import me.rerere.rikkahub.ui.components.ui.MAX_TEXT_AREA_IMPORT_BYTES
import me.rerere.rikkahub.ui.pages.assistant.detail.MAX_ASSISTANT_IMPORT_BYTES
import me.rerere.rikkahub.ui.pages.chat.MAX_SESSION_IMPORT_BYTES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException

class BoundedReadAndExportCapTest {

    @Test
    fun `readUtf8Bounded reads within limit and rejects oversized stream`() {
        val payload = "hello-\u4e16\u754c".toByteArray(Charsets.UTF_8)
        assertEquals(
            "hello-\u4e16\u754c",
            ByteArrayInputStream(payload).readUtf8Bounded(payload.size.toLong(), "test"),
        )
        try {
            ByteArrayInputStream(payload).readUtf8Bounded((payload.size - 1).toLong(), "test")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("exceeds"))
        }
    }

    @Test
    fun `import byte caps are positive and bounded`() {
        assertEquals(32L * 1024 * 1024, MAX_SESSION_IMPORT_BYTES)
        assertEquals(2L * 1024 * 1024, MAX_TEXT_AREA_IMPORT_BYTES)
        assertEquals(4L * 1024 * 1024, MAX_ASSISTANT_IMPORT_BYTES)
    }

    @Test
    fun `clampExportBitmapHeightPx caps 3x long screenshots within pixel budget`() {
        val widthPx = 1080
        val capped = clampExportBitmapHeightPx(widthPx, 30_000)
        assertTrue(widthPx.toLong() * capped.toLong() <= MAX_EXPORT_BITMAP_PIXELS)
        assertTrue(capped < 30_000)
        // Small heights stay untouched.
        assertEquals(2400, clampExportBitmapHeightPx(widthPx, 2400))
    }
}
