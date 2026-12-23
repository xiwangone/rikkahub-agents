package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import android.app.Activity
import kotlinx.serialization.json.jsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 25 — `send_sms` validation. Exercises [validateSmsArgs] directly plus the tool's
 * early-return validation path (which never reaches a Context method).
 */
class SmsSendToolTest {

    @Test fun `validate rejects blank recipient`() {
        assertEquals("recipient is required", validateSmsArgs("", "hi"))
        assertEquals("recipient is required", validateSmsArgs(null, "hi"))
    }

    @Test fun `validate rejects non-numeric recipient`() {
        assertEquals("recipient must be a phone number", validateSmsArgs("abc-xyz", "hi"))
        assertEquals("recipient must be a phone number", validateSmsArgs("+1 (555) hello", "hi"))
    }

    @Test fun `validate accepts well-formed numbers`() {
        assertNull(validateSmsArgs("+1 (555) 123-4567", "hi"))
        assertNull(validateSmsArgs("5551234567", "hi"))
    }

    @Test fun `validate rejects empty body`() {
        assertEquals("body is required", validateSmsArgs("5551234567", ""))
        assertEquals("body is required", validateSmsArgs("5551234567", null))
    }

    @Test fun `validate rejects oversized body`() {
        val tooLong = "a".repeat(4097)
        assertEquals("body must be <= 4096 characters", validateSmsArgs("5551234567", tooLong))
    }

    @Test fun `validate accepts max-length body`() {
        assertNull(validateSmsArgs("5551234567", "a".repeat(4096)))
    }

    @Test fun `tool early-returns validation error for bad recipient`() {
        val tool = smsSendTool(NULL_CONTEXT)
        val out = execTool(tool, """{"recipient":"!!!","body":"hi"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals("recipient must be a phone number", obj["message"]!!.jsonPrimitive.content)
    }

    @Test fun `tool early-returns validation error for missing body`() {
        val tool = smsSendTool(NULL_CONTEXT)
        val out = execTool(tool, """{"recipient":"5551234567"}""")
        val obj = Json.parseToJsonElement(out).jsonObject
        assertEquals("body is required", obj["message"]!!.jsonPrimitive.content)
    }

    @Test fun `outcome is sent only when every part confirmed`() {
        val ok = smsSendOutcomePayload(listOf(Activity.RESULT_OK, Activity.RESULT_OK))
        assertEquals("sent", ok["status"]!!.jsonPrimitive.content)
        assertEquals("true", ok["success"]!!.jsonPrimitive.content)
        assertEquals("2", ok["parts_sent"]!!.jsonPrimitive.content)
    }

    @Test fun `outcome distinguishes partial failure, failure and unknown`() {
        val partial = smsSendOutcomePayload(listOf(Activity.RESULT_OK, 1))
        assertEquals("partial_failure", partial["status"]!!.jsonPrimitive.content)
        assertEquals("false", partial["success"]!!.jsonPrimitive.content)
        assertEquals(1, partial["error_codes"]!!.jsonArray.size)

        val failed = smsSendOutcomePayload(listOf(2, 4))
        assertEquals("failed", failed["status"]!!.jsonPrimitive.content)
        assertEquals("0", failed["parts_sent"]!!.jsonPrimitive.content)

        // A part with no system result in time is unknown, never "sent".
        val unknown = smsSendOutcomePayload(listOf(Activity.RESULT_OK, null))
        assertEquals("unknown", unknown["status"]!!.jsonPrimitive.content)
        assertEquals("false", unknown["success"]!!.jsonPrimitive.content)
        assertEquals("1", unknown["parts_unknown"]!!.jsonPrimitive.content)
    }
}
