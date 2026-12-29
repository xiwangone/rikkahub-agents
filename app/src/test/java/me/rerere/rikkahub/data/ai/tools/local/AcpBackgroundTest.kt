package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolErrors
import me.rerere.rikkahub.subagent.SubAgentRegistry
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.subagent.subagentGetTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun invokeAcp(tool: Tool, args: String): JsonObject {
    val text = runBlocking {
        (tool.execute(Json.parseToJsonElement(args)) as? List<*>)
            ?.filterIsInstance<UIMessagePart.Text>()
            ?.first()?.text ?: "{}"
    }
    return Json.parseToJsonElement(text).jsonObject
}

private fun runRecord(
    id: String,
    kind: String,
    status: SubAgentStatus = SubAgentStatus.RUNNING,
): SubAgentRun = SubAgentRun(
    id = id,
    parentChatId = null,
    parentAssistantId = "assistant-1",
    label = "label-$id",
    task = "task-$id",
    modelId = null,
    tools = null,
    runInBackground = true,
    timeoutSeconds = 600,
    maxTrips = 1,
    status = status,
    startedAtMs = 1_000L,
    kind = kind,
    hostName = if (kind == "acp") "saved-host" else null,
)

class AcpBackgroundTest {

    @Test fun `success envelope maps to SUCCEEDED with the envelope as result`() {
        val envelope = Json.parseToJsonElement(
            """{"success":true,"host":"h","text":"done"}""",
        ).jsonObject
        val outcome = acpBackgroundOutcome(envelope)
        assertEquals(SubAgentStatus.SUCCEEDED, outcome.status)
        assertEquals(envelope.toString(), outcome.result)
        assertNull(outcome.error)
    }

    @Test fun `timeout envelope maps to TIMED_OUT and other failures to FAILED`() {
        val timeout = ToolErrors.envelopeFor(
            error = "acp_timeout",
            message = "did not finish",
        )
        val timeoutOutcome = acpBackgroundOutcome(timeout)
        assertEquals(SubAgentStatus.TIMED_OUT, timeoutOutcome.status)
        assertEquals("did not finish", timeoutOutcome.error)

        val failed = ToolErrors.envelopeFor(
            error = "acp_connect_failed",
            message = "cannot connect",
        )
        val failedOutcome = acpBackgroundOutcome(failed)
        assertEquals(SubAgentStatus.FAILED, failedOutcome.status)
        assertEquals("cannot connect", failedOutcome.error)
        assertEquals(failed.toString(), failedOutcome.result)
    }

    @Test fun `list and get only expose ACP runs, subagent family stays separate`() {
        val registry = SubAgentRegistry()
        registry.addPending(runRecord("acp-1", "acp"))
        registry.addPending(runRecord("sub-1", "subagent"))
        registry.addPending(runRecord("acp-done", "acp", SubAgentStatus.SUCCEEDED))

        val all = invokeAcp(acpSubagentListTool(registry), "{}")
        val ids = all.getValue("runs").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(setOf("acp-1", "acp-done"), ids.toSet())

        val active = invokeAcp(acpSubagentListTool(registry), """{"active_only":true}""")
        val activeIds = active.getValue("runs").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(listOf("acp-1"), activeIds)

        val got = invokeAcp(acpSubagentGetTool(registry), """{"id":"acp-1"}""")
        assertEquals("acp", got.getValue("kind").jsonPrimitive.content)
        assertEquals("saved-host", got.getValue("host").jsonPrimitive.content)
        assertEquals("RUNNING", got.getValue("status").jsonPrimitive.content)

        // Cross-family ids are unknown to the other family's get tool.
        val cross = invokeAcp(acpSubagentGetTool(registry), """{"id":"sub-1"}""")
        assertEquals(
            "unknown_id",
            cross.getValue("data").jsonObject.getValue("error").jsonPrimitive.content,
        )
        val crossBack = invokeAcp(subagentGetTool(registry), """{"id":"acp-1"}""")
        assertEquals(
            "unknown_id",
            crossBack.getValue("data").jsonObject.getValue("error").jsonPrimitive.content,
        )
    }

    @Test fun `cancel marks the ACP run CANCELLED and is a no-op afterwards`() {
        val registry = SubAgentRegistry()
        // Registry contract: requestCancel cancels the registered job.
        val job = Job()
        registry.addPending(runRecord("acp-1", "acp"), job)

        val cancelled = invokeAcp(acpSubagentCancelTool(registry), """{"id":"acp-1"}""")
        assertTrue(cancelled.getValue("ok").jsonPrimitive.boolean)
        assertEquals(SubAgentStatus.CANCELLED, requireNotNull(registry.get("acp-1")).status)
        assertTrue(job.isCancelled)

        val again = invokeAcp(acpSubagentCancelTool(registry), """{"id":"acp-1"}""")
        assertFalse(again.getValue("ok").jsonPrimitive.boolean)

        val unknown = invokeAcp(acpSubagentCancelTool(registry), """{"id":"nope"}""")
        assertFalse(unknown.getValue("ok").jsonPrimitive.boolean)
    }

}
