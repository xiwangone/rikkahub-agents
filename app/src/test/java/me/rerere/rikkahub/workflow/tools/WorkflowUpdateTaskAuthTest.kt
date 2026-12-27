package me.rerere.rikkahub.workflow.tools

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.TaskAuthTemplate
import me.rerere.rikkahub.data.ai.tools.TaskAuthTemplates
import me.rerere.rikkahub.data.ai.tools.TaskAuthorization
import me.rerere.rikkahub.data.ai.tools.decide
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowJson
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WorkflowUpdateTaskAuthTest {
    private class FakeWorkflowDao(initial: WorkflowDefinition) : WorkflowDao {
        var row: WorkflowEntity? = initial.toEntity()

        override fun observeAll(): Flow<List<WorkflowEntity>> = emptyFlow()
        override suspend fun listAll(): List<WorkflowEntity> = listOfNotNull(row)
        override suspend fun listEnabled(): List<WorkflowEntity> =
            listOfNotNull(row?.takeIf { it.enabled })
        override suspend fun getById(id: String): WorkflowEntity? = row?.takeIf { it.id == id }
        override fun observeById(id: String): Flow<WorkflowEntity?> = emptyFlow()
        override suspend fun upsert(entity: WorkflowEntity) {
            row = entity
        }
        override suspend fun update(entity: WorkflowEntity): Unit = Unit
        override suspend fun deleteById(id: String): Int = 0
        override suspend fun setEnabled(id: String, enabled: Boolean, updatedAtMs: Long): Int = 0
        override suspend fun recordFire(
            id: String,
            firedAtMs: Long,
            status: String,
            errorMessage: String?,
            runsTodayCount: Int,
            runsTodayDate: String,
        ): Int = 0
    }

    private class FakeWorkflowRunDao : WorkflowRunDao {
        override suspend fun insert(entity: WorkflowRunEntity): Long = 0L
        override suspend fun lastN(workflowId: String, limit: Int): List<WorkflowRunEntity> = emptyList()
        override suspend fun trim(workflowId: String, keep: Int): Unit = Unit
        override suspend fun deleteAllFor(workflowId: String): Int = 0
        override suspend fun countCountedFiresSince(workflowId: String, sinceMs: Long): Int = 0
        override suspend fun lastActualFireAtMs(workflowId: String): Long? = null
    }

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

    private val owner = "workflow:wf-1"
    private val knownTools = listOf("write_text_file", "http_request", "show_toast", "delete_file")

    private fun definition(tool: String) = WorkflowDefinition(
        id = "wf-1",
        name = "Synthetic workflow",
        trigger = TriggerSpec.Manual,
        actions = listOf(WorkflowAction(tool, JsonObject(emptyMap()))),
    )

    private fun oldConfirmedTemplate() = TaskAuthTemplate(
        ownerKey = owner,
        toolNames = setOf("write_text_file"),
        confirmed = true,
    )

    private fun activeRun(runId: String): String {
        val template = oldConfirmedTemplate()
        TaskAuthTemplates.put(template)
        val errors = TaskAuthorization.register(template.toScope(runId))
        assertTrue("synthetic scope should register: $errors", errors.isEmpty())
        assertEquals(
            TaskAuthorization.Decision.Allow,
            TaskAuthorization.decide(runId, "write_text_file", null),
        )
        return runId
    }

    private fun updateTool(
        dao: FakeWorkflowDao,
        snapshot: ToolApprovalDefaults.HeadlessApprovalSnapshot = ToolApprovalDefaults.HeadlessApprovalSnapshot.NONE,
    ): Tool = workflowUpdateTool(
        repository = WorkflowRepository(dao, FakeWorkflowRunDao()),
        knownToolNamesProvider = { knownTools },
        approvalSnapshot = { snapshot },
    )

    private fun execText(tool: Tool, argsJson: String): String = runBlocking {
        val parts = tool.execute(Json.parseToJsonElement(argsJson))
        (parts.first { it is UIMessagePart.Text } as UIMessagePart.Text).text
    }

    private fun updateArgs(actionTool: String, taskAuth: String? = null): String {
        val taskAuthField = taskAuth?.let { ",\"task_auth\":$it" }.orEmpty()
        return """{"definition":{"id":"wf-1","name":"Synthetic workflow","trigger":{"type":"manual"},"actions":[{"tool":"$actionTool","args":{}}]}$taskAuthField}"""
    }

    @Test
    fun `replacement stores new unconfirmed allowlist and immediately invalidates old run`() {
        val dao = FakeWorkflowDao(definition("write_text_file"))
        val oldRun = activeRun("$owner:active-before-update")

        val out = execText(
            updateTool(dao),
            updateArgs("http_request", """{"tools":["http_request"]}"""),
        )

        assertTrue("update should succeed: $out", out.contains("\"ok\":true"))
        val updated = TaskAuthTemplates.get(owner)
        assertEquals(setOf("http_request"), updated?.toolNames)
        assertFalse("a replacement must require fresh confirmation", updated?.confirmed == true)
        assertEquals(
            TaskAuthorization.DenyReason.NO_SCOPE,
            (TaskAuthorization.decide(oldRun, "write_text_file", null) as TaskAuthorization.Decision.Deny).reason,
        )

        val nextRun = "$owner:next-run"
        assertTrue(TaskAuthorization.register(updated!!.toScope(nextRun)).isEmpty())
        assertEquals(
            TaskAuthorization.DenyReason.PENDING_CONFIRMATION,
            (TaskAuthorization.decide(nextRun, "http_request", null) as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `explicit null removes stored grant and revokes active run`() {
        val dao = FakeWorkflowDao(definition("write_text_file"))
        val oldRun = activeRun("$owner:active-before-revoke")
        val yolo = ToolApprovalDefaults.HeadlessApprovalSnapshot(
            yoloEnabled = true,
            alwaysAllowGrants = emptySet(),
        )

        val out = execText(updateTool(dao, yolo), updateArgs("show_toast", "null"))

        assertTrue("update should succeed: $out", out.contains("\"ok\":true"))
        assertNull(TaskAuthTemplates.get(owner))
        assertEquals(
            TaskAuthorization.DenyReason.NO_SCOPE,
            (TaskAuthorization.decide(oldRun, "write_text_file", null) as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `revoke succeeds without blanket grant when old template covered the action`() {
        val dao = FakeWorkflowDao(definition("write_text_file"))
        val oldRun = activeRun("$owner:active-before-revoke-none")

        // Snapshot NONE: no YOLO, no always-allow. Revoking must not require
        // authorising the very action whose scope is being withdrawn.
        val out = execText(updateTool(dao), updateArgs("write_text_file", "null"))

        assertTrue("revoke should succeed: $out", out.contains("\"ok\":true"))
        assertNull(TaskAuthTemplates.get(owner))
        assertEquals(
            TaskAuthorization.DenyReason.NO_SCOPE,
            (TaskAuthorization.decide(oldRun, "write_text_file", null) as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `shrinking the template succeeds for actions the old template covered`() {
        val dao = FakeWorkflowDao(definition("write_text_file"))
        TaskAuthTemplates.put(
            TaskAuthTemplate(
                ownerKey = owner,
                toolNames = setOf("write_text_file", "http_request"),
                confirmed = true,
            ),
        )

        val out = execText(
            updateTool(dao),
            updateArgs("write_text_file", """{"tools":["http_request"]}"""),
        )

        assertTrue("shrink should succeed: $out", out.contains("\"ok\":true"))
        val updated = TaskAuthTemplates.get(owner)
        assertEquals(setOf("http_request"), updated?.toolNames)
        assertFalse("a replacement must require fresh confirmation", updated?.confirmed == true)
    }

    @Test
    fun `revoke cannot smuggle a fresh unauthorised action`() {
        val dao = FakeWorkflowDao(definition("write_text_file"))
        TaskAuthTemplates.put(oldConfirmedTemplate())

        // delete_file is in neither the old template nor a new one, and the
        // snapshot grants nothing: the union must not authorise it.
        val out = execText(updateTool(dao), updateArgs("delete_file", "null"))

        assertTrue("smuggled action should be refused: $out", out.contains("authorization_required"))
        assertEquals(
            "refused update leaves the stored template untouched",
            setOf("write_text_file"),
            TaskAuthTemplates.get(owner)?.toolNames,
        )
    }

    @Test
    fun `omitted task auth preserves existing confirmed binding and running scope`() {
        val dao = FakeWorkflowDao(definition("write_text_file"))
        val oldRun = activeRun("$owner:active-kept")
        val before = TaskAuthTemplates.get(owner)

        val out = execText(updateTool(dao), updateArgs("write_text_file"))

        assertTrue("update should succeed: $out", out.contains("\"ok\":true"))
        assertEquals(before, TaskAuthTemplates.get(owner))
        assertEquals(
            TaskAuthorization.Decision.Allow,
            TaskAuthorization.decide(oldRun, "write_text_file", null),
        )
    }
}

private fun WorkflowDefinition.toEntity() = WorkflowEntity(
    id = id,
    name = name,
    description = description,
    enabled = enabled,
    definitionJson = WorkflowJson.encode(this),
    createdAtMs = createdAtMs,
    updatedAtMs = updatedAtMs,
)
