package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.files.SkillMetadata

private const val DEFAULT_SEARCH_LIMIT = 20
private const val MAX_SEARCH_LIMIT = 50

/**
 * Read-only `skill_search` tool: keyword discovery over every installed skill,
 * including ones the assistant has not enabled and ones truncated out of the
 * prompt catalog. Searching never enables or loads a skill; `use_skill`
 * still refuses disabled skills, so discovery does not bypass the user's
 * enablement choice. Results are capped in count and description length.
 */
fun skillSearchTool(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
): Tool = Tool(
    name = "skill_search",
    description = """
        Search all installed skills by keyword, including skills not listed in the
        system prompt and skills not enabled for this assistant. Returns name,
        description, source, and enabled state. Use when the skill you need may
        not be listed, then load an enabled skill with use_skill. Searching does
        not enable a skill; if a match is disabled, ask the user to enable it.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Keyword(s) to match against skill names and descriptions.")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum results to return (default 20, max 50).")
                })
            },
            required = listOf("query"),
        )
    },
    execute = { json ->
        val args = json.jsonObjectOrNull
        val query = (args?.get("query") as? JsonPrimitive)?.contentOrNull?.trim()
        if (query.isNullOrBlank()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "missing_required_arg",
                        message = "skill_search requires a non-empty 'query' argument.",
                        hint = "Re-call skill_search with keywords describing the task.",
                    ).toString()
                )
            )
        }
        val limit = ((args?.get("limit") as? JsonPrimitive)?.intOrNull ?: DEFAULT_SEARCH_LIMIT)
            .coerceIn(1, MAX_SEARCH_LIMIT)
        val hits = searchSkills(allSkills, enabledSkills, query, limit)
        val payload = buildJsonObject {
            put("query", query)
            put("total_installed", allSkills.size)
            put("returned", hits.size)
            put("results", buildJsonArray {
                hits.forEach { hit ->
                    add(buildJsonObject {
                        put("name", hit.name)
                        put("description", hit.description)
                        put("source", hit.source.name.lowercase())
                        put("enabled", hit.enabled)
                        put("auto_load", hit.autoLoad)
                    })
                }
            })
            if (hits.isEmpty()) {
                put("hint", "No installed skill matches. Try broader keywords.")
            } else if (hits.any { !it.enabled }) {
                put(
                    "hint",
                    "Disabled matches cannot be loaded with use_skill until the user " +
                        "enables them for this assistant.",
                )
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
