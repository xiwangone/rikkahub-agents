package me.rerere.rikkahub.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillSourceMetaTest {

    @Test
    fun `origin meta round trips through json`() {
        val meta = SkillOriginMeta(
            type = SkillOriginType.ASSISTANT_CREATED,
            assistantId = "abc-123",
            assistantName = "helper",
            installedAtMs = 42L,
            installedHash = "deadbeef",
            lastEditor = "helper",
            autoUpdate = true,
        )
        assertEquals(meta, SkillOriginMeta.decode(meta.encode()))
    }

    @Test
    fun `unknown type in sidecar decodes as unknown not crash`() {
        val decoded = SkillOriginMeta.decode("""{"type":"FUTURE_KIND","installed_hash":"x"}""")
        assertEquals(SkillOriginType.UNKNOWN, decoded?.type)
        assertNull(SkillOriginMeta.decode("not json"))
    }

    @Test
    fun `only remote origins are remote`() {
        assertTrue(SkillOriginType.REMOTE_URL.isRemote)
        assertTrue(SkillOriginType.REMOTE_GITHUB.isRemote)
        for (type in SkillOriginType.entries) {
            if (type != SkillOriginType.REMOTE_URL && type != SkillOriginType.REMOTE_GITHUB) {
                assertFalse(type.name, type.isRemote)
            }
        }
    }

    @Test
    fun `github tree and raw urls parse to repo ref path`() {
        val tree = parseGitHubSkillSource("https://github.com/acme/skills/tree/main/packs/weather")
        assertEquals("acme/skills", tree?.repoSlug)
        assertEquals("main", tree?.ref)
        assertEquals("packs/weather", tree?.path)

        val raw = parseGitHubSkillSource(
            "https://raw.githubusercontent.com/acme/skills/v2/packs/weather/SKILL.md",
        )
        assertEquals("acme/skills", raw?.repoSlug)
        assertEquals("v2", raw?.ref)
        assertEquals("packs/weather", raw?.path)

        assertNull(parseGitHubSkillSource("https://example.com/SKILL.md"))
    }

    @Test
    fun `remote origin classification splits github and plain url`() {
        assertEquals(
            SkillOriginType.REMOTE_GITHUB,
            remoteOriginFor("https://github.com/acme/skills", "user").type,
        )
        assertEquals(
            SkillOriginType.REMOTE_URL,
            remoteOriginFor("https://example.com/SKILL.md", "user").type,
        )
    }

    @Test
    fun `package hash ignores internal files and reacts to renames`() {
        val base = mapOf(
            "SKILL.md" to "body".toByteArray(),
            "scripts/run.sh" to "echo".toByteArray(),
        )
        val withSidecar = base + (SKILL_ORIGIN_SIDECAR to "{}".toByteArray())
        assertEquals(hashSkillFiles(base), hashSkillFiles(withSidecar))

        val renamed = mapOf(
            "SKILL.md" to "body".toByteArray(),
            "scripts/run2.sh" to "echo".toByteArray(),
        )
        assertFalse(hashSkillFiles(base) == hashSkillFiles(renamed))
    }

    @Test
    fun `package diff reports added removed changed`() {
        val current = mapOf(
            "SKILL.md" to "a".toByteArray(),
            "old.txt" to "x".toByteArray(),
            "same.txt" to "s".toByteArray(),
        )
        val candidate = mapOf(
            "SKILL.md" to "b".toByteArray(),
            "new.txt" to "y".toByteArray(),
            "same.txt" to "s".toByteArray(),
        )
        val diff = diffSkillFiles(current, candidate)
        assertEquals(listOf("new.txt"), diff.added)
        assertEquals(listOf("old.txt"), diff.removed)
        assertEquals(listOf("SKILL.md"), diff.changed)
        assertFalse(diff.isEmpty)
        assertTrue(diffSkillFiles(current, current).isEmpty)
    }

    @Test
    fun `line diff counts added and removed`() {
        val (added, removed) = lineDiffCounts("a\nb\nc", "a\nx\nc\nd")
        assertEquals(2, added)
        assertEquals(1, removed)
    }

    @Test
    fun `declared tools come from frontmatter and code spans only`() {
        val content = """
            ---
            name: demo
            description: demo skill
            allowed-tools: launch_app take_screenshot
            ---
            Mention read_file in prose, but call `write_text_file` in code.
            ```
            ssh_exec --help
            ```
        """.trimIndent()
        val tools = extractDeclaredTools(
            content,
            setOf("read_file", "write_text_file", "ssh_exec", "launch_app"),
        )
        assertEquals(
            listOf("launch_app", "take_screenshot", "write_text_file", "ssh_exec"),
            tools,
        )
    }
}
