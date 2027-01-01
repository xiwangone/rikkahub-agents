package me.rerere.rikkahub.data.vault

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.common.http.optBoolean
import me.rerere.common.http.optString

/** 审批档位：使用免逐次确认（会话标识兜底）、变更会话级确认、外部逐次确认。 */
internal enum class VaultApprovalTier { USE, MUTATE, EXTERNAL }

internal fun vaultApprovalTier(action: String, external: Boolean): VaultApprovalTier = when {
    external -> VaultApprovalTier.EXTERNAL
    action in setOf("update", "delete", "trash", "restore", "export", "organize_apply", "bulk_update", "merge", "normalize", "import", "posture_apply_preset", "posture_define_custom", "posture_import") ->
        VaultApprovalTier.MUTATE
    else -> VaultApprovalTier.USE
}

internal data class VaultOrganizeEntry(
    val name: String,
    val type: String,
    val grp: String,
    val meta: Map<String, String>,
    val valueLength: Int,
    val lastUsedMs: Long?,
)

internal data class VaultOrganizeFinding(val name: String, val kind: String, val detail: String)

/** 按名称关键词建议分组；认不出返回 null，不乱猜。 */
internal fun suggestVaultGroup(name: String): String? {
    val n = name.uppercase()
    return when {
        listOf("GITHUB", "GITLAB", "GITEE", "_GIT_").any { it in n } -> "Git"
        listOf("OPENAI", "DEEPSEEK", "ANTHROPIC", "GEMINI", "QWEN", "_AI_", "LLM").any { it in n } -> "AI"
        listOf("VOLC", "ALIYUN", "TENCENT", "HUAWEI", "AWS", "ECS", "CLOUD").any { it in n } -> "ECS"
        "MCP" in n -> "MCP"
        // ⚠ 别把 MAIL 当通知关键词：AGENTLY_MAIL_* 是邮箱凭据备份（Other），不是通知渠道。
        listOf("TELEGRAM", "FEISHU", "LARK", "WEBHOOK", "NOTIFY", "SERVERCHAN", "SCKEY", "BARK", "PUSH", "SEND")
            .any { it in n } -> "Notification"
        listOf("SSH", "_HOST", "_SERVER").any { it in n } -> "SSH"
        else -> null
    }
}

/** 一键整理扫描：只看元数据与指纹，不读值。 */
internal fun planVaultOrganize(
    entries: List<VaultOrganizeEntry>,
    nowMs: Long,
    staleDays: Long = 180,
): List<VaultOrganizeFinding> {
    val findings = mutableListOf<VaultOrganizeFinding>()
    val byFp = entries.filter { !it.meta["value_fp"].isNullOrBlank() && it.valueLength > 0 }
        .groupBy { it.meta.getValue("value_fp") }
    byFp.values.filter { it.size > 1 }.forEach { group ->
        group.forEach { findings += VaultOrganizeFinding(it.name, "duplicate_value", "same fingerprint as ${group.filter { g -> g.name != it.name }.joinToString(",") { g -> g.name }}") }
    }
    entries.forEach { e ->
        if (e.meta.containsKey("trashed_at")) {
            findings += VaultOrganizeFinding(e.name, "in_trash", "trashed_at=${e.meta["trashed_at"]}")
            return@forEach
        }
        if (e.valueLength == 0) findings += VaultOrganizeFinding(e.name, "placeholder", "value not filled")
        if (e.type.isBlank() || e.type == CredentialType.CUSTOM) {
            findings += VaultOrganizeFinding(e.name, "unclassified_type", "type=${e.type.ifBlank { "empty" }}")
        }
        val suggested = suggestVaultGroup(e.name)
        if (suggested != null && suggested != e.grp) {
            findings += VaultOrganizeFinding(e.name, "group_suggestion", "current=${e.grp} suggested=$suggested")
        }
        if (e.type in setOf(CredentialType.API_KEY, CredentialType.CLOUD_AK, "oauth2-client-credentials") &&
            e.meta["endpoint"].isNullOrBlank() && e.meta["api_base_url"].isNullOrBlank()
        ) {
            findings += VaultOrganizeFinding(e.name, "meta_missing_endpoint", "no endpoint/api_base_url in meta")
        }
        presetUpdateAvailable(e.meta)?.let { preset ->
            findings += VaultOrganizeFinding(
                e.name, "preset_update_available",
                "preset=${preset.id} recorded=v${e.meta["preset_version"] ?: "0"} current=v${preset.version}",
            )
        }
        findings += expiryAndStaleFindings(e, nowMs, staleDays)
    }
    return findings.sortedWith(compareBy({ it.kind }, { it.name }))
}

private fun expiryAndStaleFindings(e: VaultOrganizeEntry, nowMs: Long, staleDays: Long): List<VaultOrganizeFinding> {
    val out = mutableListOf<VaultOrganizeFinding>()
    VaultFinalHelpers.expiryFinding(e.meta, nowMs)?.let { out += VaultOrganizeFinding(e.name, "expiry", it) }
    val last = e.lastUsedMs
    if (last == null || nowMs - last > staleDays * 86_400_000L) {
        out += VaultOrganizeFinding(e.name, "stale_unused", if (last == null) "never used" else "last_used_ms=$last")
    }
    return out
}

