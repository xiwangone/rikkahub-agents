package me.rerere.rikkahub.data.vault

import me.rerere.common.http.optInt
import me.rerere.common.http.optString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull

/**
 * Vault 凭证工具（App 内 AI 凭证中枢）。
 *
 * 安全模型：凭证值只在 App 进程内存使用（JSch 字节加载 / 密码对象），
 * 工具返回值不含明文——只返回变量名、公钥、命令输出。
 */
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 批量改名失败时是否属于“部分同步”：新条目已建、源条目还在才可能是同步中途失败；源条目已不在时删新条目会把凭证整个丢掉，宁可保留待人工核查。 */
internal fun shouldRollbackRename(targetCreated: Boolean, sourceRemains: Boolean, targetRemains: Boolean): Boolean =
    targetCreated && sourceRemains && targetRemains

/** 更新凭证条目的元数据（名称/描述/分组），值不可被 AI 修改。改名=复制 value 密文到新名后删旧条目。 */
@Suppress("LongMethod", "CyclomaticComplexMethod", "TooGenericExceptionCaught") // Schema保持集中；跨DataStore/Room的失败边界保留源凭证并显式重抛取消。
fun vaultCredentialUpdateTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository,
    telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences,
): Tool = Tool(
    name = "vault_credential_update",
    description =
        "Update a credential entry's metadata (rename / change description / change group). " +
            "The secret VALUE is never readable or writable by the AI — this tool only touches " +
            "name/description/group fields. Rename copies the existing encrypted value to the new name, " +
            "and also rewrites references to the old name across configurations (model/media/search/ASR/TTS " +
            "providers / global proxy / MCP headers / Telegram token and proxy / backup and upload S3 / " +
            "WebDAV / Web Bridge path and password / Web Server password / local MCP token / saved SSH hosts) " +
            "so they do not break silently. " +
            "If an earlier rename stopped after its reference sync failed, retry with the same new_name: " +
            "a same-value copy already sitting at the target name is resumed instead of rejected. " +
            "Pass only the fields you want to change; omitted fields stay unchanged.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string"); put("description", "Current credential name (required)") })
                    put("new_name", buildJsonObject { put("type", "string"); put("description", "Optional new name (rename)") })
                    put("description", buildJsonObject { put("type", "string"); put("description", "Optional new description") })
                    put("group", buildJsonObject { put("type", "string"); put("description", "Optional new group: " + VAULT_KNOWN_GROUPS.joinToString("/")) })
                    put("public_key", buildJsonObject { put("type", "string"); put("description", "Optional SSH public key line (plaintext). Empty string clears it; omit to keep unchanged.") })
                    put("type", buildJsonObject { put("type", "string"); put("description", "Optional credential type id (e.g. ssh-key / ssh-certificate / api-key / basic-auth / totp / custom-fields / cloud-ak / file-credential / oauth2-client-credentials / oauth2-refresh-token / oauth2-jwt-bearer / multi-fields / mtls-client-cert / cookie-session / saml-assertion). Empty string resets to unclassified.") })
                    put("meta", buildJsonObject {
                        put("type", "object")
                        put(
                            "description",
                            "Optional NON-sensitive metadata, MERGED key-by-key: a provided key overwrites, an empty-string value deletes that key, omitted keys keep their current value. " +
                                "Allowed keys: account / access_key_id / user_id / domain_id / project_id / region / endpoint / path / header / prefix / username / algorithm / digits / period.",
                        )
                    })
                },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    execute = { params ->
        val o = (params.jsonObjectOrNull ?: JsonObject(emptyMap()))
        val name = o.optString("name")?.ifBlank { null }
        if (name == null) {
            listOf(UIMessagePart.Text("❌ name is required"))
        } else {
            val sessionManager = VaultSessionManager(context)
            if (!sessionManager.hasActiveAuthorization(name)) {
                listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool"))
            } else {
                val existing = repository.getByName(name)
                if (existing == null) {
                    listOf(UIMessagePart.Text("❌ Credential does not exist: $name (use vault_credential_names to list available names)"))
                } else {
                    val newName = o.optString("new_name")?.ifBlank { null }
                    val desc = o.optString("description")
                    val group = o.optString("group")
                    val typeParam = o.optString("type")
                    // meta 三态显式区分：未传（保留原值）/ 传了但格式错（报错）/ 合法对象（按 key 合并）
                    val metaRaw = o["meta"]
                    val metaParam =
                        when {
                            metaRaw == null -> null
                            metaRaw is kotlinx.serialization.json.JsonObject -> metaRaw
                            else -> return@Tool listOf(UIMessagePart.Text("❌ meta must be a JSON object"))
                        }
                    // meta 按 key 合并：给的键覆盖；值为空串 → 删除该键；未给 meta 则保留原值
                    val mergedMetaJson =
                        if (metaParam != null) {
                            val cur = CredentialMeta.decode(existing.metaJson).toMutableMap()
                            metaParam.forEach { (k, v) ->
                                val s = (v as? JsonPrimitive)?.contentOrNull
                                if (s.isNullOrBlank()) cur.remove(k) else cur[k] = s
                            }
                            CredentialMeta.encode(cur)
                        } else {
                            existing.metaJson
                        }
                    val pubParam = o.optString("public_key")
                    val newPub: String? = pubParam?.trim()
                    val changed = mutableListOf<String>()
                    val targetName = newName ?: name
                    if (newName != null && newName != name) {
                        // 目标名已存在：上次改名“部分同步”留下的同值副本可续做（与批量/规范化/页面同口径），
                        // 值不同或用途类型冲突才拒绝——否则下面 save 到同名会覆盖另一条无关凭证。
                        val occupied = repository.getByName(newName)
                        if (occupied != null && !resumableRenameTarget(existing, occupied) { repository.decryptStoredValue(it) }) {
                            val reason = renameResumeBlockReason(existing, occupied) ?: "the stored value differs or cannot be compared"
                            return@Tool listOf(UIMessagePart.Text("❌ Target name already exists and cannot be resumed: $reason ($newName)"))
                        }
                        // 改名目标同样受白名单约束：否则把白名单外的凭证改名成白名单内的
                        // 名字，就能绕过名字过滤去使用它（与批量更新同一口径）。
                        if (!sessionManager.hasActiveAuthorization(newName)) {
                            return@Tool listOf(UIMessagePart.Text("❌ Not authorized: session is not authorized for target name $newName"))
                        }
                        changed += "Name: $name → $newName"
                    }
                    if (desc != null && desc != existing.description) changed += "Description"
                    if (group != null && group != existing.grp) changed += "Group"
                    if (typeParam != null && typeParam != existing.type) changed += "Type"
                    if (metaParam != null && mergedMetaJson != existing.metaJson) changed += "Metadata"
                    if (pubParam != null && newPub != existing.publicKey) changed += if (newPub.isNullOrEmpty()) "Public key (cleared)" else "Public key"
                    if (changed.isEmpty()) {
                        listOf(UIMessagePart.Text("ℹ️ No fields to update (already up to date)"))
                    } else {
                        var syncedRefs = 0
                        if (targetName != name) {
                            // 统一改名：查冲突与解密校验在仓库内串行完成，失败不动源条目；
                            // 未显式传的字段沿用源条目（含 meta），引用同步失败新旧都留。
                            val outcome = repository.renameEntry(
                                oldName = name,
                                newName = targetName,
                                description = desc,
                                group = group,
                                publicKey = newPub,
                                type = typeParam,
                                metaJson = if (metaParam != null) mergedMetaJson else null,
                            ) {
                                VaultReferenceSync.renameEverywhere(
                                    settingsStore = settingsStore,
                                    sshHostRepository = sshHostRepository,
                                    telegramBotPreferences = telegramBotPreferences,
                                    oldName = name,
                                    newName = targetName,
                                )
                            }
                            when (outcome) {
                                is VaultRenameOutcome.Renamed -> {
                                    syncedRefs = outcome.syncedRefs
                                    repository.logAccess(name, "ai-tool", "rename_from")
                                    repository.logAccess(targetName, "ai-tool", "rename_to")
                                }
                                is VaultRenameOutcome.PartialSync -> return@Tool listOf(
                                    UIMessagePart.Text(
                                        "⚠️ Reference sync partially failed; both \"$name\" and \"$targetName\" are kept. " +
                                            "Some references may still point to the new name — retry the rename or check them manually. " +
                                            "Reason: ${outcome.message}",
                                    ),
                                )
                                VaultRenameOutcome.DecryptFailed -> return@Tool listOf(
                                    UIMessagePart.Text("❌ Decryption failed; rename aborted and the source entry is kept (the key may be temporarily unavailable, please retry later)"),
                                )
                                is VaultRenameOutcome.TargetExists -> return@Tool listOf(
                                    UIMessagePart.Text(
                                        "❌ Target name already exists and cannot be resumed: " +
                                            (if (outcome.typeConflict) "the target name is held by a credential of a different type; align the types or pick another name" else "the stored value differs or cannot be compared") +
                                            "; nothing was changed ($targetName)",
                                    ),
                                )
                                else -> return@Tool listOf(
                                    UIMessagePart.Text("❌ Rename failed ($outcome); nothing was changed"),
                                )
                            }
                        } else {
                            // 同名只改元数据：值留空 = 保留原密文，不必解密（解不开也能改描述/分组）
                            repository.save(
                                name = name,
                                value = "",
                                description = desc ?: existing.description,
                                group = group ?: existing.grp,
                                publicKey = newPub ?: existing.publicKey,
                                type = typeParam?.ifBlank { "" } ?: existing.type,
                                metaJson = mergedMetaJson,
                            )
                            repository.logAccess(name, "ai-tool", "update")
                        }
                        listOf(
                            UIMessagePart.Text(
                                "✅ Credential metadata updated: ${targetName}\nChanges: ${changed.joinToString("; ")}\n"
                                    + if (targetName != name) {
                                        "Reference sync: updated $syncedRefs config reference(s)" +
                                            if (syncedRefs == 0) "(no config references the old name)" else ""
                                    } else {
                                        ""
                                    }
                                    + "\n(Value unchanged; AI cannot read or write secret values)",
                            ),
                        )
                    }
                }
            }
        }
    },
)

