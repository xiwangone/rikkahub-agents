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

/**
 * Outcome of a successful export: how many files were packed, and which
 * hidden (dot-prefixed) paths were left out. App-reserved markers and the
 * rollback snapshot directory are internal state, not user content, so they
 * are excluded silently and never listed here; a hidden file the package
 * itself ships (for example `.gitignore`) is listed so the caller can tell
 * the user it was not included instead of dropping it without a word.
 */
data class SkillExportResult(
    val exportedFileCount: Int,
    val excludedHiddenPaths: List<String>,
) {
    val excludedHiddenCount: Int get() = excludedHiddenPaths.size
}

object SkillExporter {

    /** Export outcome, or failure when the directory is not exportable. */
    fun exportSkillZip(
        skillDir: File,
        skillName: String,
        out: OutputStream,
    ): Result<SkillExportResult> =
        runCatching {
            require(skillDir.isDirectory) { "skill directory missing" }
            val root = skillDir.canonicalFile
            val files = collectExportableFiles(root)
            val excludedHiddenPaths = collectExcludedHiddenPaths(root)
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
            SkillExportResult(
                exportedFileCount = files.size,
                excludedHiddenPaths = excludedHiddenPaths,
            )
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

    /**
     * Hidden paths the export leaves out, relative and sorted: files under a
     * dot-prefixed segment that are not app-reserved markers. Reserved
     * directories are pruned instead of walked, and a symlinked directory
     * escaping the skill root is never entered.
     */
    internal fun collectExcludedHiddenPaths(root: File): List<String> {
        val canonicalRoot = root.canonicalFile
        val rootPath = canonicalRoot.toPath()
        return canonicalRoot.walkTopDown()
            .onEnter { dir ->
                dir == canonicalRoot ||
                    (!isReservedSegment(dir.name) &&
                        dir.canonicalFile.toPath().startsWith(rootPath))
            }
            .filter { it.isFile }
            .map { it.relativeTo(canonicalRoot).path.replace(File.separatorChar, '/') }
            .filter { relative ->
                isExcludedHiddenPath(relative) &&
                    canonicalRoot.resolve(relative).canonicalFile.toPath().startsWith(rootPath)
            }
            .sorted()
            .toList()
    }

    /** A relative skill path is exportable when no segment is hidden/internal. */
    internal fun isExportableSkillPath(relativePath: String): Boolean =
        relativePath.split('/', '\\').all { isExportableSegment(it) }

    /**
     * True when [relativePath] is left out only for being hidden: some segment
     * is dot-prefixed and no segment is an app-reserved marker.
     */
    internal fun isExcludedHiddenPath(relativePath: String): Boolean {
        val segments = relativePath.split('/', '\\').filter { it.isNotEmpty() }
        return segments.any { it.startsWith(".") } &&
            segments.none { isReservedSegment(it) }
    }

    private fun isReservedSegment(segment: String): Boolean =
        segment in RESERVED_SKILL_FILE_NAMES || segment == VERSIONS_DIR_NAME

    private fun isExportableSegment(segment: String): Boolean =
        segment.isNotEmpty() && !segment.startsWith(".")

    /** Rollback snapshot directory name; internal state, never user content. */
    private const val VERSIONS_DIR_NAME = ".skill-versions"
}
