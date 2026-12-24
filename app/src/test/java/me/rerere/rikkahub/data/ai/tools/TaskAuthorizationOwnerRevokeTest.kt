package me.rerere.rikkahub.data.ai.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TaskAuthorizationOwnerRevokeTest {

    @Before
    fun setUp() {
        TaskAuthorization.clearAll()
    }

    @After
    fun tearDown() {
        TaskAuthorization.clearAll()
    }

    @Test
    fun `revoke owner does not remove scope for owner whose key shares its prefix`() {
        val now = System.currentTimeMillis()
        val parent = TaskAuthTemplate(
            ownerKey = "workflow:alpha",
            toolNames = setOf("workspace_read_file"),
            confirmed = true,
        )
        val child = TaskAuthTemplate(
            ownerKey = "workflow:alpha:child",
            toolNames = setOf("workspace_read_file"),
            confirmed = true,
        )
        val parentScope = parent.toScope("${parent.ownerKey}:$now", now)
        val childScope = child.toScope("${child.ownerKey}:$now", now)

        assertTrue(TaskAuthorization.register(parentScope, now).isEmpty())
        assertTrue(TaskAuthorization.register(childScope, now).isEmpty())

        assertEquals(1, TaskAuthorization.revokeForOwner(parent.ownerKey))

        assertFalse(TaskAuthorization.entries.containsKey(parentScope.taskRunId))
        assertTrue(TaskAuthorization.entries.containsKey(childScope.taskRunId))
        assertEquals(TaskAuthorization.State.ACTIVE, TaskAuthorization.entries[childScope.taskRunId]?.scope?.state)
    }
}