/** 批量更新多条凭证的元数据（分组/描述/改名）。值不向模型返回；改名前先完整预检。 */
@Suppress("CyclomaticComplexMethod", "LongMethod", "TooGenericExceptionCaught") // 批量边界要捕获每条记录的跨存储失败并继续其它项目。
fun vaultCredentialBulkUpdateTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
    settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore,
    sshHostRepository: me.rerere.rikkahub.data.repository.SshHostRepository,
    telegramBotPreferences: me.rerere.rikkahub.data.telegram.TelegramBotPreferences,
): Tool = Tool(
    name = "vault_credential_bulk_update",
    description =
        "Batch-update metadata (group / description / new_name / type) for MULTIPLE credentials in ONE call. " +
            "Same semantics as vault_credential_update, applied to every item of `updates`. " +
            "All items are validated before any write. The secret VALUE is never returned; a rename keeps the old entry until reference synchronization succeeds, and if sync fails both names are kept so already-renamed references never dangle — verify the references before retrying. " +
            "Returns a per-item result summary; if sync fails, the item is reported incomplete. " +
            "Use this instead of calling vault_credential_update N times (e.g. re-grouping 30 entries).",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put(
                        "updates",
                        buildJsonObject {
                            put("type", "array")
                            put("description", "List of updates; each item needs `name` plus any of group/description/new_name/type/meta")
                            put(
                                "items",
                                buildJsonObject {
                                    put("type", "object")
                                    put(
                                        "properties",
                                        buildJsonObject {
                                            put("name", buildJsonObject { put("type", "string"); put("description", "Current credential name (required)") })
                                            put("new_name", buildJsonObject { put("type", "string"); put("description", "Optional new name (rename)") })
                                            put("description", buildJsonObject { put("type", "string"); put("description", "Optional new description") })
                                            put("group", buildJsonObject { put("type", "string"); put("description", "Optional new group") })
                                            put("type", buildJsonObject { put("type", "string"); put("description", "Optional credential type id (ssh-key / ssh-certificate / api-key / basic-auth / totp / custom-fields / cloud-ak / file-credential / oauth2-client-credentials / oauth2-refresh-token / oauth2-jwt-bearer / multi-fields / mtls-client-cert / cookie-session / saml-assertion)") })
                                            put("meta", buildJsonObject { put("type", "object"); put("description", "Optional NON-sensitive metadata, merged key-by-key (an empty-string value deletes that key). Allowed keys: account / access_key_id / user_id / domain_id / project_id / region / endpoint / path / header / prefix / username / algorithm / digits / period") })
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            required = listOf("updates"),
        )
    },
    needsApproval = { true },
    execute = { params ->
        val items = params.jsonObjectOrNull?.get("updates") as? JsonArray
        if (items == null || items.isEmpty()) {
            listOf(UIMessagePart.Text("❌ updates is required and must not be empty (array)"))
        } else {
            val sessionManager = VaultSessionManager(context)
            if (!sessionManager.hasActiveAuthorization()) {
                listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool"))
            } else {
                data class PreparedUpdate(
                    val name: String,
                    val targetName: String,
                    val description: String,
                    val group: String,
                    val type: String,
                    val publicKey: String,
                    val metaJson: String,
                    val expectedUpdatedAt: Long,
                    val changed: List<String>,
                )

                val preflightErrors = mutableListOf<String>()
                val prepared = mutableListOf<PreparedUpdate>()
                val seenNames = mutableSetOf<String>()
                val seenTargets = mutableSetOf<String>()

                fun readString(o: JsonObject, key: String, item: Int): String? {
                    if (key !in o) return null
                    val value = (o[key] as? JsonPrimitive)?.contentOrNull
                    if (value == null) preflightErrors += "Item ${item + 1}: $key must be a string"
                    return value
                }

                items.forEachIndexed { index, element ->
                    val o = element as? JsonObject
                    if (o == null) {
                        preflightErrors += "Item ${index + 1}: must be an object"
                        return@forEachIndexed
                    }
                    val name = readString(o, "name", index)?.ifBlank { null }
                    if (name == null) {
                        preflightErrors += "Item ${index + 1}: missing a valid name"
                        return@forEachIndexed
                    }
                    if (!seenNames.add(name)) {
                        preflightErrors += "Duplicate update source: $name"
                        return@forEachIndexed
                    }

                    val requestedName = readString(o, "new_name", index)?.ifBlank { null }
                    val descriptionParam = readString(o, "description", index)
                    val groupParam = readString(o, "group", index)
                    val typeParam = readString(o, "type", index)
                    val metaParam = if ("meta" in o) o["meta"] as? JsonObject else null
                    if ("meta" in o && metaParam == null) {
                        preflightErrors += "Item ${index + 1}: meta must be an object"
                    }
                    if (!CredentialVaultRepository.validateCredentialName(name)) {
                        preflightErrors += "Item ${index + 1}: source name does not follow the vault naming rules: $name"
                    }
                    if (typeParam != null && !CredentialType.isValid(typeParam)) {
                        preflightErrors += "Item ${index + 1}: unknown credential type '$typeParam'"
                    }

                    val existing = runCatching { repository.getByName(name) }.getOrElse {
                        preflightErrors += "Item ${index + 1}: cannot read credential $name"
                        return@forEachIndexed
                    }
                    if (existing == null) {
                        preflightErrors += "Item ${index + 1}: credential $name does not exist"
                        return@forEachIndexed
                    }
                    // 名字级收敛：批量更新逐条按名过滤——受限会话只能改白名单内的凭证，
                    // 白名单外的条目在预检阶段就拦下（不走到写盘），其余条目不受影响。
                    if (!sessionManager.hasActiveAuthorization(name)) {
                        preflightErrors += "Item ${index + 1}: session is not authorized for credential $name"
                        return@forEachIndexed
                    }

                    val targetName = requestedName ?: name
                    if (targetName != name && !CredentialVaultRepository.validateCredentialName(targetName)) {
                        preflightErrors += "Item ${index + 1}: new name is invalid (must be UPPER_SNAKE_CASE, max 64 chars): $targetName"
                    }
                    // 改名目标同样受白名单约束：否则把白名单外的凭证改名成白名单内的名字，
                    // 就能绕过名字过滤去使用它。
                    if (targetName != name && !sessionManager.hasActiveAuthorization(targetName)) {
                        preflightErrors += "Item ${index + 1}: session is not authorized for target name $targetName"
                        return@forEachIndexed
                    }
                    if (!seenTargets.add(targetName)) {
                        preflightErrors += "Multiple updates point to the same target name: $targetName"
                    }
                    if (targetName != name) {
                        val targetLookup = runCatching { repository.getByName(targetName) }
                        if (targetLookup.isFailure) {
                            preflightErrors += "Item ${index + 1}: cannot check whether the target name is available: $targetName"
                        } else {
                            // 上次改名“部分同步”留下的同值副本可续做；值不同一律拦，
                            // 否则下面 save 到同名会覆盖另一条无关凭证。
                            val occupied = targetLookup.getOrNull()
                            if (occupied != null &&
                                !resumableRenameTarget(existing, occupied) { repository.decryptStoredValue(it) }
                            ) {
                                val reason = renameResumeBlockReason(existing, occupied) ?: "the stored value differs or cannot be compared"
                                preflightErrors += "Item ${index + 1}: target name already exists and cannot be resumed ($reason): $targetName"
                            }
                        }
                    }

                    val description = descriptionParam?.ifBlank { existing.description } ?: existing.description
                    val group = groupParam?.ifBlank { existing.grp } ?: existing.grp
                    val type = typeParam?.ifBlank { existing.type } ?: existing.type
                    val metaJson = if (metaParam != null) {
                        val merged = CredentialMeta.decode(existing.metaJson).toMutableMap()
                        metaParam.forEach { (key, value) ->
                            val text = (value as? JsonPrimitive)?.contentOrNull
                            if (text.isNullOrBlank()) merged.remove(key) else merged[key] = text
                        }
                        CredentialMeta.encode(merged)
                    } else {
                        existing.metaJson
                    }
                    val changed = buildList {
                        if (targetName != name) add("Renamed → $targetName")
                        if (description != existing.description) add("Description")
                        if (group != existing.grp) add("Group → $group")
                        if (type != existing.type) add("Type → $type")
                        if (metaJson != existing.metaJson) add("Metadata")
                    }
                    // 改名预检解密：解不开就整批不写（不以空值建新名再删旧名）；
                    // 同名只改元数据不碰值，解不开也能改描述/分组。
                    val renameNeedsDecryptCheck =
                        targetName != name && changed.isNotEmpty() && existing.valueEncrypted.isNotBlank()
                    if (renameNeedsDecryptCheck && repository.decryptStoredValue(existing) == null) {
                        preflightErrors += "Item ${index + 1}: cannot decrypt $name; rename aborted and the source entry is kept"
                        return@forEachIndexed
                    }
                    prepared += PreparedUpdate(
                        name = name,
                        targetName = targetName,
                        description = description,
                        group = group,
                        type = type,
                        publicKey = existing.publicKey,
                        metaJson = metaJson,
                        expectedUpdatedAt = existing.updatedAt,
                        changed = changed,
                    )
                }

                if (preflightErrors.isNotEmpty()) {
                    listOf(
                        UIMessagePart.Text(
                            "Batch update pre-check failed: no writes were performed.\n" + preflightErrors.joinToString("\n") { "❌ $it" },
                        ),
                    )
                } else {
                    val lines = mutableListOf<String>()
                    var ok = 0
                    var noChange = 0
                    var failed = 0
                    for (update in prepared) {
                        if (update.changed.isEmpty()) {
                            noChange++
                            lines += "ℹ️ ${update.name} unchanged"
                            continue
                        }
                        try {
                            val current = repository.getByName(update.name)
                            if (current == null || current.updatedAt != update.expectedUpdatedAt) {
                                failed++
                                lines += "❌ ${update.name} changed after the pre-check, please re-read and retry"
                                continue
                            }
                            if (update.targetName != update.name) {
                                // 统一改名：查冲突/解密校验/全字段保留在仓库内完成，
                                // 失败不动源条目，引用同步失败新旧两条都留。
                                val outcome = repository.renameEntry(
                                    oldName = update.name,
                                    newName = update.targetName,
                                    description = update.description,
                                    group = update.group,
                                    publicKey = update.publicKey,
                                    type = update.type,
                                    metaJson = update.metaJson,
                                ) {
                                    VaultReferenceSync.renameEverywhere(
                                        settingsStore = settingsStore,
                                        sshHostRepository = sshHostRepository,
                                        telegramBotPreferences = telegramBotPreferences,
                                        oldName = update.name,
                                        newName = update.targetName,
                                    )
                                }
                                when (outcome) {
                                    is VaultRenameOutcome.Renamed -> {
                                        repository.logAccess(update.name, "ai-tool", "bulk_rename_from")
                                        repository.logAccess(update.targetName, "ai-tool", "bulk_rename_to")
                                    }
                                    is VaultRenameOutcome.PartialSync -> {
                                        failed++
                                        lines += "⚠️ ${update.name} → ${update.targetName} not completed: both entries are kept because reference sync may have partially succeeded; verify the references, then retry the rename."
                                        continue
                                    }
                                    VaultRenameOutcome.DecryptFailed -> {
                                        failed++
                                        lines += "❌ ${update.name} → ${update.targetName}: cannot decrypt the source entry; rename aborted and the source entry is kept"
                                        continue
                                    }
                                    is VaultRenameOutcome.TargetExists -> {
                                        failed++
                                        lines += "❌ ${update.name} → ${update.targetName}: " +
                                            if (outcome.typeConflict) {
                                                "the target name is held by a credential of a different type; align the types or pick another name"
                                            } else {
                                                "the stored value differs or cannot be compared"
                                            }
                                        continue
                                    }
                                    else -> {
                                        failed++
                                        lines += "❌ ${update.name} → ${update.targetName}: rename failed ($outcome); nothing was changed"
                                        continue
                                    }
                                }
                            } else {
                                // 同名只改元数据：值留空保留原密文，不重写值
                                repository.save(
                                    name = update.name,
                                    value = "",
                                    description = update.description,
                                    group = update.group,
                                    publicKey = update.publicKey,
                                    type = update.type,
                                    metaJson = update.metaJson,
                                )
                                repository.logAccess(update.name, "ai-tool", "bulk_update")
                            }
                            ok++
                            lines += "✅ ${update.name}（${update.changed.joinToString("、")}）"
                        } catch (error: kotlinx.coroutines.CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            failed++
                            lines += "❌ ${update.name} update failed (${error::class.simpleName}); verify the entry before retrying"
                        }
                    }
                    listOf(
                        UIMessagePart.Text(
                            "Batch update done: succeeded $ok / unchanged $noChange / failed or pending recovery $failed\n" + lines.joinToString("\n"),
                        ),
                    )
                }
            }
        }
    },
)

/** AI 删除凭证条目。值不可见，仅按名称删除；删除不可逆，故强制审批。 */
fun vaultCredentialDeleteTool(
    context: android.content.Context,
    repository: CredentialVaultRepository,
): Tool = Tool(
    name = "vault_credential_delete",
    description =
        "Delete a credential entry from the vault by name. The secret value is never shown to the AI. " +
            "Moves the entry to the recycle bin (restorable via vault_credential_trash); permanent deletion is the separate vault_credential_permanent_delete tool. " +
            "Use vault_credential_names first to confirm the exact name.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string"); put("description", "Credential name to delete") })
                },
            required = listOf("name"),
        )
    },
    needsApproval = { true },
    execute = { params ->
        val name = params.jsonObjectOrNull?.optString("name")?.ifBlank { null }
        if (name == null) {
            listOf(UIMessagePart.Text("❌ name is required"))
        } else {
            val sessionManager = VaultSessionManager(context)
            if (!sessionManager.hasActiveAuthorization(name)) {
                listOf(UIMessagePart.Text("❌ Not authorized: complete Vault authorization first (30 minutes or always valid), then call this tool"))
            } else {
                val existing = repository.getByName(name)
                if (existing == null) {
                    listOf(UIMessagePart.Text("❌ Credential does not exist: $name (use vault_credential_names to list available names)"))
                } else {
                    if (!repository.setTrashed(existing.name, trashed = true)) {
                        listOf(UIMessagePart.Text("Credential is already in the recycle bin: $name"))
                    } else {
                        repository.logAccess(name, "ai-tool", "trash")
                        listOf(UIMessagePart.Text("Moved to trash: $name (restore via vault_credential_trash)"))
                    }
                }
            }
        }
    },
)

