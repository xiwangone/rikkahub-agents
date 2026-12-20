package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WriteFileToolUtf8Test {

    @Test
    fun `valid utf8 decodes`() {
        assertEquals("hello", decodeUtf8Strict("hello".toByteArray(Charsets.UTF_8)))
        assertEquals("", decodeUtf8Strict(ByteArray(0)))
    }

    @Test
    fun `invalid utf8 is rejected instead of replaced`() {
        // GBK-encoded bytes and a truncated UTF-8 sequence are not UTF-8.
        assertNull(decodeUtf8Strict(byteArrayOf(0xD6.toByte(), 0xD0.toByte())))
        assertNull(decodeUtf8Strict(byteArrayOf(0xE4.toByte(), 0xB8.toByte())))
        assertNull(decodeUtf8Strict(byteArrayOf(0x61, 0xFF.toByte(), 0x62)))
    }
}
