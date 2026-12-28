package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ExternalAgentMessageSummaryTest {
    @Test
    fun `subagent dispatch summary uses task status and result from payload`() {
        val arguments = Json.parseToJsonElement("""{"task":"Review the patch","agent":"reviewer"}""")
        val content = Json.parseToJsonElement("""{"status":"SUCCEEDED","result":"Looks good"}""")

        assertEquals(
            ExternalAgentMessageSummary(
                task = "Review the patch",
                status = "SUCCEEDED",
                result = "Looks good",
            ),
            externalAgentMessageSummary(arguments, content, isAcp = false),
        )
    }

    @Test
    fun `acp summary shows returned text and derived status`() {
        val arguments = Json.parseToJsonElement("""{"task":"Inspect the repository"}""")
        val content = Json.parseToJsonElement("""{"success":true,"text":"Three findings"}""")

        assertEquals(
            ExternalAgentMessageSummary(
                task = "Inspect the repository",
                status = "SUCCEEDED",
                result = "Three findings",
            ),
            externalAgentMessageSummary(arguments, content, isAcp = true),
        )
    }

    @Test
    fun `acp error summary preserves partial output and reports failure`() {
        val arguments = Json.parseToJsonElement("""{"task":"Run the check"}""")
        val content = Json.parseToJsonElement(
            """{"message":"The command failed","data":{"error":"timeout","partial_text":"Partial log"}}""",
        )

        assertEquals(
            ExternalAgentMessageSummary(
                task = "Run the check",
                status = "FAILED",
                result = "Partial log",
            ),
            externalAgentMessageSummary(arguments, content, isAcp = true),
        )
    }
}
