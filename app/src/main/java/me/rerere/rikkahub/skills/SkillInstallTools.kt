package me.rerere.rikkahub.skills

import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.resolveAssistantFor
import me.rerere.rikkahub.data.files.SkillManager
import me.rerere.rikkahub.data.log.AppLog

private const val TAG = "SkillInstallTools"

/**
 * Phase 16 audit fix — outcome of the auto-enable step that rides along with a successful
 * `skill_install_from_*` call. Decoupled from the DataStore write so it can be unit-tested
 * against a plain in-memory `Set<String>` without an Android Context.
 *
 * @property autoEnabled true only when the skill was ALREADY enabled for the calling
 * assistant before the install. Installs never enable a skill themselves — the user's
 * toggle in Settings (or a per-call-approved skill_set_enabled call) is what puts a name into enabledSkills.
 * @property updatedEnabledSkills always null: installs never modify enabledSkills.
 */
data class AutoEnableOutcome(
    val autoEnabled: Boolean,
    val detail: String,
    val updatedEnabledSkills: Set<String>?,
)

/**
 * Decide the enable state after an install. Skills are never auto-enabled: what the user
 * toggles in Settings is authoritative, so an install only writes files to disk and reports
 * whether the skill happens to be enabled already.
 *
 *  - Already enabled → no-op, stays enabled (idempotent re-install).
 *  - Not enabled (brand-new, or previously disabled) → left disabled, and the response
 *    tells the user exactly where to turn it on.
 */
fun decideAutoEnable(
    enabledSkills: Set<String>,
    skillName: String,
    existedBefore: Boolean,
): AutoEnableOutcome = when {
    skillName in enabledSkills -> AutoEnableOutcome(
        autoEnabled = true,
        detail = "Skill is already enabled for the active assistant and ready to use.",
        updatedEnabledSkills = null,
    )

    existedBefore -> AutoEnableOutcome(
        autoEnabled = false,
        detail = "Skill content was updated. It is NOT auto-enabled — turn it on in " +
            "Settings > Assistants > Skills, or approve a skill_set_enabled call, before calling use_skill.",
        updatedEnabledSkills = null,
    )

    else -> AutoEnableOutcome(
        autoEnabled = false,
        detail = "Skill installed to disk but NOT auto-enabled — turn it on in " +
            "Settings > Assistants > Skills, or approve a skill_set_enabled call, before calling use_skill.",
        updatedEnabledSkills = null,
    )
}

/**
 * Report the enable state for a freshly-installed [skillName]: resolve the calling assistant
 * and decide via [decideAutoEnable]. Never writes enabledSkills — installing a skill does not
 * enable it. Returns the outcome so the install tool can surface it in the response envelope.
 *
 * The guarded write block is kept for safety: [decideAutoEnable] always returns a null
 * [AutoEnableOutcome.updatedEnabledSkills], so no persistence happens. A DataStore failure
 * (or any unexpected error) is still reported as `autoEnabled = false` with a recovery hint —
 * the install itself already succeeded, so we never fail the whole tool call over this step.
 */
