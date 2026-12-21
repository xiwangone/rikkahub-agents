package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

class FileEncoderBoundedTest {

    @Test
    fun `media base64 cap is 20 MiB and local read cap is 32 MiB`() {
        assertEquals(20L * 1024 * 1024, MAX_MEDIA_BASE64_BYTES)
        assertEquals(32L * 1024 * 1024, MAX_LOCAL_READ_BYTES)
    }

    @Test
    fun `checkBase64Size allows exact limit and rejects oversized file`() {
        val tmp = File.createTempFile("enc-cap-", ".bin")
        try {
            tmp.writeBytes(ByteArray(1024))
            tmp.checkBase64Size(1024L)
            try {
                tmp.checkBase64Size(1023L)
                fail("expected IllegalArgumentException for oversized file")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("base64 limit"))
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `readBytesBounded enforces hard byte cap`() {
        val data = ByteArray(100) { it.toByte() }
        assertEquals(100, ByteArrayInputStream(data).readBytesBounded(100).size)
        try {
            ByteArrayInputStream(data).readBytesBounded(99)
            fail("expected IOException when exceeding byte cap")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("99"))
        }
    }
}
