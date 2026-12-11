package me.rerere.common.http

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JsonExpressionTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    // The built-in OpenRouter provider's balance is computed from this expression
    // (DefaultProviders: apiPath="/credits", resultPath="data.total_credits - data.total_usage").
    // Locks the arithmetic-on-nested-fields path so the balance widget can't silently regress.
    @Test
    fun `openrouter credits expression yields remaining balance`() {
        val body = obj("""{"data":{"total_credits":10.0,"total_usage":3.5}}""")

        assertTrue(isJsonExprValid("data.total_credits - data.total_usage"))
        assertEquals(
            6.5,
            body.getByKey("data.total_credits - data.total_usage").toDouble(),
            1e-6,
        )
    }

    @Test
    fun `plain nested key extraction`() {
        val body = obj("""{"data":{"total_usage":3.5}}""")
        assertEquals(3.5, body.getByKey("data.total_usage").toDouble(), 1e-6)
    }

    @Test
    fun `parseExpression accepts valid expressions`() {
        val valid = listOf(
            "data.total",
            "items[0].name",
            "1 + 2 * 3",
            "(a + b) / 2",
            "\"hi\" ++ name",
            "-count",
            "a x b",
            "  data.total  ",
            "(".repeat(10) + "data.total" + ")".repeat(10),
        )
        valid.forEach { input ->
            val result = parseExpression(input)
            assertTrue("expected success for: $input", result.success)
            assertNotNull("expected expr for: $input", result.expr)
            assertNull("expected no error for: $input", result.errorMessage)
        }
    }

    @Test
    fun `parseExpression rejects empty and blank input as invalid`() {
        listOf("", "   ", "\t\n").forEach { input ->
            val emptyResult = parseExpression(input)
            assertFalse(emptyResult.success)
            assertNull(emptyResult.expr)
            assertTrue(emptyResult.errorMessage.isNullOrBlank().not())
        }
    }

    @Test
    fun `parseExpression rejects malformed expressions as invalid`() {
        val malformed = listOf(
            "data.",
            "data..total",
            "data +",
            "1 ++",
            "(data",
            "()",
            "data total",
            "data[abc]",
            "data[]",
            "data[",
            "\"unterminated",
            "data @ total",
            ".data",
            "* 2",
        )
        malformed.forEach { input ->
            val result = parseExpression(input)
            assertFalse("expected failure for malformed: $input", result.success)
            assertNull("expected no expr for malformed: $input", result.expr)
            assertTrue(
                "expected error message for malformed: $input",
                result.errorMessage.isNullOrBlank().not(),
            )
        }
    }

    @Test
    fun `parseExpression rejects nesting overflow as invalid`() {
        val overflowResult = parseExpression("(".repeat(300) + "1" + ")".repeat(300))
        assertFalse(overflowResult.success)
        assertNull(overflowResult.expr)
        assertTrue(overflowResult.errorMessage.isNullOrBlank().not())
    }
}
