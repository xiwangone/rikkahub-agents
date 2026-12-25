package me.rerere.rikkahub.skills.js

/** Outcome of validating one JS secret entry from the skill detail page. */
enum class SkillSecretInputProblem {
    OK,
    NAME_BLANK,
    NAME_INVALID,
    NAME_TAKEN,
    VALUE_BLANK,
    VALUE_TOO_LONG,
}

const val MAX_SKILL_SECRET_NAME_LENGTH = 64
const val MAX_SKILL_SECRET_VALUE_LENGTH = 8192

private val SECRET_NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")

/**
 * Validate a secret name/value pair before it reaches encrypted storage.
 * The name is what a skill passes as `secret_key`, so it stays a plain
 * identifier; the value is only checked for presence and a sane bound and
 * is never echoed back by the UI after saving.
 */
fun validateSkillSecretInput(
    name: String,
    value: String,
    existingNames: Collection<String>,
    isNew: Boolean,
): SkillSecretInputProblem {
    val trimmedName = name.trim()
    if (trimmedName.isEmpty()) return SkillSecretInputProblem.NAME_BLANK
    if (trimmedName.length > MAX_SKILL_SECRET_NAME_LENGTH ||
        !SECRET_NAME_PATTERN.matches(trimmedName)
    ) {
        return SkillSecretInputProblem.NAME_INVALID
    }
    if (isNew && existingNames.any { it.equals(trimmedName, ignoreCase = true) }) {
        return SkillSecretInputProblem.NAME_TAKEN
    }
    if (value.isBlank()) return SkillSecretInputProblem.VALUE_BLANK
    if (value.length > MAX_SKILL_SECRET_VALUE_LENGTH) {
        return SkillSecretInputProblem.VALUE_TOO_LONG
    }
    return SkillSecretInputProblem.OK
}

/** Secret names bound to one skill, sorted; values are never listed. */
internal fun secretNamesFor(
    pairs: List<Pair<String, String>>,
    skillName: String,
): List<String> =
    pairs.filter { it.first == skillName }.map { it.second }.distinct().sorted()