private suspend fun applyAutoEnable(
    settingsStore: SettingsStore,
    skillName: String,
    existedBeforeInstall: Boolean,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): AutoEnableOutcome {
    return try {
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.resolveAssistantFor(invocationContext.callerAssistantUuid)
        val outcome = decideAutoEnable(assistant.enabledSkills, skillName, existedBeforeInstall)
        val newSet = outcome.updatedEnabledSkills
        if (newSet != null) {
            settingsStore.update { current ->
                current.copy(
                    assistants = current.assistants.map { a ->
                        if (a.id == assistant.id) a.copy(enabledSkills = newSet) else a
                    }
                )
            }
        }
        outcome
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (t: Throwable) {
        AppLog.w(TAG, "applyAutoEnable: failed to auto-enable '$skillName'", t)
        AutoEnableOutcome(
            autoEnabled = false,
            detail = "Skill installed but could not be auto-enabled. Toggle it on in " +
                "Settings > Assistants > Skills, or approve a skill_set_enabled call, before calling use_skill.",
            updatedEnabledSkills = null,
        )
    }
}

/**
 * Snapshot of every skill name on disk. Captured *before* the import writes, so the install
 * tool can tell a brand-new skill apart from a re-install of an existing (possibly disabled)
 * one — the importer itself doesn't surface that distinction.
 */
private fun existingSkillNames(skillManager: SkillManager): Set<String> =
    runCatching { skillManager.listSkills().map { it.name }.toSet() }.getOrDefault(emptySet())

/**
 * Phase 16 — `skill_install_from_url` LLM tool.
 *
 * Always requires per-call approval (NO_ALWAYS_ALLOW). Skills installed this way can ride
 * along with the assistant's full tool surface — the user must consent every single time
 * because the source URL is whatever the LLM said it was.
 *
 * Skills are NEVER auto-enabled for the calling assistant: the user's toggle in Settings is
 * what puts a name into enabledSkills (besides a per-call-approved skill_set_enabled call). The response reports whether the skill
 * happens to be enabled already — see `auto_enabled` / `auto_enabled_detail`.
 */
fun skillInstallFromUrlTool(
    importer: SkillUrlImporter,
    settingsStore: SettingsStore,
    skillManager: SkillManager,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "skill_install_from_url",
    description = """
        Download and install a skill from a URL. Accepts native (Yao markdown +
        frontmatter), openclaw markdown, or Hermes JSON formats. Tool names are best-effort
        transcoded to Yao equivalents. The user reviews and approves the URL + final
        skill name before save. Skills are NEVER auto-enabled — the user's toggle in
        installing never enables a skill (enabling takes the Settings toggle or a per-call-approved skill_set_enabled call); if it is not already enabled,
        `auto_enabled` is false and `auto_enabled_detail` tells where to turn it on.
        Returns
        { ok, name, format, source_url, auto_enabled, auto_enabled_detail } on success.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "http(s) URL of the skill markdown or JSON. Loopback / private IPs are rejected.")
                })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional override for the skill's saved name (1..40 chars, [a-z0-9-_]). Defaults to whatever the source declares.")
                })
                put("allow_overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Set true only when the user has explicitly confirmed replacing the already-installed skill of the same name. The previous copy is snapshotted for rollback. Without it, an existing name is an error.")
                })
                put("allow_private_host", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Set true only when the user has explicitly confirmed this exact host is their own private/LAN skill source. Redirects to other private hosts stay blocked.")
                })
            },
            required = listOf("url"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val url = json.jsonObjectOrNull?.optString("url")
            ?: return@Tool err("missing_url", "url is required")
        val override = json.jsonObjectOrNull?.optString("name")?.takeIf { it.isNotBlank() }
        val allowOverwrite = json.jsonObjectOrNull
            ?.get("allow_overwrite")?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
            } ?: false
        val allowPrivateHost = json.jsonObjectOrNull
            ?.get("allow_private_host")?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
            } ?: false
        val namesBeforeInstall = existingSkillNames(skillManager)
        when (
            val r = importer.importFromUrl(
                url,
                override,
                allowOverwrite = allowOverwrite,
                allowPrivateHost = allowPrivateHost,
            )
        ) {
            is SkillUrlImporter.Result.Err -> err(r.code, r.detail)
            is SkillUrlImporter.Result.Ok -> {
                val existedBefore = r.metadata.name in namesBeforeInstall
                val outcome = applyAutoEnable(settingsStore, r.metadata.name, existedBefore, invocationContext)
                val payload = buildJsonObject {
                    put("ok", true)
                    put("name", r.metadata.name)
                    put("description", r.metadata.description)
                    put("format", r.format.name.lowercase())
                    put("source_url", url)
                    put("overwrote_existing", existedBefore)
                    r.warning?.let { put("warning", it) }
                    put("auto_enabled", outcome.autoEnabled)
                    put("auto_enabled_detail", outcome.detail)
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        }
    },
)

/**
 * Phase 16 — `skill_install_from_text`. Companion to `skill_install_from_url` for sources
 * the URL importer can't reach: authenticated servers, private intranets, SSH-only hosts,
 * MCP-relayed skill servers, or content the user just pasted into chat.
 *
 * Compose with any read-capable tool to bridge the gap, e.g.:
 *  - `ssh_exec_saved(host_label="myserver", command="cat ~/skills/morning.md")` → pipe stdout
 *  - `termux_run_command(command="curl -H 'Authorization: Bearer …' https://my.server/skill.md")`
 *  - any MCP tool returning a skill body
 *
 * Same approval gate as `skill_install_from_url` — every install is reviewed individually
 * (NO_ALWAYS_ALLOW). Same format detect + tool-name transcode + persistence as the URL path,
 * and the same no-auto-enable behavior: installing a skill never turns it on.
 */
fun skillInstallFromTextTool(
    importer: SkillUrlImporter,
    settingsStore: SettingsStore,
    skillManager: SkillManager,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "skill_install_from_text",
    description = """
        Install a skill from raw text content (markdown or JSON) the LLM already has —
        useful when the source is behind auth and was fetched via ssh_exec / termux_run_command /
        an MCP tool. Accepts the same three formats as skill_install_from_url (native /
        openclaw / Hermes). The user reviews + approves the source label + skill name.
        Skills are NEVER auto-enabled — installing never enables a skill (enabling takes the user's toggle in Settings or a per-call-approved skill_set_enabled call); if it is not already enabled, `auto_enabled` is false and
        `auto_enabled_detail` tells where to turn it on. Returns
        { ok, name, format, source_label, auto_enabled, auto_enabled_detail } on success.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("content", buildJsonObject {
                    put("type", "string")
                    put("description", "Full skill body — markdown with frontmatter (native / openclaw) or JSON (Hermes). Capped at 256KB.")
                })
                put("source_label", buildJsonObject {
                    put("type", "string")
                    put("description", "Where this came from: URL, ssh host label, MCP tool, 'clipboard', etc. Persisted in the skill's frontmatter for audit.")
                })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional override for the skill's saved name (1..40 chars, [a-z0-9-_]). Defaults to whatever the source declares.")
                })
                put("allow_overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Set true only when the user has explicitly confirmed replacing the already-installed skill of the same name. The previous copy is snapshotted for rollback. Without it, an existing name is an error.")
                })
            },
            required = listOf("content"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val content = json.jsonObjectOrNull?.optString("content")
            ?: return@Tool err("missing_content", "content is required")
        val sourceLabel = json.jsonObjectOrNull?.optString("source_label")
        val override = json.jsonObjectOrNull?.optString("name")?.takeIf { it.isNotBlank() }
        val allowOverwrite = json.jsonObjectOrNull
            ?.get("allow_overwrite")?.let {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
            } ?: false
        val namesBeforeInstall = existingSkillNames(skillManager)
        when (
            val r = importer.importFromText(
                content,
                sourceLabel,
                override,
                allowOverwrite = allowOverwrite,
            )
        ) {
            is SkillUrlImporter.Result.Err -> err(r.code, r.detail)
            is SkillUrlImporter.Result.Ok -> {
                val existedBefore = r.metadata.name in namesBeforeInstall
                // Text installs are assistant-authored unless the label is a remote
                // address (already recorded by the importer). Record which assistant
                // created it, by name and id, so the origin survives renames.
                val label = sourceLabel.orEmpty()
                if (!label.startsWith("http://") && !label.startsWith("https://")) {
                    val assistant = runCatching {
                        settingsStore.settingsFlow.first()
                            .resolveAssistantFor(invocationContext.callerAssistantUuid)
                    }.getOrNull()
                    val recorded = SkillSourceStore(skillManager).recordInstall(
                        r.metadata.name,
                        SkillOriginMeta(
                            type = SkillOriginType.ASSISTANT_CREATED,
                            fileName = label.takeIf { it.isNotBlank() },
                            assistantId = assistant?.id?.toString(),
                            assistantName = assistant?.name,
                            lastEditor = assistant?.name ?: "assistant",
                        ),
                    )
                    if (!recorded) {
                        return@Tool err(
                            "origin_record_failed",
                            "Skill '${r.metadata.name}' was installed but its origin " +
                                "record could not be saved.",
                        )
                    }
                }
                val outcome = applyAutoEnable(settingsStore, r.metadata.name, existedBefore, invocationContext)
                val payload = buildJsonObject {
                    put("ok", true)
                    put("name", r.metadata.name)
                    put("description", r.metadata.description)
                    put("format", r.format.name.lowercase())
                    put("source_label", JsonPrimitive(sourceLabel ?: "imported"))
                    put("overwrote_existing", existedBefore)
                    r.warning?.let { put("warning", it) }
                    put("auto_enabled", outcome.autoEnabled)
                    put("auto_enabled_detail", outcome.detail)
                }
                listOf(UIMessagePart.Text(payload.toString()))
            }
        }
    },
)