private fun text(s: String): List<UIMessagePart> = listOf(UIMessagePart.Text(s))

/**
 * 一键整理：dry_run 预览清单（免审批），apply 只执行安全的元数据修正
 * （分组建议、类型推断补全），值永不触碰；重复/占位/长期未用只报告不自动删。
 */
fun vaultCredentialOrganizeTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_credential_organize",
    description =
        "One-click vault tidy-up. dry_run=true (default) scans metadata only and returns a preview list: " +
            "placeholder entries, unclassified types, duplicate fingerprints, group suggestions, " +
            "missing endpoint meta, stale/unused entries, trash contents. Values are never read or changed. " +
            "dry_run=false applies only safe metadata fixes (group suggestions + type backfill + preset posture refresh) after approval; " +
            "duplicates/placeholders/stale entries are reported only, never auto-deleted.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("dry_run", buildJsonObject { put("type", "boolean"); put("description", "Preview only (default true)") })
            },
        )
    },
    needsApproval = { params ->
        val dry = params.jsonObjectOrNull?.optBoolean("dry_run") ?: true
        vaultApprovalTier(if (dry) "organize_preview" else "organize_apply", external = false) != VaultApprovalTier.USE
    },
    execute = { params ->
        val dry = params.jsonObjectOrNull?.optBoolean("dry_run") ?: true
        if (!dry && !VaultSessionManager(context).hasUnrestrictedAuthorization()) {
            text(vaultErrorEnvelope("vault_locked", "authorization", "complete Vault authorization first, then retry organize apply"))
        } else {
            val entries = repository.getAll()
            val lastUsed = runCatching { repository.recentAudit(500) }.getOrDefault(emptyList())
                .groupBy { it.credentialName }.mapValues { (_, v) -> v.maxOf { it.tsMs } }
            val findings = planVaultOrganize(
                entries.map {
                    VaultOrganizeEntry(it.name, it.type, it.grp, CredentialMeta.decode(it.metaJson), it.valueLength, lastUsed[it.name])
                },
                System.currentTimeMillis(),
            )
            if (dry) {
                text(
                    buildString {
                        append("Organize preview: ${entries.size} entries, ${findings.size} findings (values untouched)\n")
                        findings.groupBy { it.kind }.forEach { (kind, list) ->
                            append("[$kind] ${list.size}\n")
                            list.take(50).forEach { append("  ${it.name}: ${it.detail}\n") }
                            if (list.size > 50) append("  ... and ${list.size - 50} more\n")
                        }
                        append("Run with dry_run=false to apply group suggestions + type backfill only.")
                    },
                )
            } else {
                var regrouped = 0
                val regroupedDetail = mutableListOf<String>()
                findings.filter { it.kind == "group_suggestion" }.forEach { f ->
                    val entry = repository.getByName(f.name) ?: return@forEach
                    val target = suggestVaultGroup(f.name) ?: return@forEach
                    repository.save(entry.name, "", entry.description, target, entry.publicKey, entry.type, entry.metaJson)
                    regrouped++
                    regroupedDetail += "${entry.name}: ${entry.grp} -> $target"
                }
                var presetRefreshed = 0
                findings.filter { it.kind == "preset_update_available" }.forEach { f ->
                    val entry = repository.getByName(f.name) ?: return@forEach
                    val meta = CredentialMeta.decode(entry.metaJson)
                    val preset = presetUpdateAvailable(meta) ?: return@forEach
                    repository.save(
                        entry.name, "", entry.description, entry.grp, entry.publicKey,
                        entry.type, CredentialMeta.encode(applyPresetMeta(meta, preset)),
                    )
                    presetRefreshed++
                }
                val backfilled = repository.backfillMissingTypes()
                repository.logAccess("", "ai-tool", "organize_apply")
                text(
                    buildString {
                        append("Organize applied: regrouped=$regrouped preset_refreshed=$presetRefreshed type_backfilled=$backfilled; other findings reported only (see dry_run preview). Values untouched.")
                        if (regroupedDetail.isNotEmpty()) {
                            append("\nRegrouped:\n")
                            regroupedDetail.forEach { append("  $it\n") }
                        }
                    }.trimEnd(),
                )
            }
        }
    },
)

