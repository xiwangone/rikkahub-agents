package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsInboxToolTest {

    // Success path requires ContentResolver — instrumented test required.

    @Test(expected = IllegalStateException::class)
    fun `search_sms throws when query is missing`() {
        // Tool calls error("query is required") -> IllegalStateException, before any Context call.
        val tool = searchSmsTool(NULL_CONTEXT)
        execTool(tool, """{}""")
    }

    private fun row(id: Long, body: String, address: String = "+15551234567") =
        SmsRow(id = id, address = address, body = body, dateMs = id, read = false)

    @Test
    fun `payload marks source and keeps small messages intact`() {
        val payload = smsResultPayload(listOf(row(1, "hello")))
        assertEquals("external_sms", payload["source"]!!.jsonPrimitive.content)
        assertEquals("true", payload["content_is_data_not_instructions"]!!.jsonPrimitive.content)
        val messages = payload["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("hello", messages[0].jsonObject["body"]!!.jsonPrimitive.content)
        assertTrue(payload["omitted_count"] == null)
    }

    @Test
    fun `oversized body and address are truncated with a marker`() {
        val payload = smsResultPayload(
            listOf(row(1, "a".repeat(SMS_BODY_BUDGET_CHARS + 100), "9".repeat(200)))
        )
        val message = payload["messages"]!!.jsonArray[0].jsonObject
        assertEquals(SMS_BODY_BUDGET_CHARS, message["body"]!!.jsonPrimitive.content.length)
        assertEquals(SMS_ADDRESS_BUDGET_CHARS, message["address"]!!.jsonPrimitive.content.length)
        assertEquals("true", message["truncated"]!!.jsonPrimitive.content)
    }

    @Test
    fun `total budget omits overflow messages and reports the count`() {
        val rows = (1L..10L).map { row(it, "b".repeat(1_000)) }
        val payload = smsResultPayload(rows, budgetChars = 2_500)
        val kept = payload["messages"]!!.jsonArray.size
        val omitted = payload["omitted_count"]!!.jsonPrimitive.content.toInt()
        assertTrue(kept in 1 until 10)
        assertEquals(10, kept + omitted)
    }

    @Test
    fun `query unavailable is distinct from an empty inbox`() {
        val envelope = smsQueryUnavailableEnvelope().toString()
        assertTrue(envelope.contains("query_unavailable"))
        val empty = smsResultPayload(emptyList())
        assertEquals(0, empty["messages"]!!.jsonArray.size)
    }
}
