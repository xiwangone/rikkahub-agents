package me.rerere.rikkahub.skills

import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillSetEnabledTest {

    private val installed = listOf("morning-brief", "code-review")

    @Test fun `enabling an installed disabled skill flips the set`() {
        val outcome = decideSkillSetEnabled(emptySet(), installed, "morning-brief", enabled = true)
        assertEquals("morning-brief", outcome.canonicalName)
        assertTrue(outcome.changed)
        assertEquals(setOf("morning-brief"), outcome.updatedEnabledSkills)
    }

    @Test fun `disabling an enabled skill removes only that name`() {
        val outcome = decideSkillSetEnabled(
            setOf("morning-brief", "code-review"), installed, "morning-brief", enabled = false,
        )
        assertTrue(outcome.changed)
        assertEquals(setOf("code-review"), outcome.updatedEnabledSkills)
    }

    @Test fun `asking for the current state is a successful no-op`() {
        val on = decideSkillSetEnabled(setOf("morning-brief"), installed, "morning-brief", enabled = true)
        assertFalse(on.changed)
        assertNull(on.updatedEnabledSkills)
        val off = decideSkillSetEnabled(emptySet(), installed, "morning-brief", enabled = false)
        assertFalse(off.changed)
        assertNull(off.updatedEnabledSkills)
    }

    @Test fun `name matching is case-insensitive and stores the canonical name`() {
        val outcome = decideSkillSetEnabled(emptySet(), installed, "Morning-Brief", enabled = true)
        assertEquals("morning-brief", outcome.canonicalName)
        assertEquals(setOf("morning-brief"), outcome.updatedEnabledSkills)
    }

    @Test fun `uninstalled skill is refused, never added to the set`() {
        val outcome = decideSkillSetEnabled(emptySet(), installed, "not-installed", enabled = true)
        assertNull(outcome.canonicalName)
        assertFalse(outcome.changed)
        assertNull(outcome.updatedEnabledSkills)
    }

    @Test fun `skill_set_enabled requires per-call approval with no standing grant`() {
        assertTrue(ToolApprovalDefaults.requiresApproval("skill_set_enabled"))
        assertTrue("skill_set_enabled" in ToolApprovalDefaults.NO_ALWAYS_ALLOW)
        assertFalse(ToolApprovalDefaults.allowsAlwaysAllow("skill_set_enabled"))
    }
}
