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

    @Test
    fun `sidecar without check fields decodes with badge defaults`() {
        val decoded = SkillOriginMeta.decode(
            """{"type":"REMOTE_URL","source_url":"https://example.com/SKILL.md","installed_hash":"abc"}""",
        )
        assertEquals(0L, decoded?.lastCheckedAtMs)
        assertEquals(false, decoded?.updateAvailable)
        assertEquals("", decoded?.remoteHash)
        assertEquals(false, decoded?.hasUpdateBadge)
    }

    @Test
    fun `check fields round trip through json`() {
        val meta = SkillOriginMeta(
            type = SkillOriginType.REMOTE_GITHUB,
            githubRepo = "acme/skills",
            installedHash = "installed",
            lastCheckedAtMs = 123456L,
            updateAvailable = true,
            remoteHash = "remote",
        )
        assertEquals(meta, SkillOriginMeta.decode(meta.encode()))
    }

    @Test
    fun `update badge needs remote origin and a differing remote hash`() {
        val base = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/SKILL.md",
            installedHash = "installed",
            updateAvailable = true,
            remoteHash = "remote",
        )
        assertTrue(base.hasUpdateBadge)
        // Re-checked as up to date / applied / rolled back clears the flag.
        assertFalse(base.copy(updateAvailable = false).hasUpdateBadge)
        // Stale flag whose remote hash now equals the baseline must not badge.
        assertFalse(base.copy(remoteHash = "installed").hasUpdateBadge)
        // Never checked (blank remote hash) must not badge.
        assertFalse(base.copy(remoteHash = "").hasUpdateBadge)
        // Local origins never badge, even with stray check fields.
        assertFalse(base.copy(type = SkillOriginType.DERIVED).hasUpdateBadge)
        assertFalse(base.copy(type = SkillOriginType.LOCAL_CREATED).hasUpdateBadge)
        // Unknown baseline (bound after the fact) still badges on a differing remote.
        assertTrue(base.copy(installedHash = "").hasUpdateBadge)
    }

    @Test
    fun `batch summary counts outcomes and keeps failure reasons`() {
        val summary = summarizeSkillBatchCheck(
            listOf(
                SkillBatchCheckEntry("a", SkillBatchCheckOutcome.UPDATE_AVAILABLE),
                SkillBatchCheckEntry("b", SkillBatchCheckOutcome.UP_TO_DATE),
                SkillBatchCheckEntry("c", SkillBatchCheckOutcome.UP_TO_DATE),
                SkillBatchCheckEntry("d", SkillBatchCheckOutcome.FAILED, "HTTP 404"),
                SkillBatchCheckEntry("e", SkillBatchCheckOutcome.FAILED, "timeout"),
            ),
        )
        assertEquals(5, summary.total)
        assertEquals(1, summary.updateAvailable)
        assertEquals(2, summary.upToDate)
        assertEquals(2, summary.failed)
        assertEquals(listOf("d", "e"), summary.failures.map { it.skillName })
        assertEquals("HTTP 404", summary.failures.first().failureDetail)

        val empty = summarizeSkillBatchCheck(emptyList())
        assertEquals(0, empty.total)
        assertTrue(empty.failures.isEmpty())
    }

    @Test
    fun `batch entry maps every check outcome`() {
        val available = SkillUpdateCheck.Available(
            files = mapOf("SKILL.md" to "x".toByteArray()),
            diff = SkillPackageDiff(added = emptyList(), removed = emptyList(), changed = listOf("SKILL.md")),
            skillMdAddedLines = 1,
            skillMdRemovedLines = 0,
            newTools = emptyList(),
            localModified = false,
        )
        assertEquals(
            SkillBatchCheckOutcome.UPDATE_AVAILABLE,
            skillBatchCheckEntry("a", available).outcome,
        )
        assertEquals(
            SkillBatchCheckOutcome.UP_TO_DATE,
            skillBatchCheckEntry("a", SkillUpdateCheck.UpToDate).outcome,
        )
        val failed = skillBatchCheckEntry("a", SkillUpdateCheck.Failed("source_gone", "HTTP 404"))
        assertEquals(SkillBatchCheckOutcome.FAILED, failed.outcome)
        assertEquals("HTTP 404", failed.failureDetail)
        assertEquals(
            SkillBatchCheckOutcome.FAILED,
            skillBatchCheckEntry("a", SkillUpdateCheck.NotRemote).outcome,
        )
    }

    @Test
    fun `hidden content files are part of diff and hash, reserved markers are not`() {
        val current = mapOf(
            "SKILL.md" to "a".toByteArray(),
            ".gitignore" to "x".toByteArray(),
            ".skill-origin.json" to "{}".toByteArray(),
        )
        val candidate = mapOf(
            "SKILL.md" to "a".toByteArray(),
            ".gitignore" to "y".toByteArray(),
            ".hidden/new.txt" to "n".toByteArray(),
        )
        val diff = diffSkillFiles(current, candidate)
        assertEquals(listOf(".hidden/new.txt"), diff.added)
        assertEquals(listOf(".gitignore"), diff.changed)
        assertTrue(isInternalSkillPath(".skill-origin.json"))
        assertTrue(isInternalSkillPath("sub/.seeded"))
        assertFalse(isInternalSkillPath(".gitignore"))
        assertFalse(isInternalSkillPath(".hidden/new.txt"))
    }

    @Test
    fun `package problem names reserved files and identity mismatches`() {
        val good = mapOf(
            "SKILL.md" to "---\nname: demo\ndescription: x\n---\nbody".toByteArray(),
        )
        assertEquals(null, skillPackageProblem(good, "demo"))
        assertTrue(skillPackageProblem(good, "other")!!.contains("expected"))
        val reserved = good + (".skill-origin.json" to "{}".toByteArray())
        assertTrue(skillPackageProblem(reserved, "demo")!!.contains("reserved"))
        val noDesc = mapOf("SKILL.md" to "---\nname: demo\n---\nbody".toByteArray())
        assertTrue(skillPackageProblem(noDesc, "demo")!!.contains("description"))
        assertTrue(skillPackageProblem(emptyMap(), "demo")!!.contains("SKILL.md"))
    }

    @Test
    fun `remote declared name round trips and old sidecar decodes without it`() {
        val meta = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/SKILL.md",
            remoteDeclaredName = "original-name",
        )
        assertEquals(meta, SkillOriginMeta.decode(meta.encode()))
        val legacy = SkillOriginMeta.decode(
            """{"type":"REMOTE_URL","source_url":"https://example.com/SKILL.md"}""",
        )
        assertNull(legacy?.remoteDeclaredName)
    }

    @Test
    fun `renaming a remote skill records the old name as remote declared name`() {
        val remote = SkillOriginMeta(
            type = SkillOriginType.REMOTE_GITHUB,
            githubRepo = "acme/skills",
        )
        assertEquals("original", remote.withRenamedLocalName("original").remoteDeclaredName)
        // A further rename keeps the name the remote package declares.
        val renamed = remote.copy(remoteDeclaredName = "original")
        assertEquals("original", renamed.withRenamedLocalName("first-rename").remoteDeclaredName)
        // Local origins carry no remote name.
        val local = SkillOriginMeta(type = SkillOriginType.LOCAL_CREATED)
        assertNull(local.withRenamedLocalName("original").remoteDeclaredName)
    }

    @Test
    fun `update candidate validates against recorded remote name and retargets to local`() {
        val meta = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/SKILL.md",
            remoteDeclaredName = "original",
        )
        val candidate = mapOf(
            "SKILL.md" to "---\nname: original\ndescription: x\n---\nnew body".toByteArray(),
            "SKILL.zh.md" to "---\nname: original\ndescription: x\n---\nbody".toByteArray(),
        )
        val resolution = resolveSkillUpdateCandidate(candidate, "renamed-local", meta)
        assertTrue(resolution is SkillUpdateCandidateResolution.Accepted)
        val accepted = resolution as SkillUpdateCandidateResolution.Accepted
        assertEquals("original", accepted.remoteDeclaredName)
        assertNull(accepted.healedRemoteDeclaredName)
        val parsed = me.rerere.rikkahub.data.files.SkillFrontmatterParser.parse(
            accepted.files.getValue("SKILL.md").toString(Charsets.UTF_8),
        )
        assertEquals("renamed-local", parsed["name"])
        assertTrue(
            accepted.files.getValue("SKILL.zh.md").toString(Charsets.UTF_8)
                .contains("name: \"renamed-local\""),
        )
        // Hash and diff see the retargeted package, matching the renamed local copy.
        assertEquals(null, skillPackageProblem(accepted.files, "renamed-local"))
    }

    @Test
    fun `legacy record heals pure name mismatch and reports it`() {
        val meta = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/SKILL.md",
        )
        val candidate = mapOf(
            "SKILL.md" to "---\nname: original\ndescription: x\n---\nbody".toByteArray(),
        )
        val resolution = resolveSkillUpdateCandidate(candidate, "renamed-local", meta)
        assertTrue(resolution is SkillUpdateCandidateResolution.Accepted)
        val accepted = resolution as SkillUpdateCandidateResolution.Accepted
        assertEquals("original", accepted.remoteDeclaredName)
        assertEquals("original", accepted.healedRemoteDeclaredName)
        assertEquals(null, skillPackageProblem(accepted.files, "renamed-local"))
    }

    @Test
    fun `candidate declaring a third name is rejected not healed over`() {
        val recorded = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/SKILL.md",
            remoteDeclaredName = "original",
        )
        val third = mapOf(
            "SKILL.md" to "---\nname: third\ndescription: x\n---\nbody".toByteArray(),
        )
        assertTrue(
            resolveSkillUpdateCandidate(third, "renamed-local", recorded)
                is SkillUpdateCandidateResolution.Rejected,
        )
        // A name mismatch plus another defect is not a pure rename either.
        val legacy = recorded.copy(remoteDeclaredName = null)
        val broken = mapOf(
            "SKILL.md" to "---\nname: original\n---\nbody".toByteArray(),
        )
        assertTrue(
            resolveSkillUpdateCandidate(broken, "renamed-local", legacy)
                is SkillUpdateCandidateResolution.Rejected,
        )
    }

    @Test
    fun `source key distinguishes remote sources and is null for local`() {
        val url = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/SKILL.md",
        )
        val other = url.copy(sourceUrl = "https://example.com/other.md")
        assertFalse(url.sourceKey() == other.sourceKey())
        assertEquals(
            null,
            SkillOriginMeta(type = SkillOriginType.LOCAL_CREATED).sourceKey(),
        )
    }

    @Test
    fun `stock frontmatter heal records differing declared name only`() {
        val remote = SkillOriginMeta(
            type = SkillOriginType.REMOTE_URL,
            sourceUrl = "https://example.com/skill.zip",
        )
        assertEquals("orig-name", healedRemoteDeclaredName(remote, "local-name", "orig-name"))
        assertNull(healedRemoteDeclaredName(remote, "local-name", "local-name"))
        assertNull(healedRemoteDeclaredName(remote, "local-name", "  "))
        assertNull(healedRemoteDeclaredName(remote, "local-name", null))
        assertNull(
            healedRemoteDeclaredName(
                remote.copy(remoteDeclaredName = "recorded"), "local-name", "other",
            ),
        )
        assertNull(
            healedRemoteDeclaredName(
                SkillOriginMeta(type = SkillOriginType.LOCAL_CREATED), "local-name", "orig-name",
            ),
        )
    }

    @Test
    fun `bindable source url requires http scheme and host`() {
        assertTrue(isBindableSkillSourceUrl("https://github.com/owner/repo/tree/main/skills/x"))
        assertTrue(isBindableSkillSourceUrl("http://lan.local/SKILL.md"))
        assertTrue(isBindableSkillSourceUrl("  https://example.com/skill.zip  "))
        assertFalse(isBindableSkillSourceUrl(""))
        assertFalse(isBindableSkillSourceUrl("example.com/skill.zip"))
        assertFalse(isBindableSkillSourceUrl("ftp://example.com/skill.zip"))
        assertFalse(isBindableSkillSourceUrl("https:///skill.zip"))
        assertFalse(isBindableSkillSourceUrl("not a url"))
    }
}
