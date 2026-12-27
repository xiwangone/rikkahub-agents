package me.rerere.rikkahub.skills

import me.rerere.rikkahub.data.files.SkillPaths
import me.rerere.rikkahub.data.files.normalizedSkillKey

/** Why a candidate skill name cannot be used for a rename or a copy. */
enum class SkillNameProblem {
    BLANK,
    INVALID,
    SAME_AS_CURRENT,
    CONFLICT,
}

/** Outcome of a rename or copy: success, a name problem, or an IO failure. */
sealed class SkillRenameResult {
    data object Success : SkillRenameResult()
    data class Rejected(val problem: SkillNameProblem) : SkillRenameResult()
    data object Failed : SkillRenameResult()

    /**
     * The rename failed and rolling it back also failed, so on-disk
     * state may be split between the old and new names. Distinct from
     * [Failed] (nothing changed / fully rolled back): the user must
     * review the skill directory instead of assuming it is untouched.
     */
    data class RecoveryRequired(val detail: String) : SkillRenameResult()
}

private const val MAX_SKILL_NAME_LENGTH = 64

/**
 * Validate [candidate] as the new name for a skill. [existingNames] holds every
 * installed skill name (user and built-in); a case-insensitive match is a
 * conflict, except a case-only rename of [currentName] itself. Names keep the
 * permissive shape manual creation allows (any script), but path separators,
 * dot-prefixed hidden names, and control characters are refused because the
 * name is also the on-disk directory name.
 */
fun skillNameProblem(
    candidate: String,
    existingNames: Collection<String>,
    currentName: String? = null,
): SkillNameProblem? {
    val name = candidate.trim()
    if (name.isBlank()) return SkillNameProblem.BLANK
    val invalidShape = name.length > MAX_SKILL_NAME_LENGTH ||
        SkillPaths.isReservedSkillName(name) ||
        name.any { it.isISOControl() }
    if (invalidShape) return SkillNameProblem.INVALID
    if (currentName != null && name == currentName) return SkillNameProblem.SAME_AS_CURRENT
    val key = name.normalizedSkillKey()
    val conflict = existingNames.any { existing ->
        existing.normalizedSkillKey() == key &&
            !(currentName != null && existing.normalizedSkillKey() == currentName.normalizedSkillKey())
    }
    return if (conflict) SkillNameProblem.CONFLICT else null
}

/** First free "<name>-copy", "<name>-copy-2", ... suggestion for a copy dialog. */
fun suggestedCopyName(sourceName: String, existingNames: Collection<String>): String {
    val taken = existingNames.mapTo(HashSet()) { it.normalizedSkillKey() }
    var candidate = "$sourceName-copy"
    var suffix = 2
    while (candidate.normalizedSkillKey() in taken) {
        candidate = "$sourceName-copy-$suffix"
        suffix++
    }
    return candidate
}

private val FrontmatterNameLine = Regex("""(?m)^name[ \t]*:.*$""")

/**
 * Quote a scalar for YAML frontmatter output. Always double-quoted: a plain
 * scalar such as `null`, `true`, or a date is typed by YAML parsers as a
 * non-string value, so an unquoted name would not round-trip as text.
 */
internal fun yamlDoubleQuote(value: String): String = buildString {
    append('"')
    for (ch in value) {
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(ch)
        }
    }
    append('"')
}

/**
 * Rewrite the `name:` line inside the leading YAML frontmatter of [content]
 * to [newName], leaving the body and every other frontmatter field untouched.
 * Returns null when there is no frontmatter or no name line to rewrite, so a
 * rename never guesses at a malformed file.
 */
fun rewriteSkillMdName(content: String, newName: String): String? {
    if (!content.startsWith("---")) return null
    val end = Regex("""\r?\n---(?:\r?\n|$)""").find(content, startIndex = 3) ?: return null
    val frontmatter = content.substring(3, end.range.first)
    val match = FrontmatterNameLine.find(frontmatter) ?: return null
    val rewritten = frontmatter.replaceRange(match.range, "name: ${yamlDoubleQuote(newName)}")
    return "---" + rewritten + content.substring(end.range.first)
}

/** True for the root SKILL.md and its localized siblings (SKILL.<lang>.md). */
fun isSkillMdPath(relativePath: String): Boolean {
    if ('/' in relativePath) return false
    return relativePath == "SKILL.md" ||
        (relativePath.startsWith("SKILL.") && relativePath.endsWith(".md"))
}

/**
 * Package transform shared by rename snapshots and copies: drop app-reserved
 * marker files and rewrite the declared name in every root SKILL*.md.
 * Returns null when the main SKILL.md is missing or its name cannot be
 * rewritten; a localized sibling without a rewritable name is dropped rather
 * than shipped declaring the old name.
 */
fun retargetSkillPackage(
    files: Map<String, ByteArray>,
    newName: String,
): Map<String, ByteArray>? {
    val main = files["SKILL.md"] ?: return null
    val rewrittenMain = rewriteSkillMdName(main.toString(Charsets.UTF_8), newName) ?: return null
    val result = LinkedHashMap<String, ByteArray>()
    for ((path, bytes) in files) {
        if (isInternalSkillPath(path)) continue
        when {
            path == "SKILL.md" -> result[path] = rewrittenMain.toByteArray(Charsets.UTF_8)
            isSkillMdPath(path) -> {
                val rewritten = rewriteSkillMdName(bytes.toString(Charsets.UTF_8), newName)
                if (rewritten != null) result[path] = rewritten.toByteArray(Charsets.UTF_8)
            }
            else -> result[path] = bytes
        }
    }
    return result
}

/**
 * Origin record for a copy: type DERIVED pointing at the source skill, with no
 * remote address and no inherited update preference, so the copy never checks
 * or applies updates meant for the source. JS secrets are keyed by skill name
 * in a separate store and are deliberately not part of this record or of the
 * copied package.
 */
fun derivedOriginMeta(sourceName: String, editor: String): SkillOriginMeta =
    SkillOriginMeta(
        type = SkillOriginType.DERIVED,
        derivedFromName = sourceName,
        lastEditor = editor,
    )

/**
 * Record a freshly copied skill as DERIVED from [sourceName], stamping the
 * copy's package hash as its baseline. The copy carries no remote address,
 * so it never inherits the source's update checks.
 */
fun SkillSourceStore.recordDerived(skillName: String, sourceName: String, editor: String): Boolean =
    recordInstall(skillName, derivedOriginMeta(sourceName, editor))
