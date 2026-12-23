package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.quickScriptHistoryResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolErrorSummaryTest {

    @Test
    fun `current envelope shape is an error with its reason kept`() {
        val text = ToolErrors.envelopeFor(
            error = "invalid_argument",
            message = "no saved host: gone",
        ).toString()
        val summary = ToolErrors.errorSummary(text)
        assertTrue(summary, summary?.contains("invalid_argument") == true)
        assertTrue(summary, summary?.contains("no saved host: gone") == true)
    }

    @Test
    fun `script anomaly envelope is an error`() {
        val text = ToolErrors.envelopeFor(
            error = "script_anomaly",
            message = "Script 'check' on 'host' reported an anomaly (exit_code=1).",
        ).toString()
        assertTrue(ToolErrors.errorSummary(text)?.startsWith("script_anomaly") == true)
    }

    @Test
    fun `legacy flat and ok false payloads are errors`() {
        assertEquals(
            "not_found: missing",
            ToolErrors.errorSummary("""{"error":"not_found","detail":"missing"}"""),
        )
        assertEquals(
            "refused",
            ToolErrors.errorSummary("""{"ok":false,"message":"refused"}"""),
        )
    }

    @Test
    fun `ordinary results are not errors`() {
        assertNull(ToolErrors.errorSummary("ok"))
        assertNull(ToolErrors.errorSummary("""{"ok":true,"exit_code":0}"""))
        assertNull(ToolErrors.errorSummary("""{"error":null,"items":[]}"""))
        assertNull(ToolErrors.errorSummary("""{"data":{"error":"nested data, not an envelope"}}"""))
        assertNull(
            ToolErrors.errorSummaryIn(listOf(UIMessagePart.Text("""{"ok":true}"""))),
        )
    }

    @Test
    fun `quick script history labels delegate errors as failed not sent`() {
        assertEquals("failed", quickScriptHistoryResult("invalid_argument: no saved host", false))
        assertEquals("anomaly", quickScriptHistoryResult(null, true))
        assertEquals("sent", quickScriptHistoryResult(null, false))
    }
}
