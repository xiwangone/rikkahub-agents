package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareToolTest {

    // Success path requires Context.startActivity — instrumented test required.

    @Test
    fun `share returns error when both text and url are missing`() {
        val tool = shareTool(NULL_CONTEXT)
        val result = execTool(tool, """{}""")
        assertTrue(
            "expected error envelope, got: $result",
            result.contains("\"error\"") && result.contains("at least one of text or url")
        )
    }

    @Test
    fun `share size validation bounds text url and subject`() {
        assertNull(validateShareSize("hello", "https://example.com", "hi"))
        assertNull(validateShareSize("a".repeat(SHARE_MAX_TEXT_CHARS), null, null))
        assertTrue(validateShareSize("a".repeat(SHARE_MAX_TEXT_CHARS + 1), null, null) != null)
        // text + url combine against the same budget.
        assertTrue(
            validateShareSize(
                "a".repeat(SHARE_MAX_TEXT_CHARS - 10),
                "https://example.com/long",
                null,
            ) != null
        )
        assertTrue(validateShareSize("hi", null, "s".repeat(SHARE_MAX_SUBJECT_CHARS + 1)) != null)
    }

    @Test
    fun `share returns structured error for oversized text without launching`() {
        val tool = shareTool(NULL_CONTEXT)
        val big = "a".repeat(SHARE_MAX_TEXT_CHARS + 1)
        val result = execTool(tool, "{\"text\":\"$big\"}")
        assertTrue(
            "expected content_too_large envelope, got: ${result.take(200)}",
            result.contains("content_too_large")
        )
    }

    @Test
    fun `share returns error when text and url are both empty strings`() {
        val tool = shareTool(NULL_CONTEXT)
        val result = execTool(tool, """{"text":"","url":""}""")
        assertTrue(
            "expected error envelope, got: $result",
            result.contains("\"error\"") && result.contains("at least one of text or url")
        )
    }
}
