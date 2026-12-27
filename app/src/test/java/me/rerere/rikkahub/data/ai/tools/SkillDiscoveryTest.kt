package me.rerere.rikkahub.data.ai.tools

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillDiscoveryTest {

    private fun skill(name: String, description: String, autoLoad: Boolean = false) =
        SkillMetadata(
            name = name,
            description = description,
            autoLoad = autoLoad,
            skillDir = File("/tmp/$name"),
            source = SkillSource.USER,
        )

    @Test
    fun `catalog under budget renders every entry without truncation notice`() {
        val rendered = buildSkillCatalogEntries(
            listOf(skill("alpha", "first"), skill("beta", "second")),
            budgetChars = 8_000,
        )
        assertTrue(rendered.contains("<name>alpha</name>"))
        assertTrue(rendered.contains("<name>beta</name>"))
        assertFalse(rendered.contains("truncated"))
    }

    @Test
    fun `catalog truncation keeps order drops tail and reports counts`() {
        val skills = (1..20).map { skill("skill-$it", "description number $it with padding text") }
        val rendered = buildSkillCatalogEntries(skills, budgetChars = 400)
        assertTrue(rendered.contains("<name>skill-1</name>"))
        assertFalse(rendered.contains("<name>skill-20</name>"))
        assertTrue(rendered.contains("<truncated shown="))
        assertTrue(rendered.contains("total=\"20\""))
        assertTrue(rendered.contains("skill_search"))
        // Prefix stability: a larger budget extends, never reorders.
        val larger = buildSkillCatalogEntries(skills, budgetChars = 800)
        val firstEntry = rendered.substringBefore("<truncated")
        assertTrue(larger.startsWith(firstEntry))
    }

    @Test
    fun `catalog unlimited renders all and tiny budget still renders one entry`() {
        val skills = (1..5).map { skill("s$it", "d".repeat(500)) }
        val unlimited = buildSkillCatalogEntries(skills, budgetChars = 0)
        assertTrue(unlimited.contains("<name>s5</name>"))
        assertFalse(unlimited.contains("truncated"))
        val tiny = buildSkillCatalogEntries(skills, budgetChars = 10)
        assertTrue(tiny.contains("<name>s1</name>"))
        assertTrue(tiny.contains("total=\"5\""))
    }

    @Test
    fun `search ranks name matches above description and includes disabled`() {
        val skills = listOf(
            skill("cooking", "recipes and pdf export"),
            skill("pdf-tools", "merge documents"),
            skill("pdf", "exact name"),
        )
        val hits = searchSkills(skills, enabledSkills = setOf("cooking"), query = "pdf", limit = 20)
        assertEquals(listOf("pdf", "pdf-tools", "cooking"), hits.map { it.name })
        assertEquals(listOf(false, false, true), hits.map { it.enabled })
    }

    @Test
    fun `search requires every token to match and clamps descriptions`() {
        val skills = listOf(
            skill("alpha", "red fox " + "x".repeat(600)),
            skill("beta", "red only"),
        )
        val hits = searchSkills(skills, enabledSkills = emptySet(), query = "red fox", limit = 20)
        assertEquals(listOf("alpha"), hits.map { it.name })
        assertEquals(240, hits.single().description.length)
        assertTrue(searchSkills(skills, emptySet(), query = "  ", limit = 20).isEmpty())
        assertEquals(1, searchSkills(skills, emptySet(), query = "red", limit = 1).size)
    }

    @Test
    fun `discovery tools offered with none enabled and use_skill withheld`() {
        val tools = createSkillTools(
            enabledSkills = emptySet(),
            allSkills = listOf(skill("alpha", "first")),
        )
        assertEquals(listOf("skill_search", "skill_get_content"), tools.map { it.name })
        assertTrue(
            createSkillTools(enabledSkills = emptySet(), allSkills = emptyList()).isEmpty()
        )
    }

    @Test
    fun `skill_search tool returns enabled state and rejects blank query`() = runBlocking {
        val tool = skillSearchTool(
            enabledSkills = setOf("alpha"),
            allSkills = listOf(skill("alpha", "pdf helper"), skill("beta", "pdf other")),
        )
        val result = tool.execute(buildJsonObject { put("query", "pdf") })
        val text = (result.single() as UIMessagePart.Text).text
        assertTrue(text.contains("\"name\":\"alpha\""))
        assertTrue(text.contains("\"enabled\":true"))
        assertTrue(text.contains("\"enabled\":false"))
        assertTrue(text.contains("cannot be loaded"))
        val blank = tool.execute(buildJsonObject { put("query", " ") })
        assertTrue((blank.single() as UIMessagePart.Text).text.contains("missing_required_arg"))
    }
}
