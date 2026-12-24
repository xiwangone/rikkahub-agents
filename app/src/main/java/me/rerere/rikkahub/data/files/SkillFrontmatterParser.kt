package me.rerere.rikkahub.data.files

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

object SkillFrontmatterParser {
    private val frontmatterEndRegex = Regex("""\r?\n---(?:\r?\n|$)""")

    fun parse(content: String): SkillFrontmatter {
        if (!content.startsWith("---")) return SkillFrontmatter.Empty
        val endRange = findFrontmatterEndRange(content) ?: return SkillFrontmatter.Empty
        val yamlContent = content.substring(3, endRange.first).trim()
        if (yamlContent.isEmpty()) return SkillFrontmatter.Empty

        return runCatching {
            val values = createYaml().load<Any?>(yamlContent) as? Map<*, *>
                ?: return SkillFrontmatter.Empty
            SkillFrontmatter(
                values.entries.mapNotNull { (key, value) ->
                    (key as? String)?.let { it to value }
                }.toMap()
            )
        }.getOrDefault(SkillFrontmatter.Empty)
    }

    fun extractBody(content: String): String {
        if (!content.startsWith("---")) return content
        val endRange = findFrontmatterEndRange(content) ?: return content
        return content.substring(endRange.last + 1).trimStart('\r', '\n')
    }

    private fun findFrontmatterEndRange(content: String): IntRange? {
        if (!content.startsWith("---")) return null
        return frontmatterEndRegex.find(content, startIndex = 3)?.range
    }

    private fun createYaml(): Yaml {
        val options = LoaderOptions().apply {
            isAllowDuplicateKeys = false
            maxAliasesForCollections = 50
            nestingDepthLimit = 50
            codePointLimit = 1_000_000
        }
        return Yaml(SafeConstructor(options))
    }
}

class SkillFrontmatter internal constructor(
    private val values: Map<String, Any?>,
) {
    /**
     * Scalar value as text. YAML types unquoted scalars, so `auto_load: true`
     * arrives as Boolean and `version: 3` as Int; coercing scalars here keeps
     * every caller from silently reading those fields as absent. Collections
     * and maps are not scalars and stay null (see [getStringList]).
     */
    operator fun get(key: String): String? = when (val value = values[key]) {
        is String -> value
        is Boolean, is Number -> value.toString()
        else -> null
    }

    /**
     * List value as text entries. Accepts a YAML sequence (`- read_file`),
     * an inline sequence (`[read_file, run_js]`), and a plain scalar split on
     * commas/whitespace (`read_file, run_js`) so all three spellings of a
     * tool list extract the same entries.
     */
    fun getStringList(key: String): List<String> = when (val value = values[key]) {
        is List<*> -> value.mapNotNull { entry ->
            when (entry) {
                is String -> entry.trim().takeIf { it.isNotBlank() }
                is Boolean, is Number -> entry.toString()
                else -> null
            }
        }
        is String -> value.split(Regex("""[\s,]+""")).map { it.trim() }.filter { it.isNotBlank() }
        else -> emptyList()
    }

    companion object {
        internal val Empty = SkillFrontmatter(emptyMap())
    }
}