private fun err(code: String, detail: String): List<UIMessagePart> =
    listOf(
        UIMessagePart.Text(
            me.rerere.rikkahub.data.ai.tools.ToolErrors.envelopeFor(
                error = code,
                message = detail,
            ).toString()
        )
    )

/**
 * `skill_bind_source` — attach a remote source address to an installed skill of
 * unknown or local origin so it can be checked for updates.
 *
 * The assistant may propose a candidate address from the skill content, but binding
 * always requires per-call user approval (the approval card shows the skill name and
 * the candidate address): a guessed repository must never silently become the update
 * source that later overwrites the skill.
 */
fun skillBindSourceTool(
    skillManager: SkillManager,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "skill_bind_source",
    description = """
        Bind a remote source URL (skill markdown URL or github.com repository/tree URL)
        to an already-installed skill so the user can check it for updates. Use this
        when a skill has unknown origin and you found its likely source. The user must
        approve the exact skill name and candidate address on every call — never bind
        a guessed source without that approval. Binding does not download or overwrite
        anything; the first update still goes through diff preview and confirmation.
        Returns { ok, name, source_url, origin_type } on success.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Installed skill name to bind the source to.")
                })
                put("source_url", buildJsonObject {
                    put("type", "string")
                    put("description", "Candidate http(s) source address: raw SKILL.md URL or github.com owner/repo[/tree/branch/path] URL.")
                })
            },
            required = listOf("name", "source_url"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val name = json.jsonObjectOrNull?.optString("name")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_name", "name is required")
        val url = json.jsonObjectOrNull?.optString("source_url")?.takeIf { it.isNotBlank() }
            ?: return@Tool err("missing_source_url", "source_url is required")
        val store = SkillSourceStore(skillManager)
        val installed = skillManager.listSkills().any { it.name.equals(name, ignoreCase = true) }
        if (!installed) {
            return@Tool err("skill_not_found", "Skill '$name' is not installed.")
        }
        if (store.readMeta(name).type == SkillOriginType.BUILTIN) {
            return@Tool err("builtin_skill", "Built-in skills update with the app and take no remote source.")
        }
        val editor = invocationContext.callerAssistantUuid?.toString() ?: "assistant"
        if (!store.bindRemoteSource(name, url, editor)) {
            return@Tool err("bind_failed", "Could not bind source '$url' to skill '$name'.")
        }
        val payload = buildJsonObject {
            put("ok", true)
            put("name", name)
            put("source_url", url)
            put("origin_type", store.readMeta(name).type.name.lowercase())
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)

/**
 * Outcome of a `skill_set_enabled` decision, decoupled from the DataStore
 * write so it can be unit-tested against plain sets.
 *
 * @property canonicalName installed skill name as stored on disk (the
 *   caller's spelling may differ in case), null when not installed.
 * @property changed true when the enabled set actually flips; a call that
 *   asks for the state already in effect is a successful no-op.
 * @property updatedEnabledSkills the new set to persist, null on no-op or
 *   when the skill is not installed.
 */
data class SkillSetEnabledOutcome(
    val canonicalName: String?,
    val changed: Boolean,
    val updatedEnabledSkills: Set<String>?,
)

/** Decide a skill enable/disable against the installed names and current set. */
fun decideSkillSetEnabled(
    enabledSkills: Set<String>,
    installedNames: Collection<String>,
    name: String,
    enabled: Boolean,
): SkillSetEnabledOutcome {
    val canonical = installedNames.firstOrNull { it.equals(name, ignoreCase = true) }
        ?: return SkillSetEnabledOutcome(null, changed = false, updatedEnabledSkills = null)
    val currentlyEnabled = canonical in enabledSkills
    if (currentlyEnabled == enabled) {
        return SkillSetEnabledOutcome(canonical, changed = false, updatedEnabledSkills = null)
    }
    val updated = if (enabled) enabledSkills + canonical else enabledSkills - canonical
    return SkillSetEnabledOutcome(canonical, changed = true, updatedEnabledSkills = updated)
}

/**
 * `skill_set_enabled` — enable or disable an installed skill for the
 * calling assistant.
 *
 * Enabling a skill puts its instructions (and anything they tell the
 * assistant to do) on the assistant's surface, so every call needs
 * per-call approval with no standing grant (NO_ALWAYS_ALLOW, same as the
 * install tools): the user sees the exact skill name and direction on
 * the approval card each time. Installing still never auto-enables;
 * this tool is the explicit, approved counterpart to the Settings
 * toggle, scoped to the calling assistant only.
 */
fun skillSetEnabledTool(
    settingsStore: SettingsStore,
    skillManager: SkillManager,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
): Tool = Tool(
    name = "skill_set_enabled",
    description = """
        Enable or disable an already-installed skill for this assistant.
        Example: skill_set_enabled(name="morning-brief", enabled=true) turns the
        installed morning-brief skill on so use_skill can load it;
        enabled=false turns it off again. Only the calling assistant's skill
        list changes. Every call needs per-call user approval (no Always
        Allow): enabling a skill adds its instructions to this assistant's
        surface. A skill that is not installed is an error (install it first
        with skill_install_from_url / skill_install_from_text, or find names
        with skill_search). Asking for the state already in effect succeeds
        with changed=false. Returns { ok, name, enabled, changed }.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Installed skill name, as listed by skill_search (case-insensitive).")
                })
                put("enabled", buildJsonObject {
                    put("type", "boolean")
                    put("description", "true to enable the skill for this assistant, false to disable it.")
                })
            },
            required = listOf("name", "enabled"),
        )
    },
    needsApproval = { true },
    execute = { json ->
        val params = json.jsonObjectOrNull
        val name = params?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@Tool err("missing_name", "name is required")
        val enabled = params.optBoolean("enabled")
            ?: return@Tool err("missing_enabled", "enabled is required (true to enable, false to disable)")
        try {
            val installedNames = skillManager.listSkills().map { it.name }
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.resolveAssistantFor(invocationContext.callerAssistantUuid)
            val outcome = decideSkillSetEnabled(assistant.enabledSkills, installedNames, name, enabled)
            val canonical = outcome.canonicalName
                ?: return@Tool err(
                    "skill_not_found",
                    "Skill '$name' is not installed. Installed: " +
                        installedNames.take(20).joinToString(", ").ifEmpty { "(none)" } +
                        ". Use skill_search to find skills, or install one first.",
                )
            val updated = outcome.updatedEnabledSkills
            if (updated != null) {
                settingsStore.update { current ->
                    current.copy(
                        assistants = current.assistants.map { a ->
                            if (a.id == assistant.id) {
                                // Re-derive from the live set so a concurrent
                                // toggle is not clobbered by the snapshot.
                                val live = if (enabled) a.enabledSkills + canonical
                                else a.enabledSkills - canonical
                                a.copy(enabledSkills = live)
                            } else {
                                a
                            }
                        }
                    )
                }
            }
            val payload = buildJsonObject {
                put("ok", true)
                put("name", canonical)
                put("enabled", enabled)
                put("changed", outcome.changed)
            }
            listOf(UIMessagePart.Text(payload.toString()))
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLog.w(TAG, "skill_set_enabled failed for '$name'", t)
            err("tool_failed", "Could not ${if (enabled) "enable" else "disable"} skill '$name': ${t.message ?: t::class.simpleName}")
        }
    },
)