/** Recycle bin: trash/restore only. Permanent deletion is a separate per-call tool. */
fun vaultCredentialTrashTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_credential_trash",
    description =
        "Recycle bin for credentials. action=list shows trashed entries; action=trash moves an entry to trash " +
            "(value kept encrypted, hidden from normal use); action=restore brings it back. " +
            "Values are never shown. Permanent deletion requires the separate " +
            "vault_credential_permanent_delete tool, which asks for approval on every call " +
            "(the user may grant it for the whole chat).",

    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject { put("type", "string"); put("description", "list / trash / restore") })
                put("name", buildJsonObject { put("type", "string"); put("description", "Credential name (not needed for list)") })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { params ->
        val action = params.jsonObjectOrNull?.optString("action") ?: "list"
        vaultApprovalTier(action, external = false) != VaultApprovalTier.USE
    },
    execute = { params ->
        val o = params.jsonObjectOrNull ?: JsonObject(emptyMap())
        val action = o.optString("action")?.ifBlank { null } ?: "list"
        val name = o.optString("name")?.ifBlank { null }
        when {
            action == "list" -> {
                val trashed = repository.getAll().filter { CredentialMeta.decode(it.metaJson).containsKey("trashed_at") }
                text(
                    if (trashed.isEmpty()) "(trash is empty)"
                    else trashed.joinToString("\n", prefix = "Trash (${trashed.size}):\n") {
                        "  ${it.name} trashed_at=${CredentialMeta.decode(it.metaJson)["trashed_at"]}"
                    },
                )
            }
            name == null -> text(vaultErrorEnvelope("missing_name", "parameters", "name is required for action=$action"))
            !VaultSessionManager(context).hasActiveAuthorization(name) ->
                text(vaultErrorEnvelope("vault_locked", "authorization", "complete Vault authorization first, then retry"))
            else -> {
                val entry = repository.getByName(name)
                if (entry == null) {
                    text(vaultErrorEnvelope("not_found", "lookup", "credential does not exist: $name"))
                } else {
                    when (action) {
                        "trash" -> {
                            if (!repository.setTrashed(entry.name, trashed = true)) {
                                text(vaultErrorEnvelope("already_in_trash", "state", "credential is already in the recycle bin: $name"))
                            } else {
                                repository.logAccess(name, "ai-tool", "trash")
                                text("Moved to trash: $name (restore with vault_credential_trash action=restore)")
                            }
                        }
                        "restore" -> {
                            if (!repository.setTrashed(entry.name, trashed = false)) {
                                text(vaultErrorEnvelope("not_in_trash", "state", "credential is not in the recycle bin: $name"))
                            } else {
                                repository.logAccess(name, "ai-tool", "restore")
                                text("Restored from trash: $name")
                            }
                        }
                        "permanent_delete" -> text(
                            vaultErrorEnvelope(
                                "use_permanent_delete_tool",
                                "parameters",
                                "permanent deletion moved to the separate vault_credential_permanent_delete tool",
                            ),
                        )
                        else -> text(vaultErrorEnvelope("bad_action", "parameters", "action must be list/trash/restore"))
                    }
                }
            }
        }
    },
)

/**
 * Permanently delete one trashed credential. Separate tool on purpose: the
 * approval sets key on tool names, so only a dedicated name can carry the
 * per-call contract (no Always Allow, no YOLO/headless auto-approval; a
 * chat-scoped grant is the user's choice on the approval card). Only
 * recycle-bin entries can be deleted this way, and
 * only the exact row inspected: a concurrent restore or edit aborts it.
 */
fun vaultCredentialPermanentDeleteTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_credential_permanent_delete",
    description =
        "Permanently and irreversibly delete ONE credential that is already in the Vault recycle bin. " +
            "This cannot be undone: the encrypted value is gone and no restore is possible. " +
            "Each call requires user approval (a chat-scoped grant is the user's choice). " +
            "Entries not in the recycle bin are refused; " +
            "trash the entry first with vault_credential_trash if permanent deletion is really intended. " +
            "Values are never shown.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put(
                    "name",
                    buildJsonObject {
                        put("type", "string")
                        put("description", "Credential name already in the recycle bin")
                    },
                )
            },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    execute = { params ->
        val name = params.jsonObjectOrNull?.optString("name")?.trim()?.ifBlank { null }
        when {
            name == null -> text(vaultErrorEnvelope("missing_name", "parameters", "name is required"))
            !VaultSessionManager(context).hasActiveAuthorization(name) ->
                text(vaultErrorEnvelope("vault_locked", "authorization", "complete Vault authorization first, then retry"))
            else -> {
                val entry = repository.getByName(name)
                when {
                    entry == null ->
                        text(vaultErrorEnvelope("not_found", "lookup", "credential does not exist: $name"))
                    !isVaultEntryTrashed(entry.metaJson) ->
                        text(
                            vaultErrorEnvelope(
                                "not_in_trash",
                                "state",
                                "permanent deletion only works on trashed entries; trash it first",
                            ),
                        )
                    !repository.deleteTrashedIfUnchanged(entry) ->
                        text(
                            vaultErrorEnvelope(
                                "state_changed",
                                "state",
                                "credential changed before deletion; verify it is still in the recycle bin and retry",
                            ),
                        )
                    else -> {
                        repository.logAccess(name, "ai-tool", "permanent_delete")
                        text("Permanently deleted: $name (irreversible)")
                    }
                }
            }
        }
    },
)
