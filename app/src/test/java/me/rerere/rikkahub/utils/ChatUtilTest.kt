package me.rerere.rikkahub.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUtilTest {
    @Test
    fun `known document and text mime types pass without reading content`() {
        var sniffed = false
        val sniff = { sniffed = true; false }
        assertTrue(isAllowedFileType("application/pdf", sniff))
        assertTrue(isAllowedFileType("text/plain; charset=utf-8", sniff))
        assertTrue(isAllowedFileType("application/json", sniff))
        assertFalse("content must not be read when the mime type decides", sniffed)
    }

    @Test
    fun `unknown types are decided by content not extension`() {
        // .agc camera configs, .dat logs, .eml mail: text content passes.
        assertTrue(isAllowedFileType("application/octet-stream") { true })
        assertTrue(isAllowedFileType("message/rfc822") { true })
        // Binary content is rejected even though the old extension list
        // would have accepted some of these names.
        assertFalse(isAllowedFileType("application/octet-stream") { false })
        assertFalse(isAllowedFileType("application/zip") { false })
    }
}