/** 查询单条凭证的完整元数据（含公钥全文与指纹；值永不明文返回）。 */
fun vaultCredentialMetaTool(repository: CredentialVaultRepository): Tool = Tool(
    name = "vault_credential_meta",
    description =
        "Show one credential entry's full metadata: name / group / description / value length / " +
            "created & updated time / SSH public key (full line + SHA256 fingerprint). " +
            "The secret VALUE is never returned. Public keys are plaintext by design so the AI " +
            "can match them against server authorized_keys to identify which key is which.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string"); put("description", "Credential name") })
                },
            required = listOf("name"),
        )
    },
    execute = { params ->
        val name = params.jsonObjectOrNull?.optString("name")?.ifBlank { null }
        if (name == null) {
            listOf(UIMessagePart.Text("❌ name is required"))
        } else {
            val entry = repository.getByName(name)
            if (entry == null) {
                listOf(UIMessagePart.Text("❌ Credential does not exist: $name (use vault_credential_names to list available names)"))
            } else {
                // 失败时给出**具体原因**：只说"(解析失败)"会让人以为是 App 读不动，
                // 实际多数是库里那一行公钥本身写坏了（指纹/判重/部署全都会连带失效）
                val fp = when {
                    entry.publicKey.isBlank() -> "(no public key)"
                    else -> SshKeyGenerator.fingerprint(entry.publicKey)
                        ?: "(unparsable: ${SshKeyGenerator.publicKeyLineIssue(entry.publicKey)})"
                }
                val dtFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).withZone(ZoneId.systemDefault())
                val created = dtFmt.format(Instant.ofEpochMilli(entry.createdAt))
                val updated = dtFmt.format(Instant.ofEpochMilli(entry.updatedAt))
                listOf(
                    UIMessagePart.Text(
                        buildString {
                            append("Credential: ${entry.name} [${entry.grp}]\n")
                            append("Description: ${entry.description.ifEmpty { "(empty)" }}\n")
                            append("Value length: ${entry.valueLength} (stored encrypted, invisible to AI)\n")
                            append("Created: $created | Updated: $updated\n")
                            append("Public key fingerprint: $fp\n")
                            if (entry.publicKey.isNotBlank()) append("Public key (full):\n${entry.publicKey}\n")
                            // 非敏感明文元数据（endpoint/path/header/username/custom.*）：白名单键，秘密不在其中
                            val meta = CredentialMeta.decode(entry.metaJson)
                            if (meta.isNotEmpty()) {
                                append("Metadata (plaintext, non-sensitive):\n")
                                meta.forEach { (k, v) -> append("  $k = $v\n") }
                            }
                        },
                    ),
                )
            }
        }
    },
)

