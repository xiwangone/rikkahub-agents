package me.rerere.rikkahub.qa

import me.rerere.workspace.WorkspaceShellBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QaBridgeWorkspaceSetupTest {
    @Test
    fun `invalid backend does not create a workspace or change backend`() {
        var createCount = 0
        var backendChangeCount = 0

        val workspace =
            setupWorkspaceAfterBackendValidation(
                backend = "NOT_A_BACKEND",
                createWorkspace = {
                    createCount += 1
                    "workspace"
                },
                setBackend = { backendChangeCount += 1 },
            )

        assertNull(workspace)
        assertEquals(0, createCount)
        assertEquals(0, backendChangeCount)
    }

    @Test
    fun `valid backend creates workspace then applies backend`() {
        val calls = mutableListOf<String>()

        val workspace =
            setupWorkspaceAfterBackendValidation(
                backend = " disabled ",
                createWorkspace = {
                    calls += "create"
                    "workspace"
                },
                setBackend = { calls += "backend:${it.name}" },
            )

        assertEquals("workspace", workspace)
        assertEquals(listOf("create", "backend:DISABLED"), calls)
    }

    @Test
    fun `missing backend creates workspace without changing backend`() {
        var backendChangeCount = 0

        val workspace =
            setupWorkspaceAfterBackendValidation(
                backend = null,
                createWorkspace = { "workspace" },
                setBackend = { backendChangeCount += 1 },
            )

        assertEquals("workspace", workspace)
        assertEquals(0, backendChangeCount)
    }
}
