package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.files.SkillContentResult
import me.rerere.rikkahub.data.files.SkillMetadata

/**
 * Phase 16 audit fix — `skill_get_content` LLM tool.
 *
 * Read-only accessor that returns a skill's full SKILL.md body, description, format,
 * source label, and current enabled state. Sits alongside `use_skill` under the same
 * skills surface (see [createSkillTools]) and needs no approval: it only reads disk,
 * unlike `use_skill` which loads a skill into the active turn.
 *
 * Works on disabled skills too — the user may want the LLM to show them a skill they're
 * considering enabling. The `enabled` field surfaces the current state so the LLM can
 * tell the user whether `use_skill` would work right now.
 *
 * [enabledSkills] is the calling assistant's enabled-skills set (used only to populate
 * the `enabled` flag). [allSkills] is every skill on disk, used to build the
 * `available_skills` list in the not-found envelope. [contentReader] resolves a skill
 * name to its on-disk content with the failure reason kept distinct, so an oversized
 * or malformed skill is never reported as merely missing.
 */
fun skillGetContentTool(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
    contentReader: (String) -> SkillContentResult,
): Tool = Tool(
    name = "skill_get_content",
    description = """
        Read a skill's full markdown + enabled state without running it (works on disabled
        skills too). Use to preview a skill before use_skill.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "The name of the skill to read.")
                })
            },
            required = listOf("name"),
        )
    },
    execute = { json ->
        fun notFound(name: String): List<UIMessagePart> = listOf(
            UIMessagePart.Text(ToolErrors.envelopeFor(
                error = "skill_not_found",
                message = "Skill '$name' not found.",
                extra = mapOf(
                    "name" to JsonPrimitive(name),
                    // Capped: skill_search is the discovery path at scale.
                    "available_skills" to buildJsonArray {
                        allSkills.take(100).forEach { add(JsonPrimitive(it.name)) }
                    },
                ),
            ).toString())
        )

        val name = (json.jsonObjectOrNull?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@Tool listOf(
                UIMessagePart.Text(ToolErrors.envelopeFor(error = "missing_required_arg", message = "skill_get_content requires a 'name' argument.", extra = ToolErrors.extraOf("available_skills" to buildJsonArray {
                        allSkills.take(100).forEach { add(JsonPrimitive(it.name)) }
                    })).toString())
            )

        val content = when (val result = contentReader(name)) {
            is SkillContentResult.Ok -> result.content
            SkillContentResult.NotFound -> return@Tool notFound(name)
            is SkillContentResult.TooLarge -> return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "skill_file_too_large",
                        message = "Skill '$name' SKILL.md is ${result.lengthBytes} bytes, over the size cap.",
                    ).toString(),
                ),
            )
            is SkillContentResult.InvalidMetadata -> return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "skill_metadata_invalid",
                        message = "Skill '$name' SKILL.md metadata is invalid: ${result.detail}.",
                    ).toString(),
                ),
            )
            SkillContentResult.PathRejected -> return@Tool listOf(
                UIMessagePart.Text(
                    ToolErrors.envelopeFor(
                        error = "path_outside_skill",
                        message = "Skill '$name' SKILL.md resolves outside its directory.",
                    ).toString(),
                ),
            )
        }
        val payload = buildJsonObject {
            put("name", content.name)
            put("description", content.description)
            content.format?.let { put("format", it) }
            content.sourceLabel?.let { put("source_label", it) }
            put("enabled", name in enabledSkills)
            put("content_md", content.contentMd)
            content.argsSchema?.let { put("args_schema", it) }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
