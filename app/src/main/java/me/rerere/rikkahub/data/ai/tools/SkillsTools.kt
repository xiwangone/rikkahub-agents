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
import me.rerere.rikkahub.data.files.currentSkillLocaleTag
import me.rerere.rikkahub.data.files.SkillMetadata
import me.rerere.rikkahub.data.files.SkillPaths

private const val MAX_ENVELOPE_SKILL_NAMES = 100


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
    /** Character budget for the lazy-skill catalog; 0 means unlimited. */
    skillCatalogBudgetChars: Int = DEFAULT_SKILL_CATALOG_BUDGET_CHARS,
): List<Tool> {
    val available = allSkills.filter { it.name in enabledSkills }
    // Discovery tools are offered whenever any skill is installed, even with
    // none enabled: skill_search is how the model finds skills that are
    // disabled or truncated out of the catalog. use_skill below still
    // refuses disabled skills, so discovery does not bypass enablement.
    if (allSkills.isEmpty()) return emptyList()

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

    return buildList {
        add(skillSearchTool(enabledSkills = enabledSkills, allSkills = allSkills))
        // Phase 16 audit fix — read-only accessor so the LLM can show a skill's content
        // without re-installing it. Sits under the same skills surface as use_skill.
        add(skillGetContentTool(
            enabledSkills = enabledSkills,
            allSkills = allSkills,
            contentReader = { name ->
                skillManager?.getContentResult(name) ?: fallbackContentResult(name)
            },
        ))
        if (available.isEmpty()) return@buildList
        add(
            useSkillTool(
                enabledSkills = enabledSkills,
                available = available,
                skillCatalogBudgetChars = skillCatalogBudgetChars,
                skillManager = skillManager,
                readBody = ::readBody,
                metaDir = ::metaDir,
            )
        )
    }
}

private fun useSkillTool(
    enabledSkills: Set<String>,
    available: List<SkillMetadata>,
    skillCatalogBudgetChars: Int,
    skillManager: SkillManager?,
    readBody: (String) -> String?,
    metaDir: (String) -> File?,
): Tool {
    return Tool(
        name = "use_skill",
        description = """
            Load and apply a skill to get specialized instructions or capabilities.
            Call this tool when the user's request matches one of the available skills.
            The loaded content stays in this conversation's context; do not re-call for
            a skill already loaded in this conversation.
        """.trimIndent(),
        systemPrompt = { _, _ ->
            buildUseSkillSystemPrompt(
                available, skillCatalogBudgetChars, skillManager, readBody, metaDir,
            )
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
        execute = { args ->
            executeUseSkill(args, enabledSkills, skillManager, readBody, metaDir)
        },
    )
}

private fun buildUseSkillSystemPrompt(
    available: List<SkillMetadata>,
    skillCatalogBudgetChars: Int,
    skillManager: SkillManager?,
    readBody: (String) -> String?,
    metaDir: (String) -> File?,
): String =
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
                // Budgeted, order-preserving tail truncation; omitted
                // skills stay discoverable through skill_search.
                append(buildSkillCatalogEntries(lazy, skillCatalogBudgetChars))
                append("</available_skills>")
                appendLine()
            }
        }

