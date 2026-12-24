package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.ui.components.setting.SkillMdValidation
import me.rerere.rikkahub.ui.components.setting.validateSkillMd
import org.junit.Assert.assertEquals
import org.junit.Test

class SkillMdValidationTest {
    @Test
    fun `valid skill md passes`() {
        val content = "---\nname: demo\ndescription: does things\n---\n\nbody"
        assertEquals(SkillMdValidation.OK, validateSkillMd(content, "demo"))
    }

    @Test
    fun `renamed skill is rejected`() {
        val content = "---\nname: other\ndescription: does things\n---\n\nbody"
        assertEquals(SkillMdValidation.NAME_MISMATCH, validateSkillMd(content, "demo"))
    }

    @Test
    fun `missing description is rejected`() {
        val content = "---\nname: demo\n---\n\nbody"
        assertEquals(SkillMdValidation.DESCRIPTION_MISSING, validateSkillMd(content, "demo"))
    }

    @Test
    fun `blank description is rejected`() {
        val content = "---\nname: demo\ndescription: \"  \"\n---\n\nbody"
        assertEquals(SkillMdValidation.DESCRIPTION_MISSING, validateSkillMd(content, "demo"))
    }

    @Test
    fun `broken frontmatter is rejected as invalid frontmatter`() {
        assertEquals(SkillMdValidation.FRONTMATTER_INVALID, validateSkillMd("no frontmatter", "demo"))
        assertEquals(
            SkillMdValidation.FRONTMATTER_INVALID,
            validateSkillMd("---\nname: [unclosed\n---\nbody", "demo"),
        )
        assertEquals(
            SkillMdValidation.FRONTMATTER_INVALID,
            validateSkillMd("---\ndescription: does things\n---\nbody", "demo"),
        )
    }
}
