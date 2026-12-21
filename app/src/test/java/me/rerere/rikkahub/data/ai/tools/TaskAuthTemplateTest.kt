package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.ai.tools.local.ScheduleJobValidator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TaskAuthTemplateTest {

    @Before
    fun setUp() {
        TaskAuthTemplates.clearAllForTest()
        TaskAuthorization.clearAll()
    }

    @After
    fun tearDown() {
        TaskAuthTemplates.clearAllForTest()
        TaskAuthorization.clearAll()
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun `parse accepts tools destinations and caps`() {
        val (template, error) = TaskAuthTemplates.parse(
            "cron:job-1",
            json(
                """{"tools":["write_text_file","http_request"],"lifetime_minutes":90,
                    "max_uses":10,"destinations":{"http_request":[
                    {"kind":"http","scheme":"https","host":"example.com","path_prefix":"/api"}]}}""",
            ),
        )
        assertNull(error)
        assertNotNull(template)
        assertEquals(setOf("write_text_file", "http_request"), template?.toolNames)
        assertEquals(90, template?.lifetimeMinutes)
        assertEquals(10, template?.maxUses)
        assertFalse(template?.confirmed == true)
        val rule = template?.rules?.get("http_request")?.single()
        assertTrue(rule is TaskAuthorization.DestinationRule.Http)
    }

    @Test
    fun `parse rejects forbidden wildcard and shell over caps`() {
        assertNotNull(
            TaskAuthTemplates.parse("cron:x", json("""{"tools":["vault_ssh_exec"]}""")).second,
        )
        assertNotNull(
            TaskAuthTemplates.parse("cron:x", json("""{"tools":["workspace_*"]}""")).second,
        )
        assertNotNull(
            TaskAuthTemplates.parse(
                "cron:x",
                json("""{"tools":["ssh_exec"],"lifetime_minutes":60,"max_uses":5}"""),
            ).second,
        )
        assertNotNull(
            TaskAuthTemplates.parse(
                "cron:x",
                json("""{"tools":["ssh_exec"],"lifetime_minutes":10}"""),
            ).second,
        )
        assertNotNull(
            TaskAuthTemplates.parse("cron:x", json("""{"tools":[]}""")).second,
        )
    }

    @Test
    fun `unconfirmed template materialises pending scope confirmed active`() {
        val (template, _) = TaskAuthTemplates.parse(
            "cron:job-1",
            json("""{"tools":["write_text_file"]}"""),
        )
        val pending = template?.toScope("cron:job-1:1000")
        assertEquals(TaskAuthorization.State.PENDING, pending?.state)
        assertEquals(TaskAuthorization.Origin.ASSISTANT_DRAFT, pending?.origin)
        val confirmed = template?.copy(confirmed = true)?.toScope("cron:job-1:2000")
        assertEquals(TaskAuthorization.State.ACTIVE, confirmed?.state)
        assertEquals(TaskAuthorization.Origin.IN_APP, confirmed?.origin)
    }

    @Test
    fun `store confirm and remove round trip`() {
        val (template, _) = TaskAuthTemplates.parse(
            "workflow:wf-1",
            json("""{"tools":["workspace_read_file"]}"""),
        )
        TaskAuthTemplates.put(template ?: error("template expected"))
        assertFalse(TaskAuthTemplates.get("workflow:wf-1")?.confirmed == true)
        assertTrue(TaskAuthTemplates.setConfirmed("workflow:wf-1", true))
        assertTrue(TaskAuthTemplates.get("workflow:wf-1")?.confirmed == true)
        TaskAuthTemplates.remove("workflow:wf-1")
        assertNull(TaskAuthTemplates.get("workflow:wf-1"))
    }

    @Test
    fun `cron direct creation covered by task_auth needs no blanket grant`() {
        val input = json(
            """{"name":"nightly","schedule_type":"cron","cron_expression":"@daily",
                "actions":[{"tool":"write_text_file","args":{"path":"/tmp/out.txt"}}],
                "task_auth":{"tools":["write_text_file"],"lifetime_minutes":60}}""",
        )
        val error = ScheduleJobValidator.validateDirect(
            input,
            knownToolNames = listOf("write_text_file"),
            approval = ToolApprovalDefaults.HeadlessApprovalSnapshot.NONE,
        )
        assertNull(error?.detail, error)
    }

    @Test
    fun `cron direct creation without task_auth still needs blanket grant`() {
        val input = json(
            """{"name":"nightly","schedule_type":"cron","cron_expression":"@daily",
                "actions":[{"tool":"write_text_file","args":{"path":"/tmp/out.txt"}}]}""",
        )
        val error = ScheduleJobValidator.validateDirect(
            input,
            knownToolNames = listOf("write_text_file"),
            approval = ToolApprovalDefaults.HeadlessApprovalSnapshot.NONE,
        )
        assertEquals("authorization_required", error?.code)
    }

    @Test
    fun `cron direct creation rejects forbidden tool inside task_auth`() {
        val input = json(
            """{"name":"nightly","schedule_type":"cron","cron_expression":"@daily",
                "actions":[{"tool":"write_text_file","args":{"path":"/tmp/out.txt"}}],
                "task_auth":{"tools":["vault_http_exec"]}}""",
        )
        val error = ScheduleJobValidator.validateDirect(
            input,
            knownToolNames = listOf("write_text_file", "vault_http_exec"),
            approval = ToolApprovalDefaults.HeadlessApprovalSnapshot.NONE,
        )
        assertEquals("bad_task_auth", error?.code)
    }
}
