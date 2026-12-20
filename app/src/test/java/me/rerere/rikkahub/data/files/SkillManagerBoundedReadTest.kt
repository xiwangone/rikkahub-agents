package me.rerere.rikkahub.data.files

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillManagerBoundedReadTest {

    private fun tempFile(content: ByteArray): File {
        val file = Files.createTempFile("skill", ".md").toFile()
        file.writeBytes(content)
        file.deleteOnExit()
        return file
    }

    @Test
    fun `bounded read returns text at the limit and refuses above it`() {
        assertEquals("abc", readBoundedSkillText(tempFile("abc".toByteArray()), limitBytes = 3))
        assertNull(readBoundedSkillText(tempFile("abcd".toByteArray()), limitBytes = 3))
    }

    @Test
    fun `prefix read caps an oversized skill file at the limit`() {
        val frontmatter = "---\nname: demo\ndescription: demo skill\n---\n"
        val file = tempFile((frontmatter + "x".repeat(100_000)).toByteArray())
        val prefix = readSkillFilePrefix(file, limitBytes = 1024)
        assertTrue(prefix.length <= 1024)
        assertTrue(prefix.startsWith(frontmatter))
        val parsed = SkillFrontmatterParser.parse(prefix)
        assertEquals("demo", parsed["name"])
    }

    @Test
    fun `backup rollback moves the directory back only when the target is absent`() {
        val root = Files.createTempDirectory("skill-rollback").toFile()
        val backup = File(root, "backup").apply { mkdirs() }
        File(backup, "SKILL.md").writeText("body")
        val target = File(root, "target")
        assertTrue(restoreSkillBackupDir(backup, target))
        assertEquals("body", File(target, "SKILL.md").readText())

        val backup2 = File(root, "backup2").apply { mkdirs() }
        assertFalse(restoreSkillBackupDir(backup2, target))
        assertTrue(backup2.isDirectory)
        assertFalse(restoreSkillBackupDir(File(root, "missing"), File(root, "other")))
    }
}
