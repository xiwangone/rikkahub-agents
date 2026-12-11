package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramMalformedJsonTest {

    @Test
    fun `clarify questions degrade on malformed shapes`() {
        assertTrue(parseClarifyQuestionsJson("[]").isEmpty())
        assertTrue(parseClarifyQuestionsJson("""{"questions":"bad"}""").isEmpty())
        assertTrue(parseClarifyQuestionsJson("not json").isEmpty())
        // Numeric question text is skipped, the well-formed sibling survives.
        val parsed = parseClarifyQuestionsJson(
            """{"questions":[{"question":123},{"question":"Pick one?","id":7,""" +
                """"options":"bad"}]}"""
        )
        assertEquals(1, parsed.size)
        assertEquals("Pick one?", parsed[0].text)
        assertEquals("q1", parsed[0].id)
        assertTrue(parsed[0].options.isEmpty())
    }

    @Test
    fun `clarify options drop non string entries`() {
        val parsed = parseClarifyQuestionsJson(
            """{"questions":[{"question":"Pick?","id":"a",""" +
                """"options":["yes",42,{"x":1},null,"no"]}]}"""
        )
        assertEquals(listOf("yes", "no"), parsed[0].options)
    }

    @Test
    fun `tool output classification survives container valued fields`() {
        // Container-valued envelope fields must not throw while rendering.
        val (icon, _) = classifyToolOutput(
            true,
            """{"error":{"code":1},"success":{},"exit_code":[],"stdout":{},"count":[]}""",
        )
        assertEquals("✅", icon)
        val (failIcon, hint) = classifyToolOutput(true, """{"error":"boom"}""")
        assertEquals("❌", failIcon)
        assertEquals("boom", hint)
    }
}
