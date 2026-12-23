package me.rerere.rikkahub.data.ai.tools

import java.io.File
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.files.SkillFrontmatterParser
import me.rerere.rikkahub.data.files.SkillLocale
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillPaths


private const val MAX_PROMPT_SKILL_NAME_CHARS = 128
private const val MAX_PROMPT_SKILL_DESCRIPTION_CHARS = 1024

/** Keep metadata from breaking the available_skills XML-like wrapper or bloating the prompt. */
private fun escapeSkillPromptMetadata(value: String, limit: Int): String =
    value.take(limit).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

/**
 * Build the skill tools for an assistant. [skillManager] may be null in JVM unit tests
 * (no Android Context); a local fallback reads skill files directly from each
 * [SkillMetadata.skillDir], which covers the read paths exercised by tests.
 */
fun createSkillTools(
    enabledSkills: Set<String>,
    allSkills: List<SkillMetadata>,
    /**
     * Optional disk helper: supplies the mtime-aware read cache the per-turn auto-load
     * path uses, and backs the read-only `skill_get_content` tool. Everything needed for
     * correctness already lives on [SkillMetadata], so when this is absent the files are
     * read straight from the skill's own directory. Same result, just uncached, and the
     * content tool is not offered.
     */
    skillManager: SkillManager? = null,
): List<Tool> {
    val available = allSkills.filter { it.name in enabledSkills }
    if (available.isEmpty()) return emptyList()

    // Fallback for JVM tests / contexts without a SkillManager: resolve a skill dir by
    // name from the in-memory metadata list (SkillManager resolves by scanning the
    // skills root; the test list is authoritative for the fallback path).
    fun metaDir(name: String): File? = allSkills.firstOrNull { it.name == name }?.skillDir
    fun fallbackReadBody(name: String): String? =
        metaDir(name)?.let { dir ->
            SkillPaths.resolveLocalizedSkillFile(dir, "SKILL.md", SkillLocale.currentLocaleTag())
                ?.takeIf { it.isFile }
                ?.let {
                    me.rerere.rikkahub.data.files.readBoundedSkillText(
                        it,
                        SkillManager.MAX_SKILL_FILE_BYTES,
                    )
                }
                ?.let { SkillFrontmatterParser.extractBody(it) }
        }

    // Fallback content read with the same containment and size rules as the
    // SkillManager path; failure reasons stay distinct instead of collapsing to
    // a null that a caller might retry with an unbounded read.
    fun fallbackContentResult(name: String): me.rerere.rikkahub.data.files.SkillContentResult {
        val dir = metaDir(name)
            ?: return me.rerere.rikkahub.data.files.SkillContentResult.NotFound
        val file = SkillPaths.resolveSkillFile(dir, "SKILL.md")
            ?: return me.rerere.rikkahub.data.files.SkillContentResult.PathRejected
        if (!file.isFile) return me.rerere.rikkahub.data.files.SkillContentResult.NotFound
        val raw = me.rerere.rikkahub.data.files.readBoundedSkillText(
            file,
            SkillManager.MAX_SKILL_FILE_BYTES,
        ) ?: return me.rerere.rikkahub.data.files.SkillContentResult.TooLarge(file.length())
        val frontmatter = SkillFrontmatterParser.parse(raw)
        val declaredName = frontmatter["name"]?.takeIf { it.isNotBlank() }
            ?: return me.rerere.rikkahub.data.files.SkillContentResult.InvalidMetadata("missing name")
        val description = frontmatter["description"]?.takeIf { it.isNotBlank() }
            ?: return me.rerere.rikkahub.data.files.SkillContentResult.InvalidMetadata(
                "missing description",
            )
        return me.rerere.rikkahub.data.files.SkillContentResult.Ok(
            me.rerere.rikkahub.data.files.SkillContent(
                name = declaredName,
                description = description,
                format = frontmatter["format"]?.takeIf { it.isNotBlank() },
                sourceLabel = frontmatter["source-url"]?.takeIf { it.isNotBlank() },
                contentMd = SkillFrontmatterParser.extractBody(raw),
            ),
        )
    }

    // Local accessors; null skillManager routes through the fallback above.
    fun readBody(skillName: String): String? =
        skillManager?.readSkillBody(skillName) ?: fallbackReadBody(skillName)

    return listOf(
        // Phase 16 audit fix — read-only accessor so the LLM can show a skill's content
        // without re-installing it. Sits under the same skills surface as use_skill.
        skillGetContentTool(
            enabledSkills = enabledSkills,
            allSkills = allSkills,
            contentReader = { name ->
                skillManager?.getContentResult(name) ?: fallbackContentResult(name)
            },
        ),
        Tool(
            name = "use_skill",
            description = """
                Load and apply a skill to get specialized instructions or capabilities.
                Call this tool when the user's request matches one of the available skills.
                The loaded content stays in this conversation's context; do not re-call for
                a skill already loaded in this conversation.
            """.trimIndent(),
            systemPrompt = { _, _ ->
                buildString {
                    // Auto-load skills with `auto_load: true` in their SKILL.md frontmatter:
                    // their body (auto_load_path file if set, else SKILL.md) is inlined into
                    // the system prompt every turn, no `use_skill` call needed. Use for the
                    // "core persona" skills (agent-core/SOUL.md). Models that previously
                    // never bothered to discover the SOUL via use_skill now see it on turn 1.
                    val autoLoaded = available.filter { it.autoLoad }
                    autoLoaded.forEach { skill ->
                        val path = skill.autoLoadPath
                        // Both branches go through SkillManager's mtime-aware cache so
                        // the per-turn auto-load reads are O(stat) on cache hit rather
                        // than O(file I/O) — N auto-load skills × every turn used to
                        // re-read SOUL/HEARTBEAT/etc from disk every time.
                        val body = runCatching {
                            if (path.isNullOrBlank()) {
                                readBody(skill.name)
                            } else {
                                skillManager?.readSkillFileCached(skill.name, path)
                                    ?: metaDir(skill.name)?.let { dir ->
                                        SkillPaths.resolveLocalizedSkillFile(dir, path, SkillLocale.currentLocaleTag())
                                            ?.takeIf { it.isFile }
                                            ?.let {
                                                me.rerere.rikkahub.data.files.readBoundedSkillText(
                                                    it,
                                                    SkillManager.MAX_SKILL_FILE_BYTES,
                                                )
                                            }
                                    }
                            }
                        }.getOrNull()
                        if (!body.isNullOrBlank()) {
                            appendLine(body.trim())
                            appendLine()
                        }
                    }

                    // Lazy skills — listed for discovery; loaded on demand via `use_skill`.
                    val lazy = available.filterNot { it.autoLoad }
                    if (lazy.isNotEmpty()) {
                        appendLine("**Skills**")
                        appendLine("You have access to the following skills. Use the `use_skill` tool to load a skill's instructions when the user's request matches.")
                        appendLine("<available_skills>")
                        lazy.forEach { skill ->
                            appendLine("  <skill>")
                            appendLine("    <name>${escapeSkillPromptMetadata(skill.name, MAX_PROMPT_SKILL_NAME_CHARS)}</name>")
                            appendLine("    <description>${escapeSkillPromptMetadata(skill.description, MAX_PROMPT_SKILL_DESCRIPTION_CHARS)}</description>")
                            appendLine("  </skill>")
                        }
                        append("</available_skills>")
                        appendLine()
                    }
                }
            },
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        put("name", buildJsonObject {
                            put("type", "string")
                            put("description", "The name of the skill to use")
                        })
                        put("path", buildJsonObject {
                            put("type", "string")
                            put(
                                "description",
                                "Optional relative path to a file inside the skill directory. Omit to read the default SKILL.md instructions. Only use paths extracted from Markdown links in the SKILL.md content. Do NOT guess or infer paths."
                            )
                        })
                    },
                    required = listOf("name")
                )
            },
            execute = {
                // Return structured error envelopes instead of throwing. AICore /
                // small models hit `use_skill` with `{}` (no name) regularly; before
                // this fix the LLM saw a 20-frame Java stack trace and gave up. The
                // recovery hint + available_skills list lets the model self-correct
                // on its next call.
                fun err(code: String, detail: String): List<UIMessagePart> = listOf(
                    UIMessagePart.Text(
                        me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
                            error = code,
                            message = detail,
                            hint = "Re-call use_skill with one of the listed skill names in `name`.",
                            extra = mapOf(
                                "available_skills" to kotlinx.serialization.json.buildJsonArray {
                                    enabledSkills.forEach {
                                        add(kotlinx.serialization.json.JsonPrimitive(it))
                                    }
                                },
                            ),
                        ).toString()
                    )
                )
                // Refuse oversized skill files before reading them whole. SkillManager
                // enforces the same cap on its cached reads (readCached); this is the
                // model-facing envelope so the LLM gets a clean error instead of a
                // failed/empty read.
                fun tooLargeErr(file: java.io.File): List<UIMessagePart> = listOf(
                    UIMessagePart.Text(
                        ToolErrors.envelopeFor(
                            error = "skill_file_too_large",
                            message = "Skill file exceeds the size limit.",
                            extra = mapOf(
                                "max_bytes" to JsonPrimitive(SkillManager.MAX_SKILL_FILE_BYTES),
                                "size_bytes" to JsonPrimitive(file.length()),
                            ),
                        ).toString()
                    )
                )
                val name = (it.jsonObjectOrNull?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
                    ?: return@Tool err(
                        "missing_required_arg",
                        "use_skill requires a 'name' argument identifying which skill to load.",
                    )
                if (name !in enabledSkills) {
                    return@Tool err(
                        "skill_not_enabled",
                        "Skill '$name' is not in the enabled-skills set for this assistant.",
                    )
                }
                val path = (it.jsonObjectOrNull?.get("path") as? JsonPrimitive)?.contentOrNull
                if (path.isNullOrBlank()) {
                    val skillDir = skillManager?.getSkillDir(name) ?: metaDir(name)
                    val skillMd = skillDir?.let {
                        SkillPaths.resolveLocalizedSkillFile(it, "SKILL.md", SkillLocale.currentLocaleTag())
                    }
                    if (skillMd != null && skillMd.length() > SkillManager.MAX_SKILL_FILE_BYTES) {
                        return@Tool tooLargeErr(skillMd)
                    }
                    val content = readBody(name)
                        ?: return@Tool err(
                            "skill_body_not_found",
                            "Skill '$name' is enabled but its SKILL.md body could not be read on disk.",
                        )
                    // Tool-surface reminder: name the tools this skill declares or
                    // references so a missing one is surfaced to the user instead of
                    // failing silently mid-task. The model can compare against the
                    // tools actually offered this turn.
                    val declaredTools = skillManager?.let {
                        me.rerere.rikkahub.skills.SkillSourceStore(it).declaredTools(name)
                    }.orEmpty()
                    val reminder = if (declaredTools.isEmpty()) {
                        ""
                    } else {
                        "\n\n[skill tools] This skill references: " +
                            declaredTools.joinToString(", ") +
                            ". If any of these is not among your available tools, tell the user " +
                            "to enable it in the assistant tool settings instead of silently skipping that step."
                    }
                    return@Tool listOf(UIMessagePart.Text(content + reminder))
                }
                var target = skillManager?.resolveSkillFile(name, path) ?: metaDir(name)?.resolve(path)?.takeIf {
                    // 带分隔符的包含判定：缺了它，`../<skill>evil/…` 的兄弟目录可绕过。
                    it.canonicalPath == metaDir(name)!!.canonicalPath ||
                        it.canonicalPath.startsWith(metaDir(name)!!.canonicalPath + File.separator)
                }
                if (target == null || !target.exists()) {
                    // Locale fallback: markdown links inside the (localized) body point at
                    // base names like `SOUL.md`; prefer `SOUL.<locale>.md` when the skill
                    // ships that translation. Containment-checked by SkillPaths.
                    val dir = skillManager?.getSkillDir(name) ?: metaDir(name)
                    val localized = dir?.let { d ->
                        SkillPaths.resolveLocalizedSkillFile(d, path, SkillLocale.currentLocaleTag())
                            ?.takeIf { it.exists() && it.canonicalPath.startsWith(d.canonicalPath) }
                    }
                    if (localized != null) target = localized
                }
                if (target == null) {
                    return@Tool err(
                        "path_outside_skill",
                        "Path '$path' resolves outside the '$name' skill directory.",
                    )
                }
                if (!target.exists()) {
                    return@Tool err(
                        "skill_file_not_found",
                        "File '$path' does not exist in skill '$name'. Use only paths from Markdown links inside SKILL.md.",
                    )
                }
                if (target.length() > SkillManager.MAX_SKILL_FILE_BYTES) {
                    return@Tool tooLargeErr(target)
                }
                val text = me.rerere.rikkahub.data.files.readBoundedSkillText(
                    target,
                    SkillManager.MAX_SKILL_FILE_BYTES,
                ) ?: return@Tool tooLargeErr(target)
                listOf(UIMessagePart.Text(text))
            }
        )
    )
}
