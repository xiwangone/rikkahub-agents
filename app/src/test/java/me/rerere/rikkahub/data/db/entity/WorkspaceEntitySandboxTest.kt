package me.rerere.rikkahub.data.db.entity

import me.rerere.workspace.WorkspaceType
import me.rerere.workspace.sandbox.SandboxConfig
import me.rerere.workspace.sandbox.SandboxConfigException
import me.rerere.workspace.sandbox.SandboxProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WorkspaceEntitySandboxTest {

    private fun entity(
        type: String = WorkspaceType.SANDBOX.name,
        sandboxConfig: String? = SandboxConfig().encode(),
        sandboxId: String? = null,
    ) = WorkspaceEntity(
        id = "w1",
        name = "A",
        root = "w1",
        createdAt = 0L,
        updatedAt = 0L,
        type = type,
        sandboxConfig = sandboxConfig,
        sandboxId = sandboxId,
    )

    @Test
    fun `sandbox entity parses config and reports type`() {
        val entity = entity()
        assertTrue(entity.isSandbox())
        assertFalse(entity.isSsh())
        assertEquals(SandboxProviderType.SELF_HOSTED, entity.sandboxSettings().providerType)
        assertFalse(entity.sandboxSettings().allowPublicTraffic)
    }

    @Test
    fun `broken sandbox config throws instead of falling back`() {
        try {
            entity(sandboxConfig = "{broken").sandboxSettings()
            fail("expected SandboxConfigException")
        } catch (expected: SandboxConfigException) {
            assertTrue(expected.message.orEmpty().isNotBlank())
        }
        try {
            entity(sandboxConfig = null).sandboxSettings()
            fail("expected SandboxConfigException")
        } catch (expected: SandboxConfigException) {
            assertTrue(expected.message.orEmpty().isNotBlank())
        }
    }

    @Test
    fun `legacy rows without sandbox columns stay local`() {
        val legacy = entity(type = WorkspaceType.LOCAL.name, sandboxConfig = null)
        assertFalse(legacy.isSandbox())
        assertTrue(legacy.capabilities().rootfs)
    }
}
