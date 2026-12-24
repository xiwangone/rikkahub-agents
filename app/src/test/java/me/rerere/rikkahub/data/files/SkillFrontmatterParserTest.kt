package me.rerere.rikkahub.data.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SkillFrontmatterParserTest {

    @Test
    fun `boolean auto_load parses as true string`() {
        val fm = SkillFrontmatterParser.parse("---\nname: demo\ndescription: d\nauto_load: true\n---\nbody")
        assertEquals("true", fm["auto_load"])
    }

    @Test
    fun `quoted auto_load stays true string`() {
        val fm = SkillFrontmatterParser.parse("---\nname: demo\ndescription: d\nauto_load: \"true\"\n---\nbody")
        assertEquals("true", fm["auto_load"])
    }

    @Test
    fun `numeric scalar coerces to string`() {
        val fm = SkillFrontmatterParser.parse("---\nname: demo\ndescription: d\nversion: 3\n---\nbody")
        assertEquals("3", fm["version"])
    }

    @Test
    fun `allowed-tools yaml list extracts entries`() {
        val content = "---\nname: demo\ndescription: d\nallowed-tools:\n  - read_file\n  - run_js\n---\nbody"
        val fm = SkillFrontmatterParser.parse(content)
        assertEquals(listOf("read_file", "run_js"), fm.getStringList("allowed-tools"))
    }

    @Test
    fun `allowed-tools inline list extracts entries`() {
        val fm = SkillFrontmatterParser.parse("---\nname: demo\ndescription: d\nallowed-tools: [read_file, run_js]\n---\nbody")
        assertEquals(listOf("read_file", "run_js"), fm.getStringList("allowed-tools"))
    }

    @Test
    fun `allowed-tools scalar splits on comma and space`() {
        val fm = SkillFrontmatterParser.parse("---\nname: demo\ndescription: d\nallowed-tools: read_file, run_js\n---\nbody")
        assertEquals(listOf("read_file", "run_js"), fm.getStringList("allowed-tools"))
    }

    @Test
    fun `missing key is null and empty list`() {
        val fm = SkillFrontmatterParser.parse("---\nname: demo\ndescription: d\n---\nbody")
        assertNull(fm["auto_load"])
        assertEquals(emptyList<String>(), fm.getStringList("allowed-tools"))
    }
}
