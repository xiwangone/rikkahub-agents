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
    fun `quick_script_run is shell class and capped like ssh`() {
        assertTrue("quick_script_run" in TaskAuthorization.SHELL_TOOLS)
        // 240 minutes / no use cap is fine for a plain tool, not for a
        // wrapper that executes an imported script on a saved host.
        assertNotNull(
            TaskAuthTemplates.parse(
                "cron:x",
                json("""{"tools":["quick_script_run"],"lifetime_minutes":240}"""),
            ).second,
        )
        assertNotNull(
            TaskAuthTemplates.parse(
                "cron:x",
                json("""{"tools":["quick_script_run"],"lifetime_minutes":30}"""),
            ).second,
        )
        assertNotNull(
            TaskAuthTemplates.parse(
                "cron:x",
                json("""{"tools":["quick_script_run"],"lifetime_minutes":30,"max_uses":21}"""),
            ).second,
        )
        val (template, error) = TaskAuthTemplates.parse(
            "cron:x",
            json("""{"tools":["quick_script_run"],"lifetime_minutes":30,"max_uses":20}"""),
        )
        assertNull(error)
        assertTrue(template?.includesShell == true)
    }

    @Test
    fun `malformed explicit fields reject instead of widening the grant`() {
        val malformed = listOf(
            // max_uses present but not an integer used to become "no cap".
            """{"tools":["http_request"],"max_uses":"5"}""",
            """{"tools":["http_request"],"max_uses":1.5}""",
            """{"tools":["http_request"],"max_uses":true}""",
            """{"tools":["http_request"],"max_uses":null}""",
            // destinations present but not an object used to become "no rules".
            """{"tools":["http_request"],"destinations":"example.com"}""",
            """{"tools":["http_request"],"destinations":[]}""",
            """{"tools":["http_request"],"destinations":{"http_request":[]}}""",
            // lifetime present but malformed used to fall back to the default.
            """{"tools":["http_request"],"lifetime_minutes":"90"}""",
            // A typo'd field name must not silently drop the intended cap.
            """{"tools":["http_request"],"max_use":5}""",
            // Non-string tool entries used to be dropped silently.
            """{"tools":["http_request",42]}""",
            """{"tools":"http_request"}""",
            // Rule fields: malformed port/path used to widen the rule.
            """{"tools":["http_request"],"destinations":{"http_request":[
                {"kind":"http","scheme":"https","host":"example.com","port":"8443"}]}}""",
            """{"tools":["http_request"],"destinations":{"http_request":[
                {"kind":"http","scheme":"https","host":"example.com","port":70000}]}}""",
            """{"tools":["http_request"],"destinations":{"http_request":[
                {"kind":"http","scheme":"https","host":"example.com","path_prefix":42}]}}""",
            """{"tools":["http_request"],"destinations":{"http_request":[
                {"kind":"http","scheme":"https","host":"example.com","path_prefix":"api"}]}}""",
            """{"tools":["write_text_file"],"destinations":{"write_text_file":[
                {"kind":"file","path_prefix":""}]}}""",
            """{"tools":["ssh_exec_saved"],"lifetime_minutes":10,"max_uses":5,
                "destinations":{"ssh_exec_saved":[{"kind":"ssh_host","host_id":7}]}}""",
        )
        malformed.forEach { raw ->
            val (template, error) = TaskAuthTemplates.parse("cron:x", json(raw))
            assertNull("template must be rejected: $raw", template)
            assertNotNull("error expected: $raw", error)
        }
        // A present non-object task_auth value rejects; absent means none.
        val (badTemplate, badError) = TaskAuthTemplates.parse(
            "cron:x",
            Json.parseToJsonElement("\"http_request\""),
        )
        assertNull(badTemplate)
        assertNotNull(badError)
        val (noTemplate, noError) = TaskAuthTemplates.parse(
            "cron:x",
            null as kotlinx.serialization.json.JsonElement?,
        )
        assertNull(noTemplate)
        assertNull(noError)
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
