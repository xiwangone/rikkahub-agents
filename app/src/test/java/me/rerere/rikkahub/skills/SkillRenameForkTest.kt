package me.rerere.rikkahub.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRenameForkTest {

    @Test
    fun `rename conflict is case insensitive`() {
        assertEquals(
            SkillNameProblem.CONFLICT,
            skillNameProblem("Other-Skill", listOf("my-skill", "other-skill"), currentName = "my-skill"),
        )
    }

    @Test
    fun `case only rename of itself is allowed`() {
        assertNull(
            skillNameProblem("My-Skill", listOf("my-skill", "other"), currentName = "my-skill"),
        )
    }

    @Test
    fun `same blank and path names are rejected`() {
        assertEquals(
            SkillNameProblem.SAME_AS_CURRENT,
            skillNameProblem("my-skill", listOf("my-skill"), currentName = "my-skill"),
        )
        assertEquals(SkillNameProblem.BLANK, skillNameProblem("  ", listOf("my-skill")))
        assertEquals(SkillNameProblem.INVALID, skillNameProblem("../escape", listOf("my-skill")))
        assertEquals(SkillNameProblem.INVALID, skillNameProblem(".hidden", listOf("my-skill")))
        assertEquals(SkillNameProblem.INVALID, skillNameProblem("a/b", listOf("my-skill")))
    }

    @Test
    fun `copy suggestion skips taken names`() {
        assertEquals("demo-copy", suggestedCopyName("demo", listOf("demo")))
        assertEquals(
            "demo-copy-3",
            suggestedCopyName("demo", listOf("demo", "demo-copy", "Demo-Copy-2")),
        )
    }

    @Test
    fun `frontmatter name rewrite keeps body and other fields`() {
        val content = "---\nname: old-name\ndescription: keep me\nauto_load: true\n---\n\n# Body\nname: not-frontmatter\n"
        val rewritten = rewriteSkillMdName(content, "new-name")
        assertEquals(
            "---\nname: \"new-name\"\ndescription: keep me\nauto_load: true\n---\n\n# Body\nname: not-frontmatter\n",
            rewritten,
        )
    }

    @Test
    fun `frontmatter name rewrite round trips yaml typed names as text`() {
        // Unquoted, YAML types these names as null / boolean / date values and
        // the parsed name disappears; the rewrite always double-quotes.
        for (name in listOf("null", "true", "2026-01-01")) {
            val content = "---\nname: old-name\ndescription: keep me\n---\nbody\n"
            val rewritten = rewriteSkillMdName(content, name)
            assertTrue(rewritten != null)
            val parsed = me.rerere.rikkahub.data.files.SkillFrontmatterParser
                .parse(rewritten.orEmpty())
            assertEquals(name, parsed["name"])
            assertTrue(rewritten.orEmpty().contains("name: \"$name\""))
        }
    }

    @Test
    fun `frontmatter rewrite refuses missing name or frontmatter`() {
        assertNull(rewriteSkillMdName("# no frontmatter\n", "new-name"))
        assertNull(rewriteSkillMdName("---\ndescription: x\n---\nbody\n", "new-name"))
    }

    @Test
    fun `package retarget drops reserved markers and rewrites localized names`() {
        val files = mapOf(
            "SKILL.md" to "---\nname: old\ndescription: d\n---\nbody\n".toByteArray(),
            "SKILL.zh.md" to "---\nname: old\ndescription: d\n---\nbody\n".toByteArray(),
            "scripts/run.js" to "console.log(1)".toByteArray(),
            ".skill-origin.json" to "{}".toByteArray(),
            ".seeded" to "1".toByteArray(),
            ".asset-hash" to "abc".toByteArray(),
        )
        val retargeted = retargetSkillPackage(files, "new-name")
        assertTrue(retargeted != null)
        val result = retargeted ?: emptyMap()
        assertEquals(setOf("SKILL.md", "SKILL.zh.md", "scripts/run.js"), result.keys)
        assertTrue(result.getValue("SKILL.md").toString(Charsets.UTF_8).contains("name: \"new-name\""))
        assertTrue(result.getValue("SKILL.zh.md").toString(Charsets.UTF_8).contains("name: \"new-name\""))
        // No secret material rides along: secrets live outside the package and
        // the transform only carries the listed package files.
        assertFalse(result.keys.any { it.contains("secret", ignoreCase = true) })
    }

    @Test
    fun `package retarget refuses missing main file`() {
        assertNull(retargetSkillPackage(mapOf("a.txt" to "x".toByteArray()), "new-name"))
    }

    @Test
    fun `derived origin records source without remote address`() {
        val meta = derivedOriginMeta("source-skill", "user")
        assertEquals(SkillOriginType.DERIVED, meta.type)
        assertEquals("source-skill", meta.derivedFromName)
        assertEquals("source-skill", meta.displayAddress)
        assertFalse(meta.isRemote)
        assertNull(meta.sourceUrl)
        assertFalse(meta.autoUpdate)
        assertEquals(meta, SkillOriginMeta.decode(meta.encode()))
    }
}
