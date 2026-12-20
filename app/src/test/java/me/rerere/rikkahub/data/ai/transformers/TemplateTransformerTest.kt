package me.rerere.rikkahub.data.ai.transformers

import io.pebbletemplates.pebble.error.PebbleException
import io.pebbletemplates.pebble.loader.StringLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.StringWriter

/**
 * Rendering contract for assistant message templates.
 *
 * The context mirrors TemplateTransformer: message, role, time and date are
 * all plain strings. The engine comes from buildTemplateEngine so these
 * tests also pin its configuration, including the default method access
 * validation that rejects types which were never registered.
 */
class TemplateTransformerTest {

    class Holder {
        fun reveal(): String = "revealed-value"
    }

    private fun render(
        template: String,
        context: Map<String, Any> = mapOf(
            "message" to "hello",
            "role" to "user",
            "time" to "10:30",
            "date" to "2026-12-20",
        ),
    ): String {
        val engine = buildTemplateEngine(loader = StringLoader())
        val result = StringWriter()
        engine.getTemplate(template).evaluate(result, context)
        return result.toString()
    }

    @Test
    fun `default template renders the message unchanged`() {
        assertEquals("hello", render("{{ message }}"))
    }

    @Test
    fun `all four context variables render`() {
        assertEquals(
            "user|2026-12-20|10:30|hello",
            render("{{ role }}|{{ date }}|{{ time }}|{{ message }}"),
        )
    }

    @Test
    fun `role conditional string method and filter render`() {
        val template = "{% if role == 'user' %}{{ message.trim() | upper }}{% endif %}"
        val context = mapOf<String, Any>(
            "message" to "  hello  ",
            "role" to "user",
            "time" to "10:30",
            "date" to "2026-12-20",
        )
        assertEquals("HELLO", render(template, context))
    }

    @Test
    fun `message markup is not escaped`() {
        val context = mapOf<String, Any>(
            "message" to "<b>hello</b>",
            "role" to "user",
            "time" to "10:30",
            "date" to "2026-12-20",
        )
        assertEquals("<b>hello</b>", render("{{ message }}", context))
    }

    @Test
    fun `first filter on an empty message renders empty`() {
        val context = mapOf<String, Any>(
            "message" to "",
            "role" to "user",
            "time" to "10:30",
            "date" to "2026-12-20",
        )
        assertEquals("", render("{{ message | first }}", context))
    }

    @Test
    fun `method access on an unregistered type is rejected`() {
        val context = mapOf<String, Any>("holder" to Holder())
        assertThrows(PebbleException::class.java) {
            render("{{ holder.reveal() }}", context)
        }
    }

    @Test
    fun `reflection through a string variable is rejected`() {
        assertThrows(PebbleException::class.java) {
            render("{{ message.class.forName('java.lang.Runtime') }}")
        }
    }
}
