package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TaskAuthorizationTest {

    private val now = 1_000_000L
    private val elapsed = 5_000L

    @Before
    fun setUp() {
        TaskAuthorization.clearAll()
        TaskAuthorization.onOutOfScope = null
    }

    @After
    fun tearDown() {
        TaskAuthorization.clearAll()
        TaskAuthorization.onOutOfScope = null
    }

    private fun scope(
        runId: String = "run-1",
        tools: Set<String> = setOf("workspace_write_file"),
        rules: Map<String, List<TaskAuthorization.DestinationRule>> = emptyMap(),
        origin: TaskAuthorization.Origin = TaskAuthorization.Origin.IN_APP,
        state: TaskAuthorization.State = TaskAuthorization.State.ACTIVE,
        lifetimeMs: Long = 60 * 60 * 1000L,
        maxUses: Int? = null,
        resourceVersions: Map<String, String> = emptyMap(),
    ) = TaskAuthorization.Scope(
        taskRunId = runId,
        toolNames = tools,
        rules = rules,
        origin = origin,
        state = state,
        createdAtWallMs = now,
        expiresAtWallMs = now + lifetimeMs,
        elapsedDeadlineMs = elapsed + lifetimeMs,
        maxUses = maxUses,
        resourceVersions = resourceVersions,
    )

    private fun args(vararg pairs: Pair<String, String>) =
        JsonObject(pairs.associate { it.first to JsonPrimitive(it.second) })

    private fun decide(
        runId: String = "run-1",
        tool: String = "workspace_write_file",
        callArgs: JsonObject? = null,
        commandId: String? = null,
        resourceVersion: String? = null,
        atWall: Long = now + 1000,
        atElapsed: Long = elapsed + 1000,
    ) = TaskAuthorization.decide(runId, tool, callArgs, commandId, resourceVersion, atWall, atElapsed)

    @Test
    fun `active in-scope call is allowed`() {
        assertTrue(TaskAuthorization.register(scope(), now).isEmpty())
        assertEquals(TaskAuthorization.Decision.Allow, decide())
    }

    @Test
    fun `tool outside scope is denied and notified once`() {
        var notices = 0
        TaskAuthorization.onOutOfScope = { _, _ -> notices++ }
        TaskAuthorization.register(scope(), now)
        val first = decide(tool = "workspace_delete_file")
        val second = decide(tool = "workspace_delete_file")
        assertTrue(first is TaskAuthorization.Decision.Deny)
        assertEquals(
            TaskAuthorization.DenyReason.TOOL_NOT_IN_SCOPE,
            (first as TaskAuthorization.Decision.Deny).reason,
        )
        assertTrue(second is TaskAuthorization.Decision.Deny)
        assertEquals(1, notices)
    }

    @Test
    fun `scope of another run does not leak`() {
        TaskAuthorization.register(scope(runId = "run-1"), now)
        val denied = decide(runId = "run-2")
        assertEquals(
            TaskAuthorization.DenyReason.NO_SCOPE,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `forbidden tools cannot register`() {
        listOf(
            "vault_ssh_exec",
            "vault_http_exec",
            "vault_export_env",
            "vault_credential_permanent_delete",
            "ask_user",
            "acp_subagent",
        ).forEach { tool ->
            val errors = TaskAuthorization.register(scope(tools = setOf(tool)), now)
            assertTrue("$tool must be rejected", errors.isNotEmpty())
        }
    }

    @Test
    fun `wildcard tool names are rejected`() {
        val errors = TaskAuthorization.register(scope(tools = setOf("workspace_*")), now)
        assertTrue(errors.isNotEmpty())
    }

    @Test
    fun `external origin starts pending until activated in app`() {
        TaskAuthorization.register(
            scope(origin = TaskAuthorization.Origin.EXTERNAL, state = TaskAuthorization.State.ACTIVE),
            now,
        )
        val denied = decide()
        assertEquals(
            TaskAuthorization.DenyReason.PENDING_CONFIRMATION,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
        assertTrue(TaskAuthorization.activate("run-1"))
        assertEquals(TaskAuthorization.Decision.Allow, decide())
    }

    @Test
    fun `expired by wall clock is denied`() {
        TaskAuthorization.register(scope(lifetimeMs = 10_000), now)
        val denied = decide(atWall = now + 10_001)
        assertEquals(
            TaskAuthorization.DenyReason.EXPIRED,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `expired by elapsed clock is denied even if wall clock moved back`() {
        TaskAuthorization.register(scope(lifetimeMs = 10_000), now)
        val denied = decide(atWall = now + 1000, atElapsed = elapsed + 10_001)
        assertEquals(
            TaskAuthorization.DenyReason.EXPIRED,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `lifetime over four hours is rejected`() {
        val errors = TaskAuthorization.register(
            scope(lifetimeMs = TaskAuthorization.MAX_LIFETIME_MS + 1),
            now,
        )
        assertTrue(errors.isNotEmpty())
    }

    @Test
    fun `shell scope needs short lifetime and low use cap`() {
        val longLived = TaskAuthorization.register(
            scope(tools = setOf("ssh_exec"), lifetimeMs = 60 * 60 * 1000L, maxUses = 5),
            now,
        )
        assertTrue(longLived.isNotEmpty())
        val uncapped = TaskAuthorization.register(
            scope(tools = setOf("ssh_exec"), lifetimeMs = 10 * 60 * 1000L, maxUses = null),
            now,
        )
        assertTrue(uncapped.isNotEmpty())
        val ok = TaskAuthorization.register(
            scope(tools = setOf("ssh_exec"), lifetimeMs = 10 * 60 * 1000L, maxUses = 5),
            now,
        )
        assertTrue(ok.isEmpty())
    }

    @Test
    fun `use cap exhausts the scope`() {
        TaskAuthorization.register(scope(maxUses = 2), now)
        assertEquals(TaskAuthorization.Decision.Allow, decide())
        assertEquals(TaskAuthorization.Decision.Allow, decide())
        val denied = decide()
        assertEquals(
            TaskAuthorization.DenyReason.EXHAUSTED,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `duplicate commandId is denied instead of re-run`() {
        TaskAuthorization.register(scope(), now)
        assertEquals(TaskAuthorization.Decision.Allow, decide(commandId = "cmd-1"))
        val denied = decide(commandId = "cmd-1")
        assertEquals(
            TaskAuthorization.DenyReason.DUPLICATE_COMMAND,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
        assertEquals(TaskAuthorization.Decision.Allow, decide(commandId = "cmd-2"))
    }

    @Test
    fun `http destination rule matches scheme host and path prefix only`() {
        TaskAuthorization.register(
            scope(
                tools = setOf("http_request"),
                rules = mapOf(
                    "http_request" to listOf(
                        TaskAuthorization.DestinationRule.Http(
                            scheme = "https",
                            host = "example.com",
                            pathPrefix = "/api",
                        ),
                    ),
                ),
            ),
            now,
        )
        assertEquals(
            TaskAuthorization.Decision.Allow,
            decide(tool = "http_request", callArgs = args("url" to "https://example.com/api/v1")),
        )
        val wrongHost = decide(
            tool = "http_request",
            callArgs = args("url" to "https://evil.example.com/api/v1"),
        )
        assertEquals(
            TaskAuthorization.DenyReason.DESTINATION_OUT_OF_SCOPE,
            (wrongHost as TaskAuthorization.Decision.Deny).reason,
        )
        val wrongPath = decide(
            tool = "http_request",
            callArgs = args("url" to "https://example.com/admin"),
        )
        assertTrue(wrongPath is TaskAuthorization.Decision.Deny)
        val missing = decide(tool = "http_request", callArgs = args("method" to "GET"))
        assertTrue(missing is TaskAuthorization.Decision.Deny)
    }

    @Test
    fun `file destination rule rejects parent traversal`() {
        TaskAuthorization.register(
            scope(
                rules = mapOf(
                    "workspace_write_file" to listOf(
                        TaskAuthorization.DestinationRule.FilePath("/tmp/task-auth-allowed"),
                    ),
                ),
            ),
            now,
        )
        assertEquals(
            TaskAuthorization.Decision.Allow,
            decide(callArgs = args("path" to "/tmp/task-auth-allowed/out.txt")),
        )
        val escape = decide(callArgs = args("path" to "/tmp/task-auth-allowed/../secret.txt"))
        assertEquals(
            TaskAuthorization.DenyReason.DESTINATION_OUT_OF_SCOPE,
            (escape as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `ssh destination rule binds the saved host id`() {
        TaskAuthorization.register(
            scope(
                tools = setOf("ssh_exec_saved"),
                rules = mapOf(
                    "ssh_exec_saved" to listOf(
                        TaskAuthorization.DestinationRule.SshHost("host-42"),
                    ),
                ),
                lifetimeMs = 10 * 60 * 1000L,
                maxUses = 5,
            ),
            now,
        )
        assertEquals(
            TaskAuthorization.Decision.Allow,
            decide(tool = "ssh_exec_saved", callArgs = args("host_id" to "host-42")),
        )
        val other = decide(tool = "ssh_exec_saved", callArgs = args("host_id" to "host-7"))
        assertTrue(other is TaskAuthorization.Decision.Deny)
    }

    @Test
    fun `changed or missing resource version voids a version-bound grant`() {
        TaskAuthorization.register(
            scope(resourceVersions = mapOf("workspace_write_file" to "v3")),
            now,
        )
        assertEquals(TaskAuthorization.Decision.Allow, decide(resourceVersion = "v3"))
        val missing = decide(resourceVersion = null)
        assertEquals(
            TaskAuthorization.DenyReason.RESOURCE_VERSION_CHANGED,
            (missing as TaskAuthorization.Decision.Deny).reason,
        )
        assertTrue(missing.detail.contains("did not supply"))
        val denied = decide(resourceVersion = "v4")
        assertEquals(
            TaskAuthorization.DenyReason.RESOURCE_VERSION_CHANGED,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `concurrent decide never exceeds maxUses cap`() {
        TaskAuthorization.register(scope(maxUses = 5), now)
        val latch = java.util.concurrent.CountDownLatch(1)
        val allowed = java.util.concurrent.atomic.AtomicInteger(0)
        val threads = (1..24).map { idx ->
            Thread {
                latch.await()
                val d = decide(commandId = "c-$idx")
                if (d == TaskAuthorization.Decision.Allow) allowed.incrementAndGet()
            }.also { it.start() }
        }
        latch.countDown()
        threads.forEach { it.join() }
        assertEquals(5, allowed.get())
    }

    @Test
    fun `concurrent proposeRevision never exceeds MAX_EXPANSIONS`() {
        TaskAuthorization.register(scope(), now)
        val latch = java.util.concurrent.CountDownLatch(1)
        val succeeded = java.util.concurrent.atomic.AtomicInteger(0)
        val threads = (1..16).map { idx ->
            Thread {
                latch.await()
                val diff = TaskAuthorization.proposeRevision(
                    scope(tools = setOf("workspace_write_file", "workspace_tool_$idx")),
                    now,
                )
                if (diff != null) succeeded.incrementAndGet()
            }.also { it.start() }
        }
        latch.countDown()
        threads.forEach { it.join() }
        assertEquals(TaskAuthorization.MAX_EXPANSIONS, succeeded.get())
        assertEquals(TaskAuthorization.MAX_EXPANSIONS, TaskAuthorization.scopeOf("run-1")?.expansions)
    }

    @Test
    fun `expansion returns to pending and reports the diff`() {
        TaskAuthorization.register(scope(), now)
        val diff = TaskAuthorization.proposeRevision(
            scope(tools = setOf("workspace_write_file", "workspace_read_file")),
            now,
        )
        assertNotNull(diff)
        assertTrue(diff?.isExpansion == true)
        assertEquals(setOf("workspace_read_file"), diff?.addedTools)
        assertEquals(
            TaskAuthorization.State.PENDING,
            TaskAuthorization.scopeOf("run-1")?.state,
        )
        assertTrue(decide() is TaskAuthorization.Decision.Deny)
        assertTrue(TaskAuthorization.activate("run-1"))
        assertEquals(TaskAuthorization.Decision.Allow, decide(tool = "workspace_read_file"))
    }

    @Test
    fun `narrowing applies immediately without confirmation`() {
        TaskAuthorization.register(
            scope(tools = setOf("workspace_write_file", "workspace_read_file")),
            now,
        )
        val diff = TaskAuthorization.proposeRevision(scope(), now)
        assertNotNull(diff)
        assertFalse(diff?.isExpansion == true)
        assertEquals(TaskAuthorization.State.ACTIVE, TaskAuthorization.scopeOf("run-1")?.state)
        assertEquals(TaskAuthorization.Decision.Allow, decide())
    }

    @Test
    fun `expansion budget is capped`() {
        TaskAuthorization.register(scope(), now)
        repeat(TaskAuthorization.MAX_EXPANSIONS) { round ->
            val tools = (0..round).map { "workspace_tool_$it" }.toSet() + "workspace_write_file"
            val diff = TaskAuthorization.proposeRevision(scope(tools = tools), now)
            assertNotNull("expansion $round", diff)
            TaskAuthorization.activate("run-1")
        }
        val over = TaskAuthorization.proposeRevision(
            scope(tools = setOf("workspace_write_file", "workspace_tool_99")),
            now,
        )
        assertNull(over)
    }

    @Test
    fun `revoke and restart clear remove the grant`() {
        TaskAuthorization.register(scope(), now)
        assertTrue(TaskAuthorization.revoke("run-1"))
        assertTrue(decide() is TaskAuthorization.Decision.Deny)
        TaskAuthorization.register(scope(), now)
        TaskAuthorization.clearAll()
        val denied = decide()
        assertEquals(
            TaskAuthorization.DenyReason.NO_SCOPE,
            (denied as TaskAuthorization.Decision.Deny).reason,
        )
    }

    @Test
    fun `decideHeadless keeps blanket behaviour and adds task scope`() {
        val none = ToolApprovalDefaults.HeadlessApprovalSnapshot.NONE
        val yolo = ToolApprovalDefaults.HeadlessApprovalSnapshot(
            yoloEnabled = true,
            alwaysAllowGrants = emptySet(),
        )
        // No scope: exactly the old policy.
        assertFalse(
            ToolApprovalDefaults.decideHeadless("workspace_write_file", null, none).allowed,
        )
        assertTrue(
            ToolApprovalDefaults.decideHeadless("workspace_write_file", null, yolo).allowed,
        )
        // Forbidden tools deny even under YOLO and even with a run id.
        assertFalse(
            ToolApprovalDefaults.decideHeadless("vault_ssh_exec", null, yolo, "run-1").allowed,
        )
        // Task scope covers workspace tools without YOLO.
        val realNow = System.currentTimeMillis()
        val realScope = TaskAuthorization.Scope(
            taskRunId = "run-1",
            toolNames = setOf("workspace_write_file"),
            state = TaskAuthorization.State.ACTIVE,
            createdAtWallMs = realNow,
            expiresAtWallMs = realNow + 60 * 60 * 1000L,
            elapsedDeadlineMs = TaskAuthorization.elapsedNowMs() + 60 * 60 * 1000L,
        )
        assertTrue(TaskAuthorization.register(realScope, realNow).isEmpty())
        val scoped = ToolApprovalDefaults.decideHeadless(
            "workspace_write_file",
            null,
            none,
            taskRunId = "run-1",
        )
        assertEquals(
            ToolApprovalDefaults.ApprovalDecision.ALLOW_TASK_SCOPE,
            scoped.decision,
        )
    }
}
