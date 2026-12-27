package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillSource

/** Default per-assistant character budget for the lazy-skill catalog in the system prompt. */
internal const val DEFAULT_SKILL_CATALOG_BUDGET_CHARS = 8_000

/** Budget value meaning "no catalog truncation" (the pre-budget behavior). */
internal const val SKILL_CATALOG_BUDGET_UNLIMITED = 0

private const val MAX_PROMPT_SKILL_NAME_CHARS = 128
private const val MAX_PROMPT_SKILL_DESCRIPTION_CHARS = 1024

/** Keep metadata from breaking the available_skills XML-like wrapper or bloating the prompt. */
internal fun escapeSkillPromptMetadata(value: String, limit: Int): String =
    value.take(limit).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

private fun skillCatalogEntry(skill: SkillMetadata): String = buildString {
    appendLine("  <skill>")
    appendLine("    <name>${escapeSkillPromptMetadata(skill.name, MAX_PROMPT_SKILL_NAME_CHARS)}</name>")
    appendLine(
        "    <description>" +
            escapeSkillPromptMetadata(skill.description, MAX_PROMPT_SKILL_DESCRIPTION_CHARS) +
            "</description>"
    )
    appendLine("  </skill>")
}

/**
 * Render the lazy-skill catalog entries within [budgetChars] characters.
 *
 * Entries keep the incoming order and truncation only drops the tail, so the
 * rendered prefix stays byte-stable across turns for provider prompt caching.
 * A budget of [SKILL_CATALOG_BUDGET_UNLIMITED] (or any non-positive value)
 * renders every entry. At least one entry is always rendered when [lazy] is
 * non-empty, even if that single entry exceeds the budget. When entries are
 * omitted, a notice states how many were shown and points at `skill_search`
 * so omitted skills stay discoverable instead of silently invisible.
 *
 * The budget counts rendered entry blocks only; the surrounding header and
 * the truncation notice are not charged against it. Auto-load skill bodies
 * are inlined elsewhere and are not part of this catalog or its budget.
 */
internal fun buildSkillCatalogEntries(lazy: List<SkillMetadata>, budgetChars: Int): String {
    if (lazy.isEmpty()) return ""
    val entries = lazy.map { skillCatalogEntry(it) }
    if (budgetChars <= SKILL_CATALOG_BUDGET_UNLIMITED) {
        return entries.joinToString(separator = "")
    }
    val shown = StringBuilder()
    var shownCount = 0
    for (entry in entries) {
        if (shownCount > 0 && shown.length + entry.length > budgetChars) break
        shown.append(entry)
        shownCount++
    }
    if (shownCount < entries.size) {
        val omitted = entries.size - shownCount
        shown.appendLine("  <truncated shown=\"$shownCount\" total=\"${entries.size}\" />")
        shown.appendLine(
            "  $omitted more enabled skills are not listed here to save context. " +
                "Use the `skill_search` tool to find skills by keyword, then load one with `use_skill`."
        )
    }
    return shown.toString()
}

/** One `skill_search` result row; [enabled] mirrors the assistant's enabled set. */
internal data class SkillSearchHit(
    val name: String,
    val description: String,
    val source: SkillSource,
    val enabled: Boolean,
    val autoLoad: Boolean,
    val score: Int,
)

private const val MAX_SEARCH_DESCRIPTION_CHARS = 240

/**
 * Score [skills] against a keyword [query] and return the best matches.
 *
 * Every whitespace-separated token must match the name or description
 * (case-insensitive substring), so multi-word queries narrow instead of
 * widening. Name matches outrank description matches and exact name matches
 * outrank both; ties keep the incoming list order for determinism. Disabled
 * skills are included with `enabled=false`: search is read-only discovery
 * and never enables or loads a skill. Descriptions are clamped so a wide
 * query cannot flood the context.
 */
internal fun searchSkills(
    skills: List<SkillMetadata>,
    enabledSkills: Set<String>,
    query: String,
    limit: Int,
): List<SkillSearchHit> {
    val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty() || limit <= 0) return emptyList()
    val normalizedQuery = tokens.joinToString(" ")
    return skills.mapIndexedNotNull { index, skill ->
        val name = skill.name.lowercase()
        val description = skill.description.lowercase()
        var score = 0
        for (token in tokens) {
            score += when {
                name == token -> 100
                name.startsWith(token) -> 60
                name.contains(token) -> 40
                description.contains(token) -> 10
                else -> return@mapIndexedNotNull null
            }
        }
        if (name == normalizedQuery) score += 100
        if (description.contains(normalizedQuery)) score += 5
        index to SkillSearchHit(
            name = skill.name,
            description = skill.description.take(MAX_SEARCH_DESCRIPTION_CHARS),
            source = skill.source,
            enabled = skill.name in enabledSkills,
            autoLoad = skill.autoLoad,
            score = score,
        )
    }.sortedWith(compareByDescending<Pair<Int, SkillSearchHit>> { it.second.score }.thenBy { it.first })
        .take(limit)
        .map { it.second }
}
