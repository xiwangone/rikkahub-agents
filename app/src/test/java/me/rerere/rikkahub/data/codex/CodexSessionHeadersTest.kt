package me.rerere.rikkahub.data.codex

import me.rerere.ai.provider.CustomHeader
import org.junit.Assert.assertEquals
import org.junit.Test

class CodexSessionHeadersTest {
    @Test
    fun `session headers carry the session id for prompt cache routing`() {
        assertEquals(
            listOf(
                CustomHeader("session-id", "conversation-42"),
                CustomHeader("thread-id", "conversation-42"),
                CustomHeader("x-client-request-id", "conversation-42"),
            ),
            codexSessionHeaders("conversation-42"),
        )
    }

    @Test
    fun `missing or blank session id adds no headers`() {
        assertEquals(emptyList<CustomHeader>(), codexSessionHeaders(null))
        assertEquals(emptyList<CustomHeader>(), codexSessionHeaders(""))
        assertEquals(emptyList<CustomHeader>(), codexSessionHeaders("  "))
    }
}
