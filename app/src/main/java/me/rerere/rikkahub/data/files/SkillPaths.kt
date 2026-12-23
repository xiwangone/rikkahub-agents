package me.rerere.rikkahub.data.files

import java.io.File
import me.rerere.workspace.resolveDeleteTarget

internal object SkillPaths {
    /** App-reserved marker file names inside a skill directory; never package content. */
    val RESERVED_FILE_NAMES: Set<String> = setOf(
        ".skill-origin.json",
        ".seeded",
        ".core-bundled-hash",
        ".user-overridden",
        ".asset-hash",
    )

    fun isReservedFilePath(relativePath: String): Boolean =
        relativePath.split('/').any { it in RESERVED_FILE_NAMES }

    /**
     * Names that can never be a user skill directory: hidden (dot-prefixed) names are
     * reserved for app-internal state under the skills root (version backups, staging
     * and backup temp dirs), so an imported package declaring such a name must not be
     * able to replace that state.
     */
    fun isReservedSkillName(skillName: String): Boolean =
        skillName.isBlank() || skillName.startsWith(".") ||
            skillName.contains('/') || skillName.contains('\\')

    fun resolveSkillDir(skillsRoot: File, skillName: String): File? {
        if (isReservedSkillName(skillName)) return null

        val canonicalRoot = skillsRoot.canonicalFile
        val canonicalDir = canonicalRoot.resolve(skillName).canonicalFile
        val parent = canonicalDir.parentFile ?: return null

        if (parent != canonicalRoot) return null
        if (!canonicalDir.isSameOrInside(canonicalRoot)) return null

        return canonicalDir
    }

    fun resolveSkillFile(skillDir: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null

        val canonicalSkillDir = skillDir.canonicalFile
        val canonicalTarget = canonicalSkillDir.resolve(relativePath).canonicalFile

        return canonicalTarget.takeIf { it.isSameOrInside(canonicalSkillDir) }
    }

    /**
     * Resolve a deletion target inside [skillDir]: the parent directory is
     * canonicalised and must stay inside, the final component stays literal
     * so deleting a symbolic link removes the link itself, not its target.
     * Absolute paths and parent-directory escapes resolve to null.
     */
    fun resolveSkillFileForDelete(skillDir: File, relativePath: String): File? {
        if (relativePath.isBlank()) return null
        if (relativePath.startsWith('/') || relativePath.startsWith('\\')) return null
        return runCatching {
            resolveDeleteTarget(skillDir, relativePath, backslashAsSeparator = false)
        }.getOrNull()
    }

    /**
     * Resolve [fileName] inside [skillDir], preferring the locale-matched variant
     * (`SKILL.zh.md` for `SKILL.md` under a zh locale — see [SkillLocale]).
     * Containment-checked exactly like [resolveSkillFile]: a candidate that would
     * escape the skill directory fails the whole resolution (null).
     *
     * Returns the first existing candidate, or the default [fileName] path (which
     * may not exist — callers check) when no localized variant is present.
     */
    fun resolveLocalizedSkillFile(skillDir: File, fileName: String, localeTag: String?): File? {
        for (candidate in SkillLocale.localizedCandidates(fileName, localeTag)) {
            val resolved = resolveSkillFile(skillDir, candidate) ?: return null
            if (resolved.isFile) return resolved
        }
        return resolveSkillFile(skillDir, fileName)
    }

    private fun File.isSameOrInside(root: File): Boolean {
        val rootPath = root.canonicalFile.path
        val currentPath = canonicalFile.path
        return currentPath == rootPath || currentPath.startsWith(rootPath + File.separator)
    }
}
