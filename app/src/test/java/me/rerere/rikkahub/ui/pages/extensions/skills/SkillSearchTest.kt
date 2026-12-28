package me.rerere.rikkahub.ui.pages.extensions.skills

import java.io.File
import me.rerere.rikkahub.data.files.SkillMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class SkillSearchTest {
    private fun skill(name: String, description: String) = SkillMetadata(name, description, skillDir = File(name))

    @Test fun filtersByNameOrDescriptionIgnoringCaseAndWhitespace() {
        val all = listOf(skill("Alpine", "POSIX shell"), skill("Planner", "daily notes"))
        assertEquals(listOf("Alpine"), filterSkills(all, "  ALPINE ").map { it.name })
        assertEquals(listOf("Alpine"), filterSkills(all, "posix").map { it.name })
        assertEquals(all, filterSkills(all, " "))
        assertEquals(emptyList<SkillMetadata>(), filterSkills(all, "missing"))
    }

    @Test fun filtersByTheFullLongSkillName() {
        val longName = "agent-with-a-deliberately-long-name-that-exceeds-normal-title-width"
        val all = listOf(skill(longName, "delegated task runner"), skill("writer", "notes"))

        assertEquals(listOf(longName), filterSkills(all, longName).map { it.name })
        assertEquals(listOf(longName), filterSkills(all, longName.take(42)).map { it.name })
    }

    @Test fun filtersByEnabledState() {
        val all = listOf(skill("Alpine", "shell"), skill("Planner", "notes"), skill("Writer", "drafts"))
        val enabled = setOf("Planner")
        assertEquals(all, filterSkillsByEnabled(all, enabled, SkillEnabledFilter.ALL))
        assertEquals(listOf("Planner"), filterSkillsByEnabled(all, enabled, SkillEnabledFilter.ENABLED).map { it.name })
        assertEquals(
            listOf("Alpine", "Writer"),
            filterSkillsByEnabled(all, enabled, SkillEnabledFilter.DISABLED).map { it.name },
        )
        assertEquals(emptyList<SkillMetadata>(), filterSkillsByEnabled(all, emptySet(), SkillEnabledFilter.ENABLED))
    }

    @Test fun bulkEnableAndDisableAreSingleSetOperations() {
        val enabled = setOf("Planner", "Legacy")
        assertEquals(setOf("Planner", "Legacy", "Alpine"), bulkEnableSkills(enabled, listOf("Alpine", "Planner")))
        assertEquals(setOf("Legacy"), bulkDisableSkills(enabled, listOf("Planner", "Missing")))
        assertEquals(enabled, bulkEnableSkills(enabled, emptyList()))
        assertEquals(enabled, bulkDisableSkills(enabled, emptyList()))
    }
}