private fun executeUseSkill(
    args: kotlinx.serialization.json.JsonElement,
    enabledSkills: Set<String>,
    skillManager: SkillManager?,
    readBody: (String) -> String?,
    metaDir: (String) -> File?,
): List<UIMessagePart> {
    val name = (args.jsonObjectOrNull?.get("name") as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() }
        ?: return useSkillError(enabledSkills, 
            "missing_required_arg",
            "use_skill requires a 'name' argument identifying which skill to load.",
        )
    if (name !in enabledSkills) {
        return useSkillError(enabledSkills, 
            "skill_not_enabled",
            "Skill '$name' is not in the enabled-skills set for this assistant.",
        )
    }
    val path = (args.jsonObjectOrNull?.get("path") as? JsonPrimitive)?.contentOrNull
    if (path.isNullOrBlank()) {
        val skillDir = skillManager?.getSkillDir(name) ?: metaDir(name)
        val skillMd = skillDir?.let {
            SkillPaths.resolveLocalizedSkillFile(it, "SKILL.md", SkillLocale.currentLocaleTag())
        }
        if (skillMd != null && skillMd.length() > SkillManager.MAX_SKILL_FILE_BYTES) {
            return useSkillTooLargeError(skillMd)
        }
        val content = readBody(name)
            ?: return useSkillError(enabledSkills, 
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
        return listOf(UIMessagePart.Text(content + reminder))
    }
    return readUseSkillPathFile(name, path, enabledSkills, skillManager, metaDir)
}

// Return structured error envelopes instead of throwing. AICore /
// small models hit `use_skill` with `{}` (no name) regularly; before
// this fix the LLM saw a 20-frame Java stack trace and gave up. The
// recovery hint + available_skills list lets the model self-correct
// on its next call.
private fun useSkillError(enabledSkills: Set<String>, code: String, detail: String): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
            error = code,
            message = detail,
            hint = "Re-call use_skill with one of the listed skill names in `name`.",
            extra = mapOf(
                // Cap the name list: with thousands of enabled
                // skills the error envelope itself would flood
                // the context it is trying to help recover.
                "available_skills" to kotlinx.serialization.json.buildJsonArray {
                    enabledSkills.take(MAX_ENVELOPE_SKILL_NAMES).forEach {
                        add(kotlinx.serialization.json.JsonPrimitive(it))
                    }
                },
                "available_skills_total" to JsonPrimitive(enabledSkills.size),
            ),
        ).toString()
    )
)
// Refuse oversized skill files before reading them whole. SkillManager
// enforces the same cap on its cached reads (readCached); this is the
// model-facing envelope so the LLM gets a clean error instead of a
// failed/empty read.
private fun useSkillTooLargeError(file: java.io.File): List<UIMessagePart> = listOf(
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

private fun readUseSkillPathFile(
    name: String,
    path: String,
    enabledSkills: Set<String>,
    skillManager: SkillManager?,
    metaDir: (String) -> File?,
): List<UIMessagePart> {
    val fallbackDir = metaDir(name)
    var target = skillManager?.resolveSkillFile(name, path) ?: fallbackDir?.resolve(path)?.takeIf {
        // Containment with a separator boundary: without it a sibling
        // directory sharing the name prefix would pass the check.
        it.canonicalPath == fallbackDir.canonicalPath ||
            it.canonicalPath.startsWith(fallbackDir.canonicalPath + File.separator)
    }
    if (target == null || !target.exists()) {
        // Locale fallback: markdown links inside the (localized) body point at
        // base names like `SOUL.md`; prefer `SOUL.<locale>.md` when the skill
        // ships that translation. Containment-checked by SkillPaths.
        val dir = skillManager?.getSkillDir(name) ?: metaDir(name)
        val localized = dir?.let { d ->
            SkillPaths.resolveLocalizedSkillFile(
                d,
                path,
                skillManager?.currentSkillLocaleTag() ?: SkillLocale.currentLocaleTag(),
            )
                ?.takeIf { it.exists() && it.canonicalPath.startsWith(d.canonicalPath) }
        }
        if (localized != null) target = localized
    }
    if (target == null) {
        return useSkillError(enabledSkills, 
            "path_outside_skill",
            "Path '$path' resolves outside the '$name' skill directory.",
        )
    }
    if (!target.exists()) {
        return useSkillError(enabledSkills, 
            "skill_file_not_found",
            "File '$path' does not exist in skill '$name'. Use only paths from Markdown links inside SKILL.md.",
        )
    }
    if (target.length() > SkillManager.MAX_SKILL_FILE_BYTES) {
        return useSkillTooLargeError(target)
    }
    val text = me.rerere.rikkahub.data.files.readBoundedSkillText(
        target,
        SkillManager.MAX_SKILL_FILE_BYTES,
    ) ?: return useSkillTooLargeError(target)
    return listOf(UIMessagePart.Text(text))
}
