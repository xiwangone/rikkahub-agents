package me.rerere.common.http

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 字符串闭合判定与一元链深度的边界：未闭合串拒绝，超长一元链干净失败不栈溢出。 */
class JsonExpressionFollowupTest {

    @Test
    fun `single quote is not a valid empty string`() {
        assertFalse(isJsonExprValid("\""))
    }

    @Test
    fun `trailing escaped quote does not close the string`() {
        assertFalse(isJsonExprValid("\"abc\\\""))
        assertFalse(isJsonExprValid("\"\\\""))
    }

    @Test
    fun `unterminated string is invalid`() {
        assertFalse(isJsonExprValid("\"abc"))
    }

    @Test
    fun `closed strings stay valid`() {
        assertTrue(isJsonExprValid("\"\""))
        assertTrue(isJsonExprValid("\"a\\\"b\""))
        assertTrue(isJsonExprValid("\"a\\\\\""))
        assertEquals("", evaluateJsonExpr("\"\"", JsonObject(emptyMap())))
        assertEquals("a\"b", evaluateJsonExpr("\"a\\\"b\"", JsonObject(emptyMap())))
    }

    @Test
    fun `overlong unary chain fails cleanly instead of overflowing`() {
        assertFalse(isJsonExprValid("-".repeat(300) + "1"))
        assertFalse(isJsonExprValid("+".repeat(300) + "1"))
    }

    @Test
    fun `short unary chain still evaluates`() {
        assertEquals("1", evaluateJsonExpr("--1", JsonObject(emptyMap())))
        assertEquals("1", evaluateJsonExpr("---1 + 2", JsonObject(emptyMap())))
    }
}
