package me.rerere.rikkahub.ui.pages.extensions.skills

import me.rerere.rikkahub.data.files.SkillMetadata

/** Case-insensitive local filter over skill display name and description. */
internal fun filterSkills(skills: List<SkillMetadata>, query: String): List<SkillMetadata> {
    val needle = query.trim()
    if (needle.isEmpty()) return skills
    return skills.filter { skill ->
        skill.name.contains(needle, ignoreCase = true) ||
            skill.description.contains(needle, ignoreCase = true)
    }
}

/** Enabled-state filter for the assistant skill selector. */
internal enum class SkillEnabledFilter {
    ALL,
    ENABLED,
    DISABLED,
}

/** Keeps skills whose enabled state matches [filter]; [SkillEnabledFilter.ALL] keeps everything. */
internal fun filterSkillsByEnabled(
    skills: List<SkillMetadata>,
    enabledSkills: Set<String>,
    filter: SkillEnabledFilter,
): List<SkillMetadata> =
    when (filter) {
        SkillEnabledFilter.ALL -> skills
        SkillEnabledFilter.ENABLED -> skills.filter { it.name in enabledSkills }
        SkillEnabledFilter.DISABLED -> skills.filter { it.name !in enabledSkills }
    }

/** Returns [enabledSkills] with every name in [names] added; one set operation for bulk enable. */
internal fun bulkEnableSkills(enabledSkills: Set<String>, names: Collection<String>): Set<String> =
    enabledSkills + names

/** Returns [enabledSkills] with every name in [names] removed; one set operation for bulk disable. */
internal fun bulkDisableSkills(enabledSkills: Set<String>, names: Collection<String>): Set<String> =
    enabledSkills - names.toSet()