/** 查询密钥使用审计记录（谁在何时调用了哪些凭证）。只读，无需授权。 */
fun vaultCredentialAuditTool(repository: CredentialVaultRepository): Tool = Tool(
    name = "vault_credential_audit",
    description =
        "Query vault audit log: who called which credential and when (view/export/ssh_exec/gen_key/" +
            "update/delete/env_inject etc). Read-only; values never shown. " +
            "Use to trace suspicious usage or answer 'which key is used by whom'.",
    parameters = {
        InputSchema.Obj(
            properties =
                buildJsonObject {
                    put("name", buildJsonObject { put("type", "string"); put("description", "Optional filter: only show entries for this credential name") })
                    put("limit", buildJsonObject { put("type", "integer"); put("description", "Max rows to return (default 50, max 200)") })
                },
        )
    },
    execute = { params ->
        val name = params.jsonObjectOrNull?.optString("name")?.ifBlank { null }
        val limit = (params.jsonObjectOrNull?.optInt("limit") ?: 50).coerceIn(1, 200)
        val logs = repository.recentAudit(limit)
            .filter { name == null || it.credentialName == name }
            .sortedByDescending { it.tsMs }
            .take(limit)
        if (logs.isEmpty()) {
            listOf(UIMessagePart.Text(if (name != null) "($name has no audit records)" else "(audit log is empty)"))
        } else {
            val fmt = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", java.util.Locale.getDefault()).withZone(ZoneId.systemDefault())
            listOf(
                UIMessagePart.Text(
                    buildString {
                        append("Secret usage records (latest ${logs.size}${if (name != null) ", credential: $name" else ""}):\n")
                        logs.forEach { l ->
                            append("${fmt.format(java.time.Instant.ofEpochMilli(l.tsMs))} | ${l.caller} | ${l.action} | ${l.credentialName}\n")
                        }
                    },
                ),
            )
        }
    },
)
