package me.rerere.rikkahub.skills

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Export packs `<name>/SKILL.md` plus attached files and nothing internal:
 * rollback snapshots, the origin sidecar and seeding sentinels stay behind,
 * and the result round-trips through the zip importer.
 */
class SkillExporterTest {

    private lateinit var skillDir: File

    @Before
    fun setup() {
        skillDir = Files.createTempDirectory("skill-export-test").toFile()
        write("SKILL.md", "---\nname: demo\ndescription: demo skill\n---\nbody")
        write("scripts/run.js", "function main() {}")
        write("references/notes.txt", "notes")
        write(".skill-versions/v1/SKILL.md", "old")
        write(".skill-origin.json", "{}")
        write(".seeded", "")
        write(".core-bundled-hash", "abc")
        write(".user-overridden", "")
        write("scripts/.hidden", "hidden")
    }

    @After
    fun teardown() {
        runCatching { skillDir.deleteRecursively() }
    }

    private fun write(relativePath: String, content: String) {
        val file = skillDir.resolve(relativePath)
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    private fun exportEntries(): Map<String, String> {
        val out = ByteArrayOutputStream()
        val result = SkillExporter.exportSkillZip(skillDir, "demo", out)
        assertTrue(result.isSuccess)
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries[entry.name] = zip.readBytes().decodeToString()
                entry = zip.nextEntry
            }
        }
        return entries
    }

    @Test fun `export contains skill files under the skill name`() {
        val entries = exportEntries()
        assertEquals(
            setOf("demo/SKILL.md", "demo/scripts/run.js", "demo/references/notes.txt"),
            entries.keys,
        )
        assertTrue(entries.getValue("demo/SKILL.md").contains("name: demo"))
    }

    @Test fun `export excludes internal state and hidden files`() {
        val entries = exportEntries()
        assertFalse(entries.keys.any { it.contains(".skill-versions") })
        assertFalse(entries.keys.any { it.contains(".skill-origin") })
        assertFalse(entries.keys.any { it.contains(".seeded") })
        assertFalse(entries.keys.any { it.contains(".core-bundled-hash") })
        assertFalse(entries.keys.any { it.contains(".user-overridden") })
        assertFalse(entries.keys.any { it.contains(".hidden") })
    }

    @Test fun `export round trips through the zip importer`() {
        val out = ByteArrayOutputStream()
        assertTrue(SkillExporter.exportSkillZip(skillDir, "demo", out).isSuccess)
        val destDir = Files.createTempDirectory("skill-export-import").toFile()
        try {
            val imported = SkillZipImporter.extractZipToDir(
                ByteArrayInputStream(out.toByteArray()),
                destDir,
            )
            assertTrue(imported.isSuccess)
            val root = imported.getOrThrow()
            assertEquals("demo", root.name)
            assertTrue(root.resolve("SKILL.md").isFile)
            assertTrue(root.resolve("scripts/run.js").isFile)
            assertFalse(root.resolve(".skill-origin.json").exists())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test fun `export fails without SKILL md`() {
        skillDir.resolve("SKILL.md").delete()
        val result = SkillExporter.exportSkillZip(
            skillDir,
            "demo",
            ByteArrayOutputStream(),
        )
        assertTrue(result.isFailure)
    }

    @Test fun `symlink escaping the skill directory is skipped`() {
        val outside = Files.createTempFile("skill-export-outside", ".txt").toFile()
        try {
            outside.writeText("outside")
            val link = skillDir.resolve("linked.txt")
            val created = runCatching {
                Files.createSymbolicLink(link.toPath(), outside.toPath())
            }.isSuccess
            if (!created) return
            val entries = exportEntries()
            assertFalse(entries.keys.any { it.contains("linked.txt") })
        } finally {
            outside.delete()
        }
    }

    @Test fun `export through symlinked root still collects inside files only`() {
        val parent = Files.createTempDirectory("skill-export-rootlink").toFile()
        try {
            val realRoot = parent.resolve("demo").apply { mkdirs() }
            realRoot.resolve("SKILL.md").writeText("---\nname: demo\ndescription: d\n---\nbody")
            val sibling = parent.resolve("demo-escape").apply { mkdirs() }
            sibling.resolve("secret.txt").writeText("outside")
            Files.createSymbolicLink(
                realRoot.resolve("linked.txt").toPath(),
                sibling.resolve("secret.txt").toPath(),
            )
            val rootLink = parent.resolve("demo-link")
            Files.createSymbolicLink(rootLink.toPath(), realRoot.toPath())
            val collected = SkillExporter.collectExportableFiles(rootLink)
                .map { it.name }
            assertEquals(listOf("SKILL.md"), collected)
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test fun `export result lists excluded hidden paths but not reserved markers`() {
        write(".gitignore", "*.log")
        write(".hidden/inner.txt", "inner")
        val out = ByteArrayOutputStream()
        val result = SkillExporter.exportSkillZip(skillDir, "demo", out)
        assertTrue(result.isSuccess)
        val outcome = result.getOrThrow()
        assertEquals(3, outcome.exportedFileCount)
        // Reserved markers (.skill-origin.json, .seeded, .core-bundled-hash,
        // .user-overridden) and the rollback snapshot directory are internal
        // state and stay unlisted; user hidden files are named.
        assertEquals(
            listOf(".gitignore", ".hidden/inner.txt", "scripts/.hidden"),
            outcome.excludedHiddenPaths,
        )
        assertEquals(3, outcome.excludedHiddenCount)
    }

    @Test fun `excluded hidden path classification skips reserved segments`() {
        assertTrue(SkillExporter.isExcludedHiddenPath(".gitignore"))
        assertTrue(SkillExporter.isExcludedHiddenPath("scripts/.hidden"))
        assertTrue(SkillExporter.isExcludedHiddenPath(".hidden/inner.txt"))
        assertFalse(SkillExporter.isExcludedHiddenPath(".skill-origin.json"))
        assertFalse(SkillExporter.isExcludedHiddenPath(".seeded"))
        assertFalse(SkillExporter.isExcludedHiddenPath(".skill-versions/v1/SKILL.md"))
        assertFalse(SkillExporter.isExcludedHiddenPath("scripts/run.js"))
        assertFalse(SkillExporter.isExcludedHiddenPath("SKILL.md"))
    }

    @Test fun `exportable path rejects hidden segments`() {
        assertTrue(SkillExporter.isExportableSkillPath("SKILL.md"))
        assertTrue(SkillExporter.isExportableSkillPath("scripts/run.js"))
        assertFalse(SkillExporter.isExportableSkillPath(".skill-versions/v1/SKILL.md"))
        assertFalse(SkillExporter.isExportableSkillPath("scripts/.hidden"))
        assertFalse(SkillExporter.isExportableSkillPath(""))
    }
}
