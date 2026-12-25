package me.rerere.rikkahub.skills

import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import me.rerere.rikkahub.data.files.SkillManager

/**
 * Single-skill export: packs a skill directory into a zip shaped
 * `<skillName>/SKILL.md` plus its attached files, which the zip importer
 * already accepts.
 *
 * Internal state never leaves the device through an export: every path
 * segment starting with a dot is excluded, which covers the rollback
 * snapshots (`.skill-versions`), the origin sidecar (`.skill-origin.json`)
 * and the seeding sentinels (`.seeded`, `.core-bundled-hash`,
 * `.user-overridden`). JS secrets are not files in the skill directory at
 * all (they live in encrypted preferences), so they cannot be packed here.
 * Symlinks pointing outside the skill directory are skipped instead of
 * followed.
 */
object SkillExporter {

    /** Number of files written, or failure when the directory is not exportable. */
    fun exportSkillZip(skillDir: File, skillName: String, out: OutputStream): Result<Int> =
        runCatching {
            require(skillDir.isDirectory) { "skill directory missing" }
            val root = skillDir.canonicalFile
            val files = collectExportableFiles(root)
            require(files.any { it.relativeTo(root).path == "SKILL.md" }) {
                "skill directory has no SKILL.md"
            }
            require(files.size <= SkillManager.MAX_SKILL_PACKAGE_FILES) {
                "skill exceeds the package file limit"
            }
            var totalBytes = 0L
            ZipOutputStream(out).use { zip ->
                for (file in files) {
                    totalBytes += file.length()
                    require(totalBytes <= SkillManager.MAX_SKILL_PACKAGE_BYTES) {
                        "skill exceeds the package size limit"
                    }
                    val entryName = skillName + "/" +
                        file.relativeTo(root).path.replace(File.separatorChar, '/')
                    zip.putNextEntry(ZipEntry(entryName))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            files.size
        }

    internal fun collectExportableFiles(root: File): List<File> {
        val canonicalRoot = root.canonicalFile
        val rootPath = canonicalRoot.toPath()
        return canonicalRoot.walkTopDown()
            .onEnter { dir -> dir == canonicalRoot || isExportableSegment(dir.name) }
            .filter { it.isFile }
            .filter { file ->
                val relative = file.relativeTo(canonicalRoot).path
                val canonicalPath = file.canonicalFile.toPath()
                isExportableSkillPath(relative) &&
                    canonicalPath != rootPath && canonicalPath.startsWith(rootPath)
            }
            .sortedBy { it.relativeTo(canonicalRoot).path }
            .toList()
    }

    /** A relative skill path is exportable when no segment is hidden/internal. */
    internal fun isExportableSkillPath(relativePath: String): Boolean =
        relativePath.split('/', '\\').all { isExportableSegment(it) }

    private fun isExportableSegment(segment: String): Boolean =
        segment.isNotEmpty() && !segment.startsWith(".")
}
