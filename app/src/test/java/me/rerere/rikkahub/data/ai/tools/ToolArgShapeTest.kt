package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.NfcNdefCodec
import me.rerere.rikkahub.data.ai.tools.local.buildChartDisplayTool
import me.rerere.rikkahub.data.ai.tools.local.phoneUseActionOf
import me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Malformed model-supplied tool arguments: a non-object top level, or a field with
 * the wrong shape, must reach the existing missing-argument / error-envelope path
 * instead of throwing a bare cast exception out of the tool body.
 */
class ToolArgShapeTest {

    @Test
    fun `chart tool rejects non-object arguments with an error envelope`() = runBlocking {
        val tool = buildChartDisplayTool()
        for (args in listOf(JsonArray(emptyList()), JsonPrimitive("bar"), JsonNull, JsonPrimitive(42))) {
            val text = (tool.execute(args).first() as UIMessagePart.Text).text
            assertTrue("expected invalid_argument envelope for $args, got $text", text.contains("invalid_argument"))
        }
    }

    @Test
    fun `hardline guard tolerates non-object input json`() {
        assertNull(HardlineCommandGuard.checkTool("termux_run_command", "[]"))
        assertNull(HardlineCommandGuard.checkTool("termux_run_command", "\"rm -rf /\""))
        assertNull(HardlineCommandGuard.checkTool("termux_run_command", "null"))
    }

    @Test
    fun `hardline guard tolerates wrong-shaped commands and arguments fields`() {
        // A string where the batch array belongs is not executed as a batch by the
        // tool either, so the guard reads it as absent instead of throwing.
        assertNull(
            HardlineCommandGuard.checkTool(
                "termux_run_command",
                """{"commands":"rm -rf /"}""",
            )
        )
        assertNull(
            HardlineCommandGuard.checkTool(
                "termux_run_command",
                """{"executable":"ls","arguments":"-la"}""",
            )
        )
    }

    @Test
    fun `hardline guard still blocks a dangerous single command beside a wrong-shaped batch`() {
        assertNotNull(
            HardlineCommandGuard.checkTool(
                "termux_run_command",
                """{"command":"rm -rf /","commands":{}}""",
            )
        )
    }

    @Test
    fun `phone use action reads null for non-object input and wrong-shaped action`() {
        assertNull(phoneUseActionOf("[]"))
        assertNull(phoneUseActionOf("""{"action":{"name":"tap"}}"""))
        assertNull(phoneUseActionOf("""{"action":null}"""))
        assertEquals("tap", phoneUseActionOf("""{"action":"tap"}"""))
    }

    @Test
    fun `human error envelope tolerates non-object result text`() {
        val part = UIMessagePart.Text("[1,2,3]")
        assertEquals(part, appendHumanErrorToToolResult(part))
    }

    @Test
    fun `human error envelope tolerates a non-object data field`() {
        val result = appendHumanErrorToToolResult(
            UIMessagePart.Text("""{"data":"oops","error":"boom"}""")
        ) as UIMessagePart.Text
        assertTrue(result.text.contains("human_error"))
        assertTrue(result.text.contains("Boom"))
    }

    @Test
    fun `workflow approval renderer tolerates wrong-shaped id and enabled`() {
        assertEquals(
            "Disable workflow id=?",
            WorkflowApprovalRenderer.renderPlain(
                "workflow_set_enabled",
                """{"id":{"x":1},"enabled":{}}""",
            ),
        )
        assertEquals(
            "Enable workflow id=wf-1",
            WorkflowApprovalRenderer.renderPlain(
                "workflow_set_enabled",
                """{"id":"wf-1","enabled":true}""",
            ),
        )
        assertEquals(
            "Delete workflow id=?",
            WorkflowApprovalRenderer.renderPlain("workflow_delete", """{"id":[1,2]}"""),
        )
    }

    @Test
    fun `nfc record encoding rejects a non-object record with a clear message`() {
        val error = assertThrows(IllegalStateException::class.java) {
            NfcNdefCodec.encode(JsonArray(listOf(JsonPrimitive("text"))))
        }
        assertEquals("record must be an object", error.message)
    }
}
